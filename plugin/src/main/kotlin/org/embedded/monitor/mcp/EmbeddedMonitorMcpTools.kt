package org.embedded.monitor.mcp

import com.google.gson.GsonBuilder
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.annotations.McpToolHintValue.FALSE
import com.intellij.mcpserver.annotations.McpToolHintValue.TRUE
import com.intellij.mcpserver.annotations.McpToolHints
import com.intellij.mcpserver.mcpFail
import com.intellij.mcpserver.project
import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.mcpserver.impl.McpServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.embedded.monitor.agent.AgentService
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

@Suppress("unused")
class EmbeddedMonitorMcpTools : McpToolset {
    @McpTool(name = "embedded_mcp_self_check", title = "Check Embedded Monitor and CLion MCP capabilities")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Report actual tool exposure for this direct or router connection, project data access, and the plugin's debugger permission switches. Includes current scope and pause availability when project data access is allowed. Performs no target I/O and works when project data access is off.")
    suspend fun selfCheck(): McpToolCallResult {
        val project = currentCoroutineContext().project
        val permissions = McpDebugPermission.entries
        val names = nativeToolNames + embeddedToolNames
        val exposure = McpToolExposure.current(names)
        val access = EmbeddedMonitorMcpAccess.getInstance(project)
        val enabled = access.isEnabled()
        val frame = if (enabled) AgentService.getInstance(project).scopeMcpFrame() else null
        val scope = if (access.isEnabled()) frame?.let {
            mapOf("targetState" to it.state, "hasRetainedSamples" to it.channels.any { channel -> channel.latestNs != null },
                "pauseId" to it.debugPause?.pauseId, "canOpenNativePause" to (it.debugPause != null))
        } else null
        return jsonResult(mapOf(
            "ideBuild" to ApplicationInfo.getInstance().build.asString(),
            "pluginVersion" to pluginVersion(),
            "connectionMode" to exposure.mode,
            "serverRunning" to McpServerService.getInstance().isRunning,
            "projectReadAccess" to access.isEnabled(),
            "debugPermissions" to permissions.associate { it.key to (it in McpDebugPermissions.enabled.value) },
            "tools" to exposure.states,
            "scope" to scope,
        ))
    }

    @McpTool(name = "embedded_scope_status", title = "Inspect Embedded Monitor scope")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Return live scope state, retained bounds, current CLion debugPause and recent recording IDs. With recordingId, return a background recording or threshold trigger status. With captureId, return a saved capture and its optional paused-debug evidence. Scope time is in nanoseconds. No target I/O.")
    suspend fun scopeStatus(
        @McpDescription("Optional background recording ID from embedded_scope_capture or the recent recording list.")
        recordingId: String? = null,
        @McpDescription("Optional saved capture ID. Return its trigger and attached evidence, when available.")
        captureId: String? = null,
        @McpDescription("Return a persisted diagnostic record from this project.")
        recordId: String? = null,
        @McpDescription("With recordId as the baseline, compare against this second diagnostic record.")
        compareRecordId: String? = null,
        @McpDescription("List up to 100 saved diagnostic records for this project.")
        listRecords: Boolean = false,
        @McpDescription("Include which native debugger snapshot tools are exposed on this connection.")
        includeDebuggerCapabilities: Boolean = false,
    ): McpToolCallResult = query { agent, access ->
        require(listOfNotNull(recordingId, captureId, recordId, true.takeIf { listRecords }).size <= 1 &&
            (compareRecordId == null || recordId != null)) { "Choose one status selector. compareRecordId requires recordId." }
        when {
            recordingId != null -> access.recordingStatus(recordingId)
            captureId != null -> access.capture(captureId).status()
            recordId != null -> diagnostics { store -> compareRecordId?.let { store.compare(recordId, it) } ?: store.details(recordId) }
            listRecords -> diagnostics { store -> mapOf("records" to store.list()) }
            else -> agent.scopeMcpFrame().status().copy(
                recordings = access.listRecordings(),
                debuggerCapabilities = if (includeDebuggerCapabilities) McpDebugSnapshot.current().capabilities() else null,
                pluginVersion = pluginVersion(),
            )
        }
    }

