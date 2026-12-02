package org.embedded.monitor.mcp

import com.intellij.mcpserver.ClientInfo
import com.intellij.mcpserver.McpCallAdditionalDataElement
import com.intellij.mcpserver.McpCallInfo
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpSessionInvocationMode
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolFilterProvider
import com.intellij.mcpserver.McpToolInvocationMode
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.mcpserver.impl.McpServerService
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.testFramework.ProjectRule
import com.intellij.xdebugger.XDebugSession
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.CortexFault
import org.embedded.monitor.agent.EngineEvent
import org.embedded.monitor.agent.ScopeRawSample
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.settings.EmbeddedMonitorSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class EmbeddedMonitorMcpToolsTest {
    @get:Rule
    val projectRule = ProjectRule()

    @Test
    fun bundledMcpAllowsAccessByDefaultAndPersistsProjectOptOut() {
        val tools = discoverTools()
        assertEquals(listOf("embedded_mcp_self_check", "embedded_scope_capture", "embedded_scope_read", "embedded_scope_status", "embedded_watch_read"),
            tools.keys.sorted())
        val project = projectRule.project
        val access = EmbeddedMonitorMcpAccess.getInstance(project)
        val tool = tools.getValue("embedded_scope_status")
        assertTrue(access.isEnabled())
        val result = call(tool)
        assertFalse(result.isError)
        assertEquals("disconnected", result.structuredContent?.get("targetState")?.jsonPrimitive?.content)
        try {
            access.setEnabled(false)
            assertFalse(EmbeddedMonitorMcpAccess(project).isEnabled())
            assertTrue(runCatching { call(tool) }.exceptionOrNull() is McpExpectedError)
        } finally {
            access.setEnabled(true)
        }
        assertTrue(EmbeddedMonitorMcpAccess(project).isEnabled())
        assertFalse(call(tool).isError)
    }

    @Test
    fun selfCheckRedactsScopeWhenDisabledAndReportsActualToolFilters() {
        val access = EmbeddedMonitorMcpAccess.getInstance(projectRule.project)
        val tool = discoverTools().getValue("embedded_mcp_self_check")
        val nativeStatus = "xdebug_get_debugger_status"
        val write = "xdebug_set_variable"
        val original = McpDebugPermissions.enabled.value
        try {
            McpDebugPermissions.setEnabled(emptySet())
            access.setEnabled(true)
            val active = checkNotNull(call(tool).structuredContent)
            assertEquals("direct", active.getValue("connectionMode").jsonPrimitive.content)
            assertEquals("disconnected", active.getValue("scope").jsonObject.getValue("targetState").jsonPrimitive.content)
            val states = active.getValue("tools").jsonObject
            assertTrue(states.getValue(nativeStatus).jsonPrimitive.content in setOf("available", "router_only"))
            assertEquals("disabled", states.getValue(write).jsonPrimitive.content)
            val routed = checkNotNull(call(tool, mode = McpSessionInvocationMode.VIA_ROUTER).structuredContent)
            assertEquals("router", routed.getValue("connectionMode").jsonPrimitive.content)
            assertEquals("available", routed.getValue("tools").jsonObject.getValue(nativeStatus).jsonPrimitive.content)
            assertEquals("disabled", routed.getValue("tools").jsonObject.getValue(write).jsonPrimitive.content)
            access.setEnabled(false)
            val disabled = checkNotNull(call(tool).structuredContent)
            assertEquals("false", disabled.getValue("projectReadAccess").jsonPrimitive.content)
            assertEquals(kotlinx.serialization.json.JsonNull, disabled.getValue("scope"))
            assertTrue(disabled.getValue("tools").jsonObject.getValue("embedded_mcp_self_check").jsonPrimitive.content
                in setOf("available", "router_only"))
        } finally {
            McpDebugPermissions.setEnabled(original)
            access.setEnabled(true)
        }
    }

    @Test
    fun debuggerPermissionsFilterNativeToolsForDirectAndRouterModes() {
        val provider = McpToolFilterProvider.EP.extensionList.filterIsInstance<McpDebugToolFilter>().single()
        val tools = McpToolsProvider.EP.extensionList.flatMap { it.getTools() }
        val newDebuggerTools = ApplicationInfo.getInstance().build.baselineVersion >= 263
        val start = setOf("xdebug_start_debugger_session") +
            if (newDebuggerTools) setOf("xdebug_attach_to_process") else emptySet()
        val breakpoints = if (newDebuggerTools) {
            setOf("xdebug_set_breakpoints", "xdebug_remove_breakpoints", "xdebug_set_breakpoints_muted",
                "xdebug_set_data_breakpoint", "xdebug_remove_data_breakpoint")
        } else {
            setOf("xdebug_set_breakpoint", "xdebug_remove_breakpoint")
        }
        val control = setOf("xdebug_control_session", "xdebug_run_to_line") + breakpoints
        val write = setOf("xdebug_set_variable", "xdebug_evaluate_expression")
        val read = setOf("xdebug_get_debugger_status", "xdebug_get_registers", "xdebug_read_svd_registers") +
            if (newDebuggerTools) setOf("xdebug_list_data_breakpoints", "xdebug_read_freertos_objects") else emptySet()
        val protected = start + control + write
        val names = tools.mapTo(hashSetOf()) { it.descriptor.name }
        assertTrue("Missing bundled tools: ${(protected + read) - names}", names.containsAll(protected + read))
        val original = McpDebugPermissions.enabled.value
        fun exposed(mode: McpToolInvocationMode): Set<String> {
            val context = McpToolFilterProvider.McpToolFilterContext(tools)
            if (mode == McpToolInvocationMode.VIA_ROUTER) context.updateState(routerOnly = true) {
                it.descriptor.name.startsWith("xdebug_")
            }
            provider.applyFilters(context, null, null, mode)
            return (context.onTools + context.routerOnlyTools).mapTo(hashSetOf()) { it.descriptor.name }
        }
        try {
            for (mode in McpToolInvocationMode.entries) {
                McpDebugPermissions.setEnabled(emptySet())
                val closed = exposed(mode)
                assertTrue(closed.containsAll(read))
                assertTrue(closed.intersect(protected).isEmpty())
                for ((permission, allowed) in McpDebugPermission.entries.zip(listOf(start, control, write))) {
                    McpDebugPermissions.setEnabled(setOf(permission))
                    assertEquals(allowed, exposed(mode).intersect(protected))
                }
            }
        } finally {
            McpDebugPermissions.setEnabled(original)
        }
    }

    @Test
    fun pausedSnapshotReadsOnlyTheResolvedSessionAndKeepsSuccessfulSections() {
        val native = McpToolsProvider.EP.extensionList.flatMap { it.getTools() }.associateBy { it.descriptor.name }
        val requests = mutableListOf<Pair<String, JsonObject>>()
        fun tool(name: String, response: String) = object : McpTool by native.getValue(name) {
            override suspend fun call(args: JsonObject): McpToolCallResult {
                requests += name to args
                val json = kotlinx.serialization.json.Json.parseToJsonElement(response).jsonObject
                return McpToolCallResult.text(response, json)
            }
        }
        val status = "xdebug_get_debugger_status"
        val stack = "xdebug_get_stack"
        val registers = "xdebug_get_registers"
        val adapter = McpDebugSnapshot(mapOf(
            status to tool(status, """{"sessions":[{"name":"debug","state":"paused","sessionId":"session-1"},{"name":"other","state":"paused","sessionId":"session-2"}]}"""),
            stack to tool(stack, """{"sessionId":"session-1","frames":[]}"""),
            registers to tool(registers, """{"sessionId":"session-2","registers":[]}"""),
        ))
        val pause = ScopeMcpDebugPause("pause", "live", 10, 12, "debug")
        val snapshot = runBlocking { adapter.collect(projectRule.project, pause, emptyList()) { } }
        assertEquals("session-1", snapshot.debuggerSessionId)
        assertEquals("ok", snapshot.sections.getValue("stack").state)
        assertEquals("error", snapshot.sections.getValue("registers").state)
        assertEquals("unavailable", snapshot.sections.getValue("freertos").state)
        assertEquals("skipped", snapshot.sections.getValue("svd").state)
        assertEquals(listOf(status, stack, registers), requests.map { it.first })
        assertTrue(requests.drop(1).all { it.second["sessionId"]?.jsonPrimitive?.content == "session-1" })

        val svd = "xdebug_read_svd_registers"
        val temporarySvd = Files.createTempFile("snapshot-registers-", ".svd")
        Files.writeString(temporarySvd, """
            <device><name>Test</name><size>32</size><peripherals><peripheral>
              <name>DEVICE</name><baseAddress>0x40000000</baseAddress><registers>
                <register><name>DATA</name><addressOffset>0</addressOffset></register>
                <register><name>STATUS</name><addressOffset>4</addressOffset><readAction>clear</readAction></register>
              </registers>
            </peripheral></peripherals></device>
        """.trimIndent())
        val settings = EmbeddedMonitorSettings.getInstance(projectRule.project)
        val previousSvd = settings.svdPath
        try {
            settings.update { it.svdPath = temporarySvd.toString() }
            requests.clear()
            val withSvd = McpDebugSnapshot(mapOf(
                status to tool(status, """{"sessions":[{"name":"debug","state":"paused","sessionId":"session-1"}]}"""),
                svd to tool(svd, """{"sessionId":"session-1","registers":[]}"""),
            ))
            val response = runBlocking {
                withSvd.collect(projectRule.project, pause, listOf("DEVICE.DATA", "DEVICE.STATUS")) { }
            }
            assertEquals("partial", response.sections.getValue("svd").state)
            assertEquals(listOf(JsonPrimitive("DEVICE.DATA")), requests.last().second.getValue("registers").jsonArray)
        } finally {
            settings.update { it.svdPath = previousSvd }
            Files.deleteIfExists(temporarySvd)
        }
    }

    @Test
    fun triggerKeepsWaveformAndAssociatesOnlyTheCurrentDebugPause() {
        val tools = discoverTools()
        val service = AgentService.getInstance(projectRule.project)
        val access = EmbeddedMonitorMcpAccess.getInstance(projectRule.project)
        val channelId = checkNotNull(service.addScopeVariable("trigger_test", 0x20001000, 4, "unsigned",
            fixedAddress = true)).channelId.toString()
        val desired = service.javaClass.getDeclaredField("desiredRunning").apply { isAccessible = true }.get(service) as AtomicBoolean
        val state = service.javaClass.getDeclaredField("engineState").apply { isAccessible = true }
        val receive = service.javaClass.getDeclaredMethod("onEngineEvent", EngineEvent::class.java).apply { isAccessible = true }
        fun sample(ms: Int, value: Int) = receive.invoke(service, EngineEvent.ScopeData(
            listOf(ScopeRawSample(ms / 1000.0, mapOf("0x20001000" to byteArrayOf(value.toByte(), 0, 0, 0)))),
            intervalUs = 1000,
        ))
        fun callJson(name: String, args: JsonObject = JsonObject(emptyMap())) =
            checkNotNull(call(tools.getValue(name), args).structuredContent)
        val captureTool = "embedded_scope_capture"
        val statusTool = "embedded_scope_status"
        val session = Proxy.newProxyInstance(XDebugSession::class.java.classLoader, arrayOf(XDebugSession::class.java)) { _, method, _ ->
            when (method.name) {
                "isPaused", "isSuspended" -> true
                "getSessionName" -> "Mock debugger"
                else -> error("Unexpected debug call: ${method.name}")
            }
        } as XDebugSession
        fun pauseEvent(name: String) =
            service.javaClass.getDeclaredMethod(name, XDebugSession::class.java).apply { isAccessible = true }.invoke(service, session)
        desired.set(true)
        val originalState = state.get(service)
        state.set(service, "running")
        var archive: Path? = null
        try {
            sample(1000, 20) // Arming while already above the threshold must not trigger.
            val stream = callJson(statusTool).getValue("streamId").jsonPrimitive.content
            val ids = JsonArray(listOf(JsonPrimitive(channelId)))
            val armed = callJson(captureTool, buildJsonObject {
                put("streamId", stream)
                put("channelIds", ids)
                put("trigger", buildJsonObject {
                    put("channelId", channelId)
                    put("threshold", 10)
                    put("beforeMs", 2)
                    put("afterMs", 1)
                })
            })
            val recordingId = armed.getValue("recordingId").jsonPrimitive.content
            assertEquals("armed", armed.getValue("state").jsonPrimitive.content)
            // The first apparent crossing lands after a missing interval. Only the next sampled edge counts.
            sample(1001, 1)
            sample(1004, 20)
            sample(1005, 2)
            sample(1006, 21)
            sample(1007, 3)
            sample(1008, 4)
            pauseEvent("markScopeMcpPause")
            val fault = CortexFault(0x410FC241, 0x00008200, 0x40000000, null, 0x90001234,
                3, 0x08001000, null, null, listOf("PRECISERR", "FORCED"), null)
            receive.invoke(service, EngineEvent.Fault(fault))
            fun recording() = callJson(statusTool, buildJsonObject { put("recordingId", recordingId) })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var completed = recording()
            while (completed.getValue("state").jsonPrimitive.content in setOf("armed", "triggered") && System.nanoTime() < deadline) {
                Thread.sleep(10)
                completed = recording()
            }
            assertEquals(completed.toString(), "completed", completed.getValue("state").jsonPrimitive.content)
            val captureId = completed.getValue("captureId").jsonPrimitive.content
            assertEquals("21", completed.getValue("crossing").jsonObject.getValue("point").jsonObject.getValue("value").jsonPrimitive.content)
            val samples = callJson("embedded_scope_read", buildJsonObject {
                put("viewId", captureId)
                put("channelIds", ids)
                put("includeStatistics", true)
                put("previewBuckets", 1)
                put("rawLimit", 10)
            }).getValue("channels").jsonArray.single().jsonObject
            assertEquals(listOf("20", "2", "21", "3"), samples.getValue("points").jsonArray.map { it.jsonObject.getValue("value").jsonPrimitive.content })
            assertEquals("4", samples.getValue("statistics").jsonObject.getValue("finitePoints").jsonPrimitive.content)
            assertEquals(2, samples.getValue("preview").jsonArray.size)
            val pauseId = callJson(statusTool).getValue("debugPause").jsonObject.getValue("pauseId").jsonPrimitive.content
            val attachArgs = buildJsonObject {
                put("attachSnapshot", buildJsonObject {
                    put("captureId", captureId)
                    put("pauseId", pauseId)
                    put("tool", "xdebug_get_registers")
                    put("result", buildJsonObject { put("pc", "0x08000400") })
                })
            }
            val incident = callJson(captureTool, attachArgs)
            assertEquals("2000000", incident.getValue("lastSampleMinusTriggerNs").jsonPrimitive.content)
            val saved = callJson(statusTool, buildJsonObject { put("captureId", captureId) })
            val savedFault = saved.getValue("timeline").jsonArray.single { it.jsonObject.getValue("kind").jsonPrimitive.content == "FAULT" }.jsonObject
            assertEquals("HOST_OBSERVED", savedFault.getValue("clock").jsonPrimitive.content)
            assertEquals(pauseId, savedFault.getValue("pauseId").jsonPrimitive.content)
            assertEquals("1008000000", savedFault.getValue("anchorNs").jsonPrimitive.content)
            assertEquals(fault.bfar.toString(), savedFault.getValue("fault").jsonObject.getValue("bfar").jsonPrimitive.content)
            assertEquals("0x08000400", saved.getValue("incident").jsonObject.getValue("clientSuppliedResults").jsonObject
                .getValue("xdebug_get_registers").jsonObject.getValue("pc").jsonPrimitive.content)
            val persisted = callJson(captureTool, buildJsonObject {
                put("saveRecord", buildJsonObject {
                    put("captureId", captureId)
                    put("title", "Captured waveform")
                })
            })
            archive = Path.of(persisted.getValue("path").jsonPrimitive.content)
            val recordId = persisted.getValue("record").jsonObject.getValue("recordId").jsonPrimitive.content
            pauseEvent("onDebugSessionBeforeResume")
            assertTrue(runCatching { callJson(captureTool, attachArgs) }.exceptionOrNull() is McpExpectedError)
            access.setEnabled(false)
            access.setEnabled(true)
            val reopened = callJson("embedded_scope_read", buildJsonObject {
                put("viewId", recordId)
                put("channelIds", ids)
                put("rawLimit", 10)
            })
            assertEquals(samples.getValue("points"),
                reopened.getValue("channels").jsonArray.single().jsonObject.getValue("points"))
            val replayed = callJson(statusTool, buildJsonObject { put("recordId", recordId) })
            assertEquals(saved.getValue("timeline"), replayed.getValue("scope").jsonObject.getValue("timeline"))
        } finally {
            archive?.let { Files.deleteIfExists(it) }
            pauseEvent("clearScopeMcpPause")
            state.set(service, originalState)
            desired.set(false)
            access.setEnabled(false)
            access.setEnabled(true)
        }
    }

    @Test
    fun mcpReadsLiveBatchesAndRetainsCaptureAcrossBindingChanges() {
        val tools = discoverTools()
        val access = EmbeddedMonitorMcpAccess.getInstance(projectRule.project)
        val service = AgentService.getInstance(projectRule.project)
        val channel = checkNotNull(service.addScopeVariable("test_counter", 0x20001000, 4, "unsigned", fixedAddress = true))
        val channelIds = JsonArray(listOf(JsonPrimitive(channel.channelId.toString())))
        val desired = service.javaClass.getDeclaredField("desiredRunning").apply { isAccessible = true }.get(service) as AtomicBoolean
        val stateChange = service.javaClass.getDeclaredField("lastStateChangeAt").apply { isAccessible = true }
        val lastStateChange = stateChange.getLong(service)
        val receive = service.javaClass.getDeclaredMethod("onEngineEvent", EngineEvent::class.java).apply { isAccessible = true }
        fun sample(t: Double, value: Byte) = receive.invoke(service,
            EngineEvent.ScopeData(listOf(ScopeRawSample(t, mapOf("0x20001000" to byteArrayOf(value, 0, 0, 0))))))
        fun status() = checkNotNull(call(tools.getValue("embedded_scope_status")).structuredContent)
        fun read(id: String, afterNs: Long? = null) = call(tools.getValue("embedded_scope_read"), buildJsonObject {
            put("viewId", id)
            put("channelIds", channelIds)
            put("rawLimit", 10)
            afterNs?.let { put("afterNs", it) }
        })
        fun pointValues(result: JsonObject?) = checkNotNull(result).getValue("channels").jsonArray.single().jsonObject
            .getValue("points").jsonArray.map { it.jsonObject.getValue("value").jsonPrimitive.content }

        access.setEnabled(true)
        // Keep the production reconnect timer out of this synthetic, sample-only session.
        stateChange.setLong(service, Long.MAX_VALUE)
        desired.set(true)
        try {
            sample(1.0, 101)
            val live = status().getValue("streamId").jsonPrimitive.content
            val captureResult = call(tools.getValue("embedded_scope_capture"), buildJsonObject {
                put("streamId", live)
                put("channelIds", channelIds)
                put("exportCsv", true)
            })
            val metadata = checkNotNull(captureResult.structuredContent)
            val capture = metadata.getValue("streamId").jsonPrimitive.content
            val csv = metadata.getValue("csv").jsonObject
            assertEquals("1", csv.getValue("rows").jsonPrimitive.content)
            val exported = Path.of(csv.getValue("path").jsonPrimitive.content)
            try {
                assertTrue(Files.readString(exported).contains("1000000000,0,101,0,0"))
            } finally {
                Files.deleteIfExists(exported)
            }

            val cursor = checkNotNull(read(live).structuredContent).getValue("nextAfterNs").jsonPrimitive.content.toLong()
            sample(1.001, 102)
            assertEquals(listOf("102"), pointValues(read(live, cursor).structuredContent))
            service.setScopeSelection(live, 1_000_000_000, 1_000_500_000)
            assertEquals("1000500000", status().getValue("selection").jsonObject.getValue("bounds").jsonObject
                .getValue("toNs").jsonPrimitive.content)
            val selectedRead = call(tools.getValue("embedded_scope_read"), buildJsonObject {
                put("viewId", live)
                put("channelIds", channelIds)
                put("useSelection", true)
                put("rawLimit", 10)
            })
            assertEquals(listOf("101"), pointValues(selectedRead.structuredContent))

            val timerStarted = access.javaClass.getDeclaredField("timedCaptureRunning")
                .apply { isAccessible = true }.get(access) as AtomicBoolean
            val timed = CompletableFuture.supplyAsync {
                call(tools.getValue("embedded_scope_capture"), buildJsonObject {
                    put("streamId", live)
                    put("channelIds", channelIds)
                    put("durationSeconds", 1)
                })
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!timerStarted.get() && !timed.isDone && System.nanoTime() < deadline) Thread.sleep(1)
            assertTrue(timerStarted.get())
            sample(1.25, 104)
            sample(2.002, 105)
            val lastSample = status().getValue("channels").jsonArray.single().jsonObject.getValue("latestNs")
            assertTrue(lastSample.jsonPrimitive.content.toLong() >= 2_001_000_000L)
            // Let the capture's own timeout surface on a heavily loaded IDE test runner.
            val timedId = checkNotNull(timed.get(10, TimeUnit.SECONDS).structuredContent)
                .getValue("streamId").jsonPrimitive.content
            assertEquals(listOf("104"), pointValues(read(timedId).structuredContent))

            service.setScopeVariableFormat(channel.channelId, ValueFormat.I32)
            sample(2.003, 103)
            assertTrue(runCatching { read(live, cursor) }.exceptionOrNull() is McpExpectedError)
            val rebound = status().getValue("streamId").jsonPrimitive.content
            assertEquals("null", status().getValue("selection").toString())
            assertEquals(listOf("103"), pointValues(read(rebound).structuredContent))
            assertEquals(listOf("101"), pointValues(read(capture).structuredContent))
        } finally {
            desired.set(false)
            stateChange.setLong(service, lastStateChange)
            access.setEnabled(false)
            access.setEnabled(true)
        }
    }

    @Test
    fun backgroundRecordingSurvivesCallingContextAndReturnsPartialCsvOnCancel() {
        val tools = discoverTools()
        val service = AgentService.getInstance(projectRule.project)
        val access = EmbeddedMonitorMcpAccess.getInstance(projectRule.project)
        val channel = checkNotNull(service.addScopeVariable("recording_test", 0x20001000, 4, "unsigned", fixedAddress = true))
        val desired = service.javaClass.getDeclaredField("desiredRunning").apply { isAccessible = true }.get(service) as AtomicBoolean
        val receive = service.javaClass.getDeclaredMethod("onEngineEvent", EngineEvent::class.java).apply { isAccessible = true }
        fun sample(t: Double) = receive.invoke(service, EngineEvent.ScopeData(
            listOf(ScopeRawSample(t, mapOf("0x20001000" to byteArrayOf(1, 0, 0, 0)))), intervalUs = 1000,
        ))
        fun callJson(name: String, args: JsonObject = JsonObject(emptyMap())) =
            checkNotNull(call(tools.getValue(name), args).structuredContent)
        fun status(id: String) = callJson("embedded_scope_status", buildJsonObject { put("recordingId", id) })
        val exported = mutableListOf<Path>()
        fun assertCsvRows(record: JsonObject, expected: Int) {
            val csv = record.getValue("csv").jsonObject
            val path = Path.of(csv.getValue("path").jsonPrimitive.content)
            exported.add(path)
            assertEquals(expected, csv.getValue("rows").jsonPrimitive.content.toInt())
            assertEquals(expected + 1, Files.readAllLines(path).size)
        }
        fun poll(id: String, predicate: (JsonObject) -> Boolean): JsonObject {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                val value = status(id)
                if (predicate(value)) return value
                Thread.sleep(10)
            } while (System.nanoTime() < deadline)
            error("Recording $id did not reach the expected state: ${status(id)}")
        }

        access.setEnabled(true)
        desired.set(true)
        try {
            sample(1.0)
            val live = callJson("embedded_scope_status").getValue("streamId").jsonPrimitive.content
            val startArgs = buildJsonObject {
                put("streamId", live)
                put("channelIds", JsonArray(listOf(JsonPrimitive(channel.channelId.toString()))))
                put("durationSeconds", 1)
                put("background", true)
            }
            fun startRecording(): String {
                val start = callJson("embedded_scope_capture", startArgs)
                assertEquals("recording", start.getValue("state").jsonPrimitive.content)
                return start.getValue("recordingId").jsonPrimitive.content
            }
            val id = startRecording()
            assertTrue(runCatching { callJson("embedded_scope_capture", startArgs) }.exceptionOrNull() is McpExpectedError)
            val recent = callJson("embedded_scope_status").getValue("recordings").jsonArray
            assertEquals(id, recent.first().jsonObject.getValue("recordingId").jsonPrimitive.content)
            sample(1.001)
            sample(1.004)
            sample(2.010)
            val completed = poll(id) { it.getValue("state").jsonPrimitive.content == "completed" }
            assertCsvRows(completed, 2)
            val quality = completed.getValue("quality").jsonObject.getValue("channels").jsonArray.single().jsonObject
            assertEquals("1", quality.getValue("gapCount").jsonPrimitive.content)

            val partial = startRecording()
            sample(2.011)
            poll(partial) { it.getValue("rowsWritten").jsonPrimitive.content == "1" }
            callJson("embedded_scope_capture", buildJsonObject { put("cancelRecordingId", partial) })
            assertCsvRows(poll(partial) { it.getValue("state").jsonPrimitive.content == "cancelled" }, 1)

            val stale = startRecording()
            sample(2.012)
            poll(stale) { it.getValue("rowsWritten").jsonPrimitive.content == "1" }
            service.setScopeVariableFormat(channel.channelId, ValueFormat.I32)
            val interrupted = poll(stale) { it.getValue("state").jsonPrimitive.content == "interrupted" }
            assertTrue(interrupted.getValue("reason").jsonPrimitive.content.contains("stream changed"))
            assertCsvRows(interrupted, 1)
        } finally {
            desired.set(false)
            access.setEnabled(false)
            access.setEnabled(true)
            exported.forEach { Files.deleteIfExists(it) }
        }
    }

    private fun discoverTools() = McpToolsProvider.EP.extensionList.flatMap { it.getTools() }
        .associateBy { it.descriptor.name }.filterKeys { it.startsWith("embedded_") }

    private fun call(
        tool: McpTool, args: JsonObject = JsonObject(emptyMap()), mode: McpSessionInvocationMode = McpSessionInvocationMode.DIRECT,
    ): McpToolCallResult {
        val context = McpCallAdditionalDataElement(McpCallInfo(
            callId = 1, clientInfo = ClientInfo("EmbeddedMonitorTest", "1"), project = projectRule.project,
            mcpToolDescriptor = tool.descriptor, rawArguments = args, meta = args,
            mcpSessionOptions = McpServerService.McpSessionOptions(McpServerService.AskCommandExecutionMode.ASK, invocationMode = mode),
        ))
        return runBlocking(context) { tool.call(args) }
    }
}
