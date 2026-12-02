package org.embedded.monitor.mcp

import com.intellij.mcpserver.McpSessionInvocationMode
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolFilterProvider
import com.intellij.mcpserver.McpToolInvocationMode
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.mcpserver.mcpCallInfo
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.currentCoroutineContext

internal class McpToolExposure private constructor(
    val mode: String,
    val available: Map<String, McpTool>,
    val states: Map<String, String>,
) {
    companion object {
        suspend fun current(names: Set<String>): McpToolExposure {
            val call = currentCoroutineContext().mcpCallInfo
            val options = call.mcpSessionOptions
            val routed = options.invocationMode == McpSessionInvocationMode.VIA_ROUTER
            val mode = if (routed) McpToolInvocationMode.VIA_ROUTER else McpToolInvocationMode.DIRECT
            val registered = McpToolsProvider.EP.extensionList.flatMap { it.getTools() }
                .filter { it.descriptor.name in names }
            val candidates = registered.filter { options.toolFilter?.shouldInclude(it) != false }
            val context = McpToolFilterProvider.McpToolFilterContext(candidates)
            val clientInfo = Implementation(name = call.clientInfo.name, version = call.clientInfo.version)
            McpToolFilterProvider.EP.extensionList.forEach { it.applyFilters(context, clientInfo, options, mode) }
            val configured = registered.mapTo(hashSetOf()) { it.descriptor.name }
            val allowedBySession = candidates.mapTo(hashSetOf()) { it.descriptor.name }
            val routerOnly = context.routerOnlyTools.mapTo(hashSetOf()) { it.descriptor.name }
            val exposed = (if (routed) context.onTools + context.routerOnlyTools else context.onTools)
                .associateBy { it.descriptor.name }
            return McpToolExposure(if (routed) "router" else "direct", exposed, names.associateWith {
                when (it) {
                    in exposed -> "available"
                    in routerOnly -> "router_only"
                    !in configured -> "unavailable"
                    !in allowedBySession -> "excluded_by_session"
                    else -> "disabled"
                }
            })
        }
    }
}
