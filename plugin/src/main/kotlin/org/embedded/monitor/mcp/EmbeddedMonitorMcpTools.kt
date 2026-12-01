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
import kotlinx.serialization.json.jsonObject
import org.embedded.monitor.agent.AgentService

@Suppress("unused")
class EmbeddedMonitorMcpTools : McpToolset {
    @McpTool(name = "embedded_scope_status", title = "Inspect Embedded Monitor scope")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Return the current Embedded Monitor scope stream ID, channel IDs and retained time bounds, pause state, configured rate, and cumulative loss counters. Time is the scope timeline in nanoseconds, even when a variable is used as the chart X axis. No target I/O.")
    suspend fun scopeStatus(): McpToolCallResult = query { agent, _ ->
        agent.scopeMcpFrame().status()
    }

    @McpTool(name = "embedded_scope_capture", title = "Save a scope analysis snapshot")
    @McpToolHints(readOnlyHint = FALSE, destructiveHint = FALSE, openWorldHint = FALSE)
    @McpDescription("Keep an immutable in-memory copy of a retained scope interval for later analysis. This does not change target state or acquisition. Read the returned streamId with embedded_scope_read. Up to 10,000 points per channel and three latest captures per project. Default is the latest two seconds of the selected channels.")
    suspend fun scopeCapture(
        @McpDescription("Current streamId from embedded_scope_status. Refresh on stream change.")
        streamId: String,
        @McpDescription("One to eight channel IDs from embedded_scope_status.")
        channelIds: List<String>,
        @McpDescription("Inclusive start on the scope timeline, in nanoseconds.")
        fromNs: Long? = null,
        @McpDescription("Inclusive end on the scope timeline, in nanoseconds. Defaults to latest retained.")
        toNs: Long? = null,
    ): McpToolCallResult = query { agent, access ->
        val frame = liveFrame(agent, streamId, channelIds)
        val capture = ScopeMcpData.capture(frame, channelIds, ScopeMcpRange(fromNs, toNs))
        access.keep(capture)
        capture.status()
    }

    @McpTool(name = "embedded_scope_read", title = "Read and summarize scope samples")
    @McpToolHints(readOnlyHint = TRUE, openWorldHint = FALSE)
    @McpDescription("Read the current retained scope data or an immutable capture. Returns exact extrema with timestamps, missing and gap counts, and optionally bounded raw points. For live analysis, pass nextAfterNs back as afterNs with the same channels and current stream ID. Check retentionClipped and refresh status on a stale stream. I64/U64 values are decimal strings.")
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
    ): McpToolCallResult = query { agent, access ->
        val frame = if (viewId.startsWith("capture-")) access.capture(viewId) else liveFrame(agent, viewId, channelIds)
        ScopeMcpData.read(frame, channelIds, ScopeMcpRange(fromNs, toNs, afterNs), rawLimit)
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

    private suspend fun query(action: (AgentService, EmbeddedMonitorMcpAccess) -> Any): McpToolCallResult {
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
