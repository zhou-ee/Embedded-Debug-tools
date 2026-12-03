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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    private val pendingLines = ConcurrentLinkedQueue<String>()
    private val pendingSize = AtomicInteger(0)
    private val flushScheduled = AtomicBoolean(false)
    @Volatile private var disposed = false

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
                pendingLines.clear()
                pendingSize.set(0)
                this@LogOutputPanel.model.removeAllElements()
                countLabel.text = "0 行"
            }
        }
        bar.add(clear)
        bar.add(countLabel)
        return bar
    }

    private fun append(line: String) {
        if (disposed) return
        // 高频 RTT/UART 日志先入无锁队列，单飞合批冲刷到 EDT，避免逐行 invokeLater 淹没事件队列
        if (pendingSize.incrementAndGet() > MAX_PENDING_LINES) {
            if (pendingLines.poll() != null) pendingSize.decrementAndGet()
        }
        pendingLines.add(line)
        if (flushScheduled.compareAndSet(false, true)) {
            UIUtil.invokeLaterIfNeeded { flushPending() }
        }
    }

    private fun flushPending() {
        flushScheduled.set(false)
        if (disposed) {
            pendingLines.clear()
            pendingSize.set(0)
            return
        }
        val batch = ArrayList<String>(64)
        while (batch.size < MAX_FLUSH_BATCH) {
            val next = pendingLines.poll() ?: break
            pendingSize.decrementAndGet()
            batch.add(next)
        }
        if (batch.isNotEmpty()) {
            val total = model.size() + batch.size
            if (total > MAX_MODEL_LINES) {
                val excess = total - (MAX_MODEL_LINES - TRIM_CHUNK)
                if (excess >= model.size()) {
                    model.removeAllElements()
                } else if (excess > 0) {
                    model.removeRange(0, excess - 1)
                }
            }
            val startIdx = if (batch.size > MAX_MODEL_LINES) batch.size - MAX_MODEL_LINES else 0
            for (i in startIdx until batch.size) {
                model.addElement(batch[i])
            }
            countLabel.text = "${model.size()} 行"
            if (autoScroll.isSelected && model.size() > 0) {
                list.ensureIndexIsVisible(model.size() - 1)
            }
        }
        if (pendingLines.isNotEmpty() && !disposed && flushScheduled.compareAndSet(false, true)) {
            UIUtil.invokeLaterIfNeeded { flushPending() }
        }
    }

    fun shutdown() {
        disposed = true
        service.logListeners.remove(listener)
        pendingLines.clear()
        pendingSize.set(0)
    }

    private companion object {
        const val MAX_MODEL_LINES = 2000
        const val TRIM_CHUNK = 200
        const val MAX_PENDING_LINES = 4000
        const val MAX_FLUSH_BATCH = 512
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
