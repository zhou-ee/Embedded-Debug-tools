package org.embedded.monitor.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager

class OpenScopeFromDebugAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val session = e.getData(XDebugSession.DATA_KEY)
            ?: e.project?.let { XDebuggerManager.getInstance(it).currentSession }
        e.presentation.isEnabledAndVisible = e.project != null && session?.isStopped == false
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ToolWindowManager.getInstance(project).getToolWindow("EmbeddedScope")?.activate(null)
    }
}
