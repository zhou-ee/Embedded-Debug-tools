package org.embedded.monitor.agent

import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager

internal object NativeDebugView {
    fun current(project: Project): XDebugSession? =
        AgentService.getInstance(project).monitoredDebugSession()
            ?: XDebuggerManager.getInstance(project).currentSession?.takeUnless { it.isStopped }

    fun open(project: Project, session: XDebugSession): Boolean {
        if (project.isDisposed || session.isStopped || session.project !== project) return false
        val manager = RunContentManager.getInstance(project)
        val debugger = XDebuggerManager.getInstance(project)
        val descriptor = manager.allDescriptors.lastOrNull {
            it.executionConsole?.let(debugger::getDebugSession) === session
        } ?: return false
        val window = (manager.getToolWindowByDescriptor(descriptor)
            ?: ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.DEBUG)) ?: return false
        window.activate {
            if (!project.isDisposed && !session.isStopped) manager.selectRunContent(descriptor)
        }
        return true
    }
}
