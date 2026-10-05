package org.embedded.monitor.log

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import javax.swing.*
import java.awt.BorderLayout
import java.awt.event.ActionEvent

/**
 * 实时日志标签页：订阅引擎 Log 事件流（含 RTT/UART 日志通道的
 * "[RTT] ..."/"[UART] ..." 行），倒序滚动展示，支持清空与自动滚动开关。
 */
class LogOutputPanel(private val project: Project) : SimpleToolWindowPanel(true, true) {

    private val service = org.embedded.monitor.agent.AgentService.getInstance(project)

    private val model = DefaultListModel<String>()
    private val list = JBList(model).apply {
        font = java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 12)
        selectionMode = ListSelectionModel.SINGLE_SELECTION
    }
    private val autoScroll = JToggleButton("自动滚动", true)
    private val countLabel = JBLabel("0 行").apply { font = JBFont.small() }

    private val listener: (String) -> Unit = { line -> append(line) }

    init {
        toolbar = buildToolbar()
        setContent(JBScrollPane(list))
        service.logListeners.add(listener)
        // 回填最近缓冲
        service.recentAgentLogs().forEach { append(it) }
    }

    private fun buildToolbar(): JComponent {
        val bar = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
        bar.add(JBLabel("实时日志（固件/RTT/UART/引擎）").apply {
            font = JBFont.small(); foreground = UIUtil.getContextHelpForeground()
        })
        autoScroll.font = JBFont.small()
        autoScroll.toolTipText = "开启后新日志自动滚动到底部"
        bar.add(autoScroll)
        val clear = JButton("清空").apply {
            font = JBFont.small()
            addActionListener {
                this@LogOutputPanel.model.removeAllElements()
                countLabel.text = "0 行"
            }
        }
        bar.add(clear)
        bar.add(countLabel)
        return bar
    }

    private fun append(line: String) {
        UIUtil.invokeLaterIfNeeded {
            if (model.size() >= 2000) model.removeRange(0, 199)
            model.addElement(line)
            countLabel.text = "${model.size()} 行"
            if (autoScroll.isSelected && model.size() > 0) {
                list.ensureIndexIsVisible(model.size() - 1)
            }
        }
    }

    fun shutdown() {
        service.logListeners.remove(listener)
    }
}

class LogToolWindowFactory : com.intellij.openapi.wm.ToolWindowFactory {
    override fun shouldBeAvailable(project: Project): Boolean = true
    override fun init(toolWindow: com.intellij.openapi.wm.ToolWindow) {
        toolWindow.stripeTitle = "实时日志"
        toolWindow.title = "实时日志"
    }
    override fun createToolWindowContent(project: Project, toolWindow: com.intellij.openapi.wm.ToolWindow) {
        toolWindow.stripeTitle = "实时日志"
        toolWindow.title = "实时日志"
        val panel = LogOutputPanel(project)
        val content = com.intellij.ui.content.ContentFactory.getInstance()
            .createContent(panel, "实时日志", false)
        toolWindow.contentManager.addContent(content)
        com.intellij.openapi.util.Disposer.register(toolWindow.disposable) { panel.shutdown() }
    }
}
