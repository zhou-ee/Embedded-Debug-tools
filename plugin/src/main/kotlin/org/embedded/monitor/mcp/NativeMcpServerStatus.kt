package org.embedded.monitor.mcp

import com.intellij.mcpserver.impl.McpServerService

internal interface NativeMcpServerStatus {
    fun isRunning(): Boolean
}

/** Registered only when the optional bundled MCP Server plugin is enabled. */
internal class ClionNativeMcpServerStatus : NativeMcpServerStatus {
    override fun isRunning(): Boolean = McpServerService.getInstance().isRunning
}
