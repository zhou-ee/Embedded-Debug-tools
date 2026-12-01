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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.embedded.monitor.agent.AgentService
import java.io.IOException

@Suppress("unused")
class EmbeddedMonitorMcpTools : McpToolset {
    @McpTool(name = "embedded_scope_status", title = "Inspect Embedded Monitor scope")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Return live scope state, retained bounds, current CLion debugPause and recent recording IDs. With recordingId, return a background recording or threshold trigger status. With captureId, return a saved capture and its optional paused-debug evidence. Scope time is in nanoseconds. No target I/O.")
    suspend fun scopeStatus(
        @McpDescription("Optional background recording ID from embedded_scope_capture or the recent recording list.")
        recordingId: String? = null,
        @McpDescription("Optional saved capture ID. Return its trigger and attached evidence, when available.")
        captureId: String? = null,
    ): McpToolCallResult = query { agent, access ->
        require(recordingId == null || captureId == null) { "Use either recordingId or captureId." }
        when {
            recordingId != null -> access.recordingStatus(recordingId)
            captureId != null -> access.capture(captureId).status()
            else -> agent.scopeMcpFrame().status().copy(recordings = access.listRecordings())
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
    ): McpToolCallResult = query { agent, access ->
        val captureOptions = streamId != null || channelIds != null || durationSeconds != null ||
            fromNs != null || toNs != null || background || exportCsv || trigger != null
        if (cancelRecordingId != null) {
            require(!captureOptions && attachSnapshot == null) { "Supply only cancelRecordingId to cancel." }
            return@query access.cancelRecording(cancelRecordingId)
        }
        if (attachSnapshot != null) {
            require(!captureOptions) { "Supply only attachSnapshot to associate paused evidence." }
            val evidence = ScopeMcpSnapshotRequest.read(attachSnapshot)
            return@query agent.withScopeMcpPause(evidence.pauseId) { pause ->
                access.attachSnapshot(evidence.captureId, pause, evidence.tool, evidence.result)
            }
        }
        require(durationSeconds == null || (fromNs == null && toNs == null)) {
            "Use durationSeconds for new samples, or fromNs/toNs for history."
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
            ScopeMcpData.capture(frame, ids, ScopeMcpRange(fromNs, toNs))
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
            try {
                ScopeMcpCsv.export(capture)
            } catch (_: IOException) {
                mcpFail("Could not write the capture CSV to the local temporary directory.")
            }
        } else null
        access.keep(capture)
        capture.status().copy(summary = summary, csv = csv)
    }

    @McpTool(name = "embedded_scope_read", title = "Read and summarize scope samples")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Read the current retained scope data or an immutable capture. Returns exact extrema, missing and gap counts, and optionally bounded raw points. For incremental reads, reuse nextAfterNs with the same channels and view ID. Check retentionClipped and requestedEndReached for incomplete intervals. For full-resolution analysis, use exportCsv on embedded_scope_capture instead of paging raw points. I64/U64 values are decimal strings.")
    suspend fun scopeRead(
        @McpDescription("Live streamId from embedded_scope_status or saved streamId from embedded_scope_capture.")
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
    ): McpToolCallResult = query { agent, access ->
        val frame = if (viewId.startsWith("capture-")) access.capture(viewId) else liveFrame(agent, viewId, channelIds)
        ScopeMcpData.read(frame, channelIds, ScopeMcpRange(fromNs, toNs, afterNs), rawLimit,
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
                val json = gson.toJson(result)
                access.requireEnabled()
                McpToolCallResult.text(json, Json.parseToJsonElement(json).jsonObject)
            } catch (error: IllegalArgumentException) {
                mcpFail(error.message ?: "Invalid Embedded Monitor MCP request.")
            }
        }
    }

    private companion object {
        val gson = GsonBuilder().serializeNulls().create()
    }
}
