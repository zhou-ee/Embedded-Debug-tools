package org.embedded.monitor.log

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.ui.MonitorUiTokens
import org.embedded.monitor.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.AbstractAction
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/**
 * 实时日志标签页：订阅引擎 Log 事件流（含 RTT/UART 日志通道的
 * "[RTT] ..."/"[UART] ..." 行），支持关键字过滤、多选复制、清空与自动滚动开关。
 */
class LogOutputPanel(private val project: Project) : SimpleToolWindowPanel(true, true) {

    private val service = org.embedded.monitor.agent.AgentService.getInstance(project)

    private val allLines = ArrayDeque<String>(MAX_MODEL_LINES)
    private val model = DefaultListModel<String>()
    private val list = JBList(model).apply {
        font = MonitorUiTokens.monoFont(Font.PLAIN, 12f)
        selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        emptyText.text = "暂无实时日志（连接后显示固件 RTT / UART / 引擎日志）"
    }
    private val filterField = SearchTextField(false).apply {
        textEditor.emptyText.text = "过滤日志 (如 [RTT] / [UART] / 关键词)…"
        preferredSize = java.awt.Dimension(JBUI.scale(220), preferredSize.height)
    }
    private val autoScroll = JToggleButton("自动滚动", AllIcons.RunConfigurations.Scroll_down, true)
    private val countLabel = JBLabel("0 行").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private val pendingLines = ConcurrentLinkedQueue<String>()
    private val pendingSize = AtomicInteger(0)
    private val flushScheduled = AtomicBoolean(false)
    @Volatile private var disposed = false

    private val listener: (String) -> Unit = { line -> append(line) }

    init {
        toolbar = buildToolbar()
        setContent(JBScrollPane(list))
        setupListInteraction()
        filterField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = rebuildFilteredModel()
        })
        service.logListeners.add(listener)
        // 回填最近缓冲
        service.recentAgentLogs().forEach { append(it) }
    }

    private fun setupListInteraction() {
        val copyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_C, MonitorUiTokens.menuShortcutKeyMask())
        list.getInputMap(JComponent.WHEN_FOCUSED).put(copyStroke, "log.copy")
        list.actionMap.put("log.copy", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) = copySelectedOrAll(selectedOnly = true)
        })
        MonitorUiTokens.installPopupMenu(list) { e ->
            val idx = list.locationToIndex(e.point)
            if (idx >= 0 && !list.isSelectedIndex(idx)) {
                list.selectedIndex = idx
            }
            JPopupMenu().apply {
                add(JMenuItem("复制选中行", AllIcons.Actions.Copy).apply {
                    isEnabled = !list.isSelectionEmpty
                    addActionListener { copySelectedOrAll(selectedOnly = true) }
                })
                add(JMenuItem("复制当前全部日志", AllIcons.Actions.Copy).apply {
                    isEnabled = this@LogOutputPanel.model.size() > 0
                    addActionListener { copySelectedOrAll(selectedOnly = false) }
                })
                addSeparator()
                add(JMenuItem("清空日志", AllIcons.Actions.GC).apply {
                    isEnabled = allLines.isNotEmpty()
                    addActionListener { clearLogs() }
                })
                show(list, e.x, e.y)
            }
        }
    }

    private fun copySelectedOrAll(selectedOnly: Boolean) {
        val lines = if (selectedOnly) {
            list.selectedValuesList
        } else {
            (0 until model.size()).map { model.getElementAt(it) }
        }
        if (lines.isEmpty()) return
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(lines.joinToString("\n")), null)
    }

    private fun clearLogs() {
        pendingLines.clear()
        pendingSize.set(0)
        allLines.clear()
        model.removeAllElements()
        updateCountLabel()
    }

    private fun currentFilterQuery(): String = filterField.text.trim()

    private fun matchesFilter(line: String, query: String): Boolean =
        query.isEmpty() || line.contains(query, ignoreCase = true)

    private fun rebuildFilteredModel() {
        val query = currentFilterQuery()
        model.removeAllElements()
        for (line in allLines) {
            if (matchesFilter(line, query)) model.addElement(line)
        }
        updateCountLabel()
        if (autoScroll.isSelected && model.size() > 0) {
            list.ensureIndexIsVisible(model.size() - 1)
        }
    }

    private fun updateCountLabel() {
        val query = currentFilterQuery()
        countLabel.text = if (query.isEmpty()) "${model.size()} 行" else "${model.size()} / ${allLines.size} 行"
    }

    private fun buildToolbar(): JComponent {
        val bar = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
            border = JBUI.Borders.empty(2, 4)
        }
        bar.add(filterField)
        autoScroll.font = JBFont.small()
        autoScroll.toolTipText = "开启后新日志自动滚动到底部"
        bar.add(autoScroll)
        val copyBtn = JButton("复制", AllIcons.Actions.Copy).apply {
            font = JBFont.small()
            toolTipText = "复制选中行（未选中时复制全部当前显示日志）"
            addActionListener { copySelectedOrAll(selectedOnly = !list.isSelectionEmpty) }
        }
        bar.add(copyBtn)
        val clear = JButton("清空", AllIcons.Actions.GC).apply {
            font = JBFont.small()
            toolTipText = "清空全部日志缓冲"
            addActionListener { clearLogs() }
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
            val query = currentFilterQuery()
            val startIdx = if (batch.size > MAX_MODEL_LINES) batch.size - MAX_MODEL_LINES else 0
            for (i in startIdx until batch.size) {
                val line = batch[i]
                allLines.addLast(line)
                if (matchesFilter(line, query)) {
                    model.addElement(line)
                }
            }
            while (allLines.size > MAX_MODEL_LINES) {
                allLines.removeFirst()
            }
            if (model.size() > MAX_MODEL_LINES) {
                val excess = model.size() - (MAX_MODEL_LINES - TRIM_CHUNK)
                if (excess >= model.size()) {
                    model.removeAllElements()
                } else if (excess > 0) {
                    model.removeRange(0, excess - 1)
                }
            }
            updateCountLabel()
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
        com.intellij.openapi.util.Disposer.register(content) { panel.shutdown() }
    }
}