    @McpTool(name = "embedded_scope_capture", title = "Save a scope analysis snapshot")
    @McpToolHints(readOnlyHint = FALSE, destructiveHint = FALSE, openWorldHint = FALSE)
    @McpDescription("Save an immutable scope capture. Use durationSeconds (up to 30) for a synchronous capture or fromNs/toNs for history. Both retain up to 32,000 points per channel. For longer recordings or to return immediately, set background=true and durationSeconds (up to 300). A background task streams to CSV and survives MCP reconnects while the IDE project stays open. Use embedded_scope_status with its recordingId to retrieve progress and the CSV. To cancel a background task, call this tool with only cancelRecordingId. None of these actions change the target or start sampling.")
    suspend fun scopeCapture(
        @McpDescription("Current streamId from embedded_scope_status. Required when starting a capture.")
        streamId: String? = null,
        @McpDescription("One to eight channel IDs from embedded_scope_status. Required when starting a capture.")
        channelIds: List<String>? = null,
        @McpDescription("Inclusive start on the scope timeline, in nanoseconds.")
        fromNs: Long? = null,
        @McpDescription("Inclusive end on the scope timeline, in nanoseconds. Defaults to latest retained.")
        toNs: Long? = null,
        @McpDescription("Capture new samples for 1–30 seconds synchronously or 1–300 seconds in background. Use without fromNs/toNs.")
        durationSeconds: Int? = null,
        @McpDescription("Write a synchronous capture to local CSV. Background recordings always write to CSV.")
        exportCsv: Boolean = false,
        @McpDescription("Start a background recording and return its ID without waiting. Requires durationSeconds.")
        background: Boolean = false,
        @McpDescription("Cancel only this background recording. Any existing complete rows remain available.")
        cancelRecordingId: String? = null,
        @McpDescription("Arm a background threshold crossing on an already sampling stream. Provide channelId and numeric threshold, with optional edge (RISING, FALLING or EITHER), beforeMs (0–15000, default 1000), afterMs (0–15000, default 1000), waitSeconds (1–300, default 30). Use streamId and channelIds, with optional exportCsv.")
        trigger: JsonObject? = null,
        @McpDescription("Attach a client-collected read-only CLion debugger result to a trigger capture while paused. Supply an object containing captureId, current pauseId, native tool name in tool, and its JSON result object in result. Use this argument alone.")
        attachSnapshot: JsonObject? = null,
        @McpDescription("Collect native stack, CPU registers and FreeRTOS from a manually paused debugger. Supply pauseId, optional captureId, and optional svdRegisters (up to 16 qualified names such as GPIOA.MODER). Use this argument alone.")
        collectSnapshot: JsonObject? = null,
        @McpDescription("Persist a completed capture in this project's diagnostic records. Supply captureId and optional title. Use this argument alone.")
        saveRecord: JsonObject? = null,
        @McpDescription("Use the current oscilloscope time selection. Omit fromNs, toNs, durationSeconds, background and trigger.")
        useSelection: Boolean = false,
    ): McpToolCallResult = query { agent, access ->
        val captureOptions = streamId != null || channelIds != null || durationSeconds != null ||
            fromNs != null || toNs != null || background || exportCsv || trigger != null || useSelection
        val actions = listOfNotNull(cancelRecordingId, attachSnapshot, collectSnapshot, saveRecord)
        require(actions.size <= 1 && (actions.isEmpty() || !captureOptions)) { "Use a single capture action." }
        if (cancelRecordingId != null) {
            return@query access.cancelRecording(cancelRecordingId)
        }
        if (saveRecord != null) {
            require(saveRecord.keys.all { it == "captureId" || it == "title" }) { "saveRecord accepts captureId and title." }
            val frame = access.capture(requireNotNull(saveRecord.string("captureId")) { "captureId is required." })
            return@query diagnostics { it.save(frame, saveRecord.string("title")) }
        }
        if (collectSnapshot != null) {
            require(collectSnapshot.keys.all { it in setOf("pauseId", "captureId", "svdRegisters") }) {
                "collectSnapshot accepts pauseId, captureId and svdRegisters."
            }
            val pauseId = requireNotNull(collectSnapshot.string("pauseId")) { "pauseId is required." }
            val capture = collectSnapshot.string("captureId")
            val registers = collectSnapshot["svdRegisters"]?.let { input ->
                val array = requireNotNull(input as? JsonArray) { "svdRegisters must be an array." }
                require(array.size in 1..16) { "Select 1–16 SVD registers." }
                array.map {
                    val name = (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull
                    requireNotNull(name?.takeIf { it.length in 3..120 && '.' in it && it.none(Char::isISOControl) }) {
                        "Use fully-qualified SVD register names such as GPIOA.MODER."
                    }
                }.distinct()
            }.orEmpty()
            fun ensureCurrent() {
                access.requireEnabled()
                agent.withScopeMcpPause(pauseId) { }
                require(agent.isScopeMcpPauseSessionUnique(pauseId)) { "The paused debugger session is unavailable or its name is ambiguous." }
            }
            val paused = agent.withScopeMcpPause(pauseId) { it }
            capture?.let { ScopeMcpIncidents.verify(access.capture(it), paused) }
            val snapshot = McpDebugSnapshot.current().collect(currentCoroutineContext().project, paused, registers, ::ensureCurrent)
            return@query agent.withScopeMcpPause(pauseId) { pause ->
                val withEvidence = snapshot.copy(timeline = agent.scopePauseEvidence(pause))
                if (capture == null) withEvidence else access.attachCollectedSnapshot(capture, withEvidence)
            }
        }
        if (attachSnapshot != null) {
            val evidence = ScopeMcpSnapshotRequest.read(attachSnapshot)
            val paused = agent.withScopeMcpPause(evidence.pauseId) { it }
            ScopeMcpIncidents.verify(access.capture(evidence.captureId), paused)
            val debuggerId = if (paused.context?.debugSessionKey != null || evidence.result.has("sessionId")) {
                require(agent.isScopeMcpPauseSessionUnique(evidence.pauseId)) { "The paused debugger session is unavailable or its name is ambiguous." }
                McpDebugSnapshot.current().resolveSession(paused)
            } else null
            return@query agent.withScopeMcpPause(evidence.pauseId) { pause ->
                access.attachSnapshot(evidence.captureId, pause, evidence.tool, evidence.result, debuggerId, agent.scopePauseEvidence(pause))
            }
        }
        require(durationSeconds == null || (fromNs == null && toNs == null)) {
            "Use durationSeconds for new samples, or fromNs/toNs for history."
        }
        require(!useSelection || (fromNs == null && toNs == null && durationSeconds == null && !background && trigger == null)) {
            "useSelection cannot be combined with explicit bounds, a duration or a trigger."
        }
        val ids = requireNotNull(channelIds) { "channelIds is required to capture scope data." }
        val frame = liveFrame(agent, requireNotNull(streamId) { "streamId is required to capture scope data." }, ids)
        val selectedIds = ids.toSet()
        if (trigger != null) {
            require(durationSeconds == null && fromNs == null && toNs == null && !background) {
                "Trigger capture already runs in the background. Omit durationSeconds, fromNs, toNs and background."
            }
            return@query access.armTrigger(frame, ids, ScopeMcpTriggerRequest.read(trigger), exportCsv) { agent.scopeMcpFrame(selectedIds) }
        }
        if (background) {
            val seconds = requireNotNull(durationSeconds) { "Background recording requires durationSeconds." }
            return@query access.startRecording(frame, ids, seconds) { agent.scopeMcpFrame(selectedIds) }
        }
        val capture = if (durationSeconds == null) {
            val range = if (useSelection) ScopeMcpData.selectedRange(frame, ids) else ScopeMcpRange(fromNs, toNs)
            ScopeMcpData.capture(frame, ids, range)
        } else {
            access.collectTimedCapture {
                ScopeMcpTimedCapture.collect(frame, ids, durationSeconds) {
                    access.requireEnabled()
                    agent.scopeMcpFrame(selectedIds)
                }
            }
        }
        val summary = ScopeMcpData.read(capture, ids, ScopeMcpRange(null, null), rawLimit = null).channels
        val csv = if (exportCsv) withContext(Dispatchers.IO) {
            access.requireEnabled()
            try {
                ScopeMcpCsv.export(capture)
            } catch (_: IOException) {
                mcpFail("Could not write the capture CSV to the local temporary directory.")
            }
        } else null
        val csvPath = csv?.let { Path.of(it.path) }
        try {
            access.keep(capture, csvPath)
        } catch (error: Throwable) {
            csvPath?.let { runCatching { Files.deleteIfExists(it) } }
            throw error
        }
        capture.status().copy(summary = summary, csv = csv)
    }

    @McpTool(name = "embedded_scope_read", title = "Read and summarize scope samples")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Read the current retained scope data or an immutable capture. Returns exact extrema, missing and gap counts, and optionally bounded raw points. For incremental reads, reuse nextAfterNs with the same channels and view ID. Check retentionClipped and requestedEndReached for incomplete intervals. For full-resolution analysis, use exportCsv on embedded_scope_capture instead of paging raw points. I64/U64 values are decimal strings.")
    suspend fun scopeRead(
        @McpDescription("Live streamId, in-memory capture ID, or persisted diagnostic recordId.")
        viewId: String,
        @McpDescription("One to eight channel IDs. Keep the same selection when continuing with afterNs.")
        channelIds: List<String>,
        @McpDescription("Inclusive start in nanoseconds. Omit for the latest two seconds, or the whole saved capture.")
        fromNs: Long? = null,
        @McpDescription("Inclusive end in nanoseconds. Omit to read through the latest retained sample.")
        toNs: Long? = null,
        @McpDescription("Exclusive start in nanoseconds. Use nextAfterNs from the previous read, instead of fromNs.")
        afterNs: Long? = null,
        @McpDescription("Maximum 1–128 raw points per channel on a common timestamp page. Omit for summary only. Keep toNs fixed when paging a historical interval.")
        rawLimit: Int? = null,
        @McpDescription("Compute mean, population standard deviation and linear drift per second over the selected interval using double precision.")
        includeStatistics: Boolean = false,
        @McpDescription("Return up to two actual extrema per time bucket in timestamp order, with gap flags. Use 1–64 buckets.")
        previewBuckets: Int? = null,
        @McpDescription("Estimate positive-correlation delay of the second channel relative to the first, with a search radius of 1–128 samples. Requires exactly two ordered channels.")
        lagMaxSamples: Int? = null,
        @McpDescription("Read the current oscilloscope time selection on the live stream. Omit fromNs and toNs. Freeze it with embedded_scope_capture before paging if the selection may change.")
        useSelection: Boolean = false,
    ): McpToolCallResult = query { agent, access ->
        require(!useSelection || fromNs == null && toNs == null && !viewId.startsWith("record-") && !viewId.startsWith("capture-")) {
            "useSelection requires the live stream and no explicit bounds."
        }
        val frame = when {
            viewId.startsWith("record-") -> diagnostics { it.replay(viewId) }
            viewId.startsWith("capture-") -> access.capture(viewId)
            else -> liveFrame(agent, viewId, channelIds)
        }
        val range = if (useSelection) ScopeMcpData.selectedRange(frame, channelIds, afterNs = afterNs) else ScopeMcpRange(fromNs, toNs, afterNs)
        ScopeMcpData.read(frame, channelIds, range, rawLimit,
            includeStatistics, previewBuckets, lagMaxSamples)
    }

    @McpTool(name = "embedded_watch_read", title = "Inspect cached Live Watch values")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Read the cached scalar values of variables already configured in Embedded Monitor Live Watch. Null means no supported cached value. This does not evaluate expressions or perform target reads. Treat values as cached when the target is paused, disconnected, or auto-refresh is off.")
    suspend fun watchRead(
        @McpDescription("Zero-based offset, or nextOffset returned by the previous page.")
        offset: Int = 0,
        @McpDescription("Number of items to return, from 1 to 64.")
        limit: Int = 32,
    ): McpToolCallResult = query { agent, _ ->
        require(limit in 1..64 && offset in 0..Int.MAX_VALUE - limit) { "Provide a non-negative offset and a limit of 1 to 64." }
        agent.watchMcpFrame(offset, limit)
    }

    private fun liveFrame(agent: AgentService, id: String, channels: List<String>): ScopeMcpFrame {
        ScopeMcpData.validateChannels(channels)
        val frame = agent.scopeMcpFrame(channels.toSet())
        require(frame.id == id) { "The scope stream changed. Consult embedded_scope_status for the current ID and time bounds." }
        return frame
    }

    private suspend fun query(action: suspend (AgentService, EmbeddedMonitorMcpAccess) -> Any): McpToolCallResult {
        val project = currentCoroutineContext().project
        return withContext(Dispatchers.Default) {
            val access = EmbeddedMonitorMcpAccess.getInstance(project)
            try {
                access.requireEnabled()
                val result = action(AgentService.getInstance(project), access)
                access.requireEnabled()
                val output = jsonResult(result)
                access.requireEnabled()
                output
            } catch (error: IllegalArgumentException) {
                mcpFail(error.message ?: "Invalid Embedded Monitor MCP request.")
            }
        }
    }

    private fun pluginVersion() = (javaClass.classLoader as? PluginAwareClassLoader)?.pluginDescriptor?.version

    private fun jsonResult(value: Any): McpToolCallResult {
        val json = gson.toJson(value)
        return McpToolCallResult.text(json, Json.parseToJsonElement(json).jsonObject)
    }

    private suspend fun <T> diagnostics(action: (ScopeDiagnosticStore) -> T): T {
        val store = ScopeDiagnostics.getInstance(currentCoroutineContext().project).store
        return withContext(Dispatchers.IO) {
            try {
                action(store)
            } catch (_: IOException) {
                mcpFail("Could not read or write the local diagnostic record.")
            }
        }
    }

    private fun JsonObject.string(key: String): String? = if (key !in this) null else
        requireNotNull((this[key] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.contentOrNull?.takeIf { it.isNotBlank() }) {
            "$key must be a non-empty string."
        }

    private companion object {
        val gson = GsonBuilder().serializeNulls().create()
        val embeddedToolNames = setOf("embedded_mcp_self_check", "embedded_scope_status", "embedded_scope_read",
            "embedded_scope_capture", "embedded_watch_read")
        val nativeToolNames = McpDebugSnapshot.namesBySection.values.toSet() +
            McpDebugPermission.entries.flatMap { it.tools } + setOf("xdebug_get_threads", "xdebug_get_frame_values")
    }
}
