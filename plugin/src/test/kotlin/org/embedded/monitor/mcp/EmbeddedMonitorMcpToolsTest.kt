package org.embedded.monitor.mcp

import com.intellij.mcpserver.ClientInfo
import com.intellij.mcpserver.McpCallAdditionalDataElement
import com.intellij.mcpserver.McpCallInfo
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.mcpserver.impl.McpServerService
import com.intellij.testFramework.ProjectRule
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
import org.embedded.monitor.agent.EngineEvent
import org.embedded.monitor.agent.ScopeRawSample
import org.embedded.monitor.core.ValueFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class EmbeddedMonitorMcpToolsTest {
    @get:Rule
    val projectRule = ProjectRule()

    @Test
    fun bundledMcpDiscoversToolsAndChecksProjectConsentOnEachCall() {
        val tools = discoverTools()
        assertEquals(listOf("embedded_scope_capture", "embedded_scope_read", "embedded_scope_status", "embedded_watch_read"),
            tools.keys.sorted())
        val access = EmbeddedMonitorMcpAccess.getInstance(projectRule.project)
        val tool = tools.getValue("embedded_scope_status")
        assertFalse(access.isEnabled())
        assertTrue(runCatching { call(tool) }.exceptionOrNull() is McpExpectedError)
        try {
            access.setEnabled(true)
            val result = call(tool)
            assertFalse(result.isError)
            assertEquals("disconnected", result.structuredContent?.get("targetState")?.jsonPrimitive?.content)
        } finally {
            access.setEnabled(false)
        }
        assertTrue(runCatching { call(tool) }.exceptionOrNull() is McpExpectedError)
    }

    @Test
    fun mcpReadsLiveBatchesAndRetainsCaptureAcrossBindingChanges() {
        val tools = discoverTools()
        val access = EmbeddedMonitorMcpAccess.getInstance(projectRule.project)
        val service = AgentService.getInstance(projectRule.project)
        val channel = checkNotNull(service.addScopeVariable("test_counter", 0x20001000, 4, "unsigned", fixedAddress = true))
        val channelIds = JsonArray(listOf(JsonPrimitive(channel.channelId.toString())))
        val desired = service.javaClass.getDeclaredField("desiredRunning").apply { isAccessible = true }.get(service) as AtomicBoolean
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
        desired.set(true)
        try {
            sample(1.0, 101)
            val live = status().getValue("streamId").jsonPrimitive.content
            val captureResult = call(tools.getValue("embedded_scope_capture"), buildJsonObject {
                put("streamId", live)
                put("channelIds", channelIds)
            })
            val capture = checkNotNull(captureResult.structuredContent).getValue("streamId").jsonPrimitive.content

            val cursor = checkNotNull(read(live).structuredContent).getValue("nextAfterNs").jsonPrimitive.content.toLong()
            sample(1.001, 102)
            assertEquals(listOf("102"), pointValues(read(live, cursor).structuredContent))
            service.setScopeVariableFormat(channel.channelId, ValueFormat.I32)
            sample(1.002, 103)
            assertTrue(runCatching { read(live, cursor) }.exceptionOrNull() is McpExpectedError)
            val rebound = status().getValue("streamId").jsonPrimitive.content
            assertEquals(listOf("103"), pointValues(read(rebound).structuredContent))
            assertEquals(listOf("101"), pointValues(read(capture).structuredContent))
        } finally {
            desired.set(false)
            access.setEnabled(false)
        }
    }

    private fun discoverTools() = McpToolsProvider.EP.extensionList.flatMap { it.getTools() }
        .associateBy { it.descriptor.name }.filterKeys { it.startsWith("embedded_") }

    private fun call(tool: McpTool, args: JsonObject = JsonObject(emptyMap())): McpToolCallResult {
        val context = McpCallAdditionalDataElement(McpCallInfo(
            callId = 1, clientInfo = ClientInfo("EmbeddedMonitorTest", "1"), project = projectRule.project,
            mcpToolDescriptor = tool.descriptor, rawArguments = args, meta = args,
            mcpSessionOptions = McpServerService.McpSessionOptions(McpServerService.AskCommandExecutionMode.ASK),
        ))
        return runBlocking(context) { tool.call(args) }
    }
}
