package org.embedded.monitor.mcp

import com.intellij.mcpserver.McpToolFilterProvider
import com.intellij.mcpserver.McpToolFilterProvider.McpToolFilterContext
import com.intellij.mcpserver.McpToolInvocationMode
import com.intellij.mcpserver.impl.McpServerService
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class McpDebugToolFilter : McpToolFilterProvider {
    override fun applyFilters(
        context: McpToolFilterContext,
        clientInfo: Implementation?,
        sessionOptions: McpServerService.McpSessionOptions?,
        invocationMode: McpToolInvocationMode,
    ) {
        val enabled = McpDebugPermissions.enabled.value
        val blocked = McpDebugPermission.entries.filter { it !in enabled }.flatMapTo(hashSetOf()) { it.tools }
        context.updateState(enabled = false) { it.descriptor.name in blocked }
    }

    override fun getUpdates(
        clientInfo: Implementation?,
        scope: CoroutineScope,
        sessionOptions: McpServerService.McpSessionOptions?,
        invocationMode: McpToolInvocationMode,
    ): Flow<Unit> = McpDebugPermissions.enabled.map { }
}
