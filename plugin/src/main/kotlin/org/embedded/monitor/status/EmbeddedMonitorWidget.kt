package org.embedded.monitor.status

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.Consumer
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.DebugMonitorTab
import org.embedded.monitor.settings.ConnectionDiagnosticsDialog
import org.embedded.monitor.settings.EmbeddedMonitorConfigurable
import java.awt.Component
import java.awt.event.MouseEvent

/**
 * 状态栏 Widget（参考 JetBrains Serial Monitor 的模式）：
 * 常驻显示监视状态，点击弹出快捷菜单（切换示波器 / 实时监视 / 寄存器 / 日志 / 连接与诊断 / 设置）。
 */
class EmbeddedMonitorWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {

    companion object {
        const val ID = "EmbeddedMonitorWidget"
    }

    private var statusBar: StatusBar? = null
    private val timer = javax.swing.Timer(1000) { update() }
    private var lastText: String? = null

    init {
        // 生命周期：工厂 disposeWidget → dispose() 停表。widget 不进 Disposer 树，
        // 在这里挂 Disposer.register(this) 永远不会触发（会导致 project 泄漏）。
        timer.start()
    }

    private fun serviceIfCreated(): AgentService? =
        if (project.isDisposed) null else project.getServiceIfCreated(AgentService::class.java)

    private fun update() {
        if (project.isDisposed) {
            timer.stop()
            return
        }
        val t = text()
        if (t != lastText) {
            lastText = t
            statusBar?.updateWidget(ID)
        }
    }

    private fun text(): String = when (serviceIfCreated()?.engineState) {
        "running" -> "EM [ON] 监视中"
        "halted" -> "EM [PAUSE] 已暂停"
        "connecting" -> "EM [...] 连接中"
        else -> "EM [OFF] 未连接"
    }

    override fun ID(): String = ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
    }

    override fun getTooltipText(): String {
        val s = serviceIfCreated()
        val esc = StringUtil::escapeXmlEntities
        val stateLine = when (s?.engineState) {
            "running" -> "监视中 | ${esc(s.engineDescription)}"
            "halted" -> "目标已暂停"
            "connecting" -> "连接中..."
            else -> "未连接"
        }
        val elfLine = s?.elfPath?.let { "<br/>ELF: ${esc(java.io.File(it).name)}" } ?: ""
        return "<html><b>Embedded Monitor</b><br/>$stateLine$elfLine<br/>点击打开快捷操作菜单</html>"
    }

    override fun getText(): String = text()

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    /** 打开实时变量监视（优先激活当前调试会话 Tab，否则打开右侧工具窗）。 */
    fun click(): Runnable? = Runnable { openLiveWatch() }

    private fun openLiveWatch() {
        if (project.isDisposed) return
        val currentSession = com.intellij.xdebugger.XDebuggerManager.getInstance(project)?.currentSession
        val ui = currentSession?.ui
        val content = ui?.let(DebugMonitorTab.LiveWatch::find)
        if (ui != null && content != null) {
            val twDebug = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.DEBUG)
            twDebug?.activate { ui.selectAndFocus(content, true, true) }
                ?: ui.selectAndFocus(content, true, true)
            return
        }
        ToolWindowManager.getInstance(project).getToolWindow("EmbeddedLiveWatch")?.activate(null)
    }

    private fun openToolWindow(id: String) {
        if (project.isDisposed) return
        ToolWindowManager.getInstance(project).getToolWindow(id)?.activate(null)
    }

    private fun showQuickMenu(e: MouseEvent) {
        if (project.isDisposed) return
        val s = serviceIfCreated()
        val connected = s?.engineState == "running" || s?.engineState == "halted" || s?.engineState == "connecting"
        val group = DefaultActionGroup().apply {
            add(object : DumbAwareAction("打开实时变量监视", null, AllIcons.Debugger.Watch) {
                override fun actionPerformed(ev: AnActionEvent) = openLiveWatch()
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("打开寄存器实时监视", null, AllIcons.Debugger.Db_primitive) {
                override fun actionPerformed(ev: AnActionEvent) = openToolWindow("EmbeddedRegisters")
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("打开示波器", null, AllIcons.Toolwindows.ToolWindowPalette) {
                override fun actionPerformed(ev: AnActionEvent) = openToolWindow("EmbeddedScope")
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("打开实时日志", null, AllIcons.Debugger.Console) {
                override fun actionPerformed(ev: AnActionEvent) = openToolWindow("EmbeddedLog")
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            addSeparator()
            if (connected) {
                add(object : DumbAwareAction("断开采样引擎", null, AllIcons.Actions.Suspend) {
                    override fun actionPerformed(ev: AnActionEvent) {
                        serviceIfCreated()?.disconnectEngine()
                    }
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                })
            } else {
                add(object : DumbAwareAction("连接并启动监视", null, AllIcons.Actions.Execute) {
                    override fun actionPerformed(ev: AnActionEvent) {
                        val svc = AgentService.getInstance(project)
                        svc.connectEngine()
                    }
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                })
            }
            add(object : DumbAwareAction("嵌入式连接诊断…", null, AllIcons.General.InspectionsEye) {
                override fun actionPerformed(ev: AnActionEvent) {
                    ConnectionDiagnosticsDialog(project).show()
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : DumbAwareAction("插件设置…", null, AllIcons.General.Settings) {
                override fun actionPerformed(ev: AnActionEvent) {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, EmbeddedMonitorConfigurable::class.java)
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }
        val popup = JBPopupFactory.getInstance().createActionGroupPopup(
            "Embedded Monitor",
            group,
            SimpleDataContext.getProjectContext(project),
            JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
            false,
        )
        popup.show(RelativePoint(e))
    }

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer { e -> showQuickMenu(e) }

    override fun dispose() {
        timer.stop()
        statusBar = null
    }
}
