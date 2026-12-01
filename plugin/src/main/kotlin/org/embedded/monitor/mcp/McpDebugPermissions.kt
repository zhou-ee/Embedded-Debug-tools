package org.embedded.monitor.mcp

import com.intellij.ide.util.PropertiesComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class McpDebugPermission(val key: String, val tools: Set<String>) {
    START("start", setOf("xdebug_start_debugger_session", "xdebug_attach_to_process")),
    CONTROL("control", setOf(
        "xdebug_control_session", "xdebug_run_to_line",
        "xdebug_set_breakpoint", "xdebug_remove_breakpoint", // CLion 2026.2
        "xdebug_set_breakpoints", "xdebug_remove_breakpoints", "xdebug_set_breakpoints_muted",
        "xdebug_set_data_breakpoint", "xdebug_remove_data_breakpoint",
    )),
    WRITE("write", setOf("xdebug_set_variable", "xdebug_evaluate_expression")),
}

/** CLion exposes one MCP tool registry per IDE instance, shared by open projects. */
internal object McpDebugPermissions {
    private fun property(permission: McpDebugPermission) = "embedded.monitor.mcp.debug.${permission.key}"
    private val selection = MutableStateFlow(
        McpDebugPermission.entries.filterTo(mutableSetOf()) { PropertiesComponent.getInstance().getBoolean(property(it)) }
            .toSet()
    )
    val enabled: StateFlow<Set<McpDebugPermission>> get() = selection

    fun setEnabled(permissions: Set<McpDebugPermission>) {
        val properties = PropertiesComponent.getInstance()
        McpDebugPermission.entries.forEach { properties.setValue(property(it), it in permissions, false) }
        selection.value = permissions.toSet()
    }
}
