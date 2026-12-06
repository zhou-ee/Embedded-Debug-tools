package org.embedded.monitor.watch

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.settings.PersistedTuningItem
import org.embedded.monitor.ui.MonitorUiTokens
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.CompletableFuture
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

internal class TuningDialog(
    private val project: Project,
    private val agent: AgentService,
    private val items: MutableList<PersistedTuningItem>,
) : DialogWrapper(project) {
    private data class Reading(val value: String, val status: String)
    private val readings = mutableMapOf<PersistedTuningItem, Reading>()
    private val model = object : AbstractTableModel() {
        private val columns = listOf("变量", "类型", "回读值", "状态")
        override fun getRowCount() = items.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(column: Int) = columns[column]
        override fun getValueAt(row: Int, column: Int): String {
            val item = items[row]
            return when (column) {
                0 -> item.expression
                1 -> item.typeName
                2 -> readings[item]?.value.orEmpty()
                else -> if (agent.tuningSymbol(item) == null) "当前 ELF 无匹配符号或类型已变"
                    else readings[item]?.status ?: "待读取"
            }
        }
    }
    private val table = JBTable(model).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        emptyText.text = "在实时变量监视中右键标量变量 → 固定到调参列表。"
        val mono = MonitorUiTokens.monoFont(Font.PLAIN, 11.5f)
        columnModel.getColumn(2).cellRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable?, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
            ): Component {
                val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                font = mono
                return c
            }
        }
        columnModel.getColumn(3).preferredWidth = JBUI.scale(290)
    }
    private val readAll = JButton("全部读取", AllIcons.Actions.ForceRefresh).apply {
        toolTipText = "读取列表中全部可用参数的当前内存值"
        addActionListener { readAllItems() }
    }
    private val read = JButton("读取当前值", AllIcons.Actions.Refresh).apply {
        toolTipText = "读取选中参数的当前内存值"
        addActionListener { updateValue(write = false) }
    }
    private val edit = JButton("写入并回读…", AllIcons.Actions.Edit).apply {
        toolTipText = "写入新值并立即回读校验 (Enter / 双击)"
        addActionListener { updateValue(write = true) }
    }
    private val remove = JButton("移除", AllIcons.General.Remove).apply {
        toolTipText = "从调参列表中移除选中项 (Delete)"
        addActionListener { removeSelected() }
    }
    private var busy = false
    private var closed = false
    private var displayedEpoch = agent.watchBindingEpoch
    private var wasConnected = connected()
    private val refresh = Timer(300) {
        val connected = connected()
        if (displayedEpoch != agent.watchBindingEpoch || wasConnected != connected) {
            if (displayedEpoch != agent.watchBindingEpoch || !connected) {
                readings.clear()
                if (items.isNotEmpty()) model.fireTableRowsUpdated(0, items.lastIndex)
            }
            displayedEpoch = agent.watchBindingEpoch
            wasConnected = connected
            updateActions()
        }
    }

    init {
        title = "调参列表"
        setOKButtonText("关闭")
        init()
        if (items.isNotEmpty()) table.setRowSelectionInterval(0, 0)
        table.selectionModel.addListSelectionListener { updateActions() }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 2 && edit.isEnabled) {
                    updateValue(write = true)
                }
            }
        })
        table.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_ENTER -> if (edit.isEnabled) { updateValue(write = true); e.consume() }
                    KeyEvent.VK_DELETE, KeyEvent.VK_BACK_SPACE -> if (remove.isEnabled) { removeSelected(); e.consume() }
                }
            }
        })
        updateActions()
        refresh.start()
        if (connected() && items.isNotEmpty()) {
            UIUtil.invokeLaterIfNeeded {
                if (!closed && !project.isDisposed) readAllItems()
            }
        }
    }

    override fun createActions() = arrayOf(okAction)

    override fun getPreferredFocusedComponent(): JComponent = table

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
        preferredSize = JBUI.size(760, 320)
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(6), JBUI.scale(2))).apply {
            add(readAll); add(read); add(edit); add(remove)
        }, BorderLayout.NORTH)
    }

    private fun updateActions() {
        val item = items.getOrNull(table.selectedRow)
        val ready = !busy && connected() && item?.let(agent::tuningSymbol) != null
        val anyReady = !busy && connected() && items.any { agent.tuningSymbol(it) != null }
        readAll.isEnabled = anyReady
        read.isEnabled = ready
        edit.isEnabled = ready
        remove.isEnabled = !busy && item != null
    }

    private fun connected() = agent.engineState == "running" || agent.engineState == "halted"

    private fun readAllItems() {
        val epoch = agent.watchBindingEpoch
        val targets = items.mapNotNull { item -> agent.tuningSymbol(item)?.let { item to it } }
        if (targets.isEmpty() || busy) return
        busy = true
        updateActions()
        val futures = targets.map { (item, node) ->
            agent.readTuningValue(item, node, epoch).handle { bytes, err ->
                Triple(item, node, if (err == null && bytes != null) {
                    Reading(WatchValueFormatter.formatNativeValue(node, bytes), "已读取")
                } else {
                    Reading("", "读取失败（${err?.cause?.message ?: err?.message.orEmpty()}）")
                })
            }
        }
        CompletableFuture.allOf(*futures.toTypedArray()).whenComplete { _, _ ->
            UIUtil.invokeLaterIfNeeded {
                if (closed || project.isDisposed) return@invokeLaterIfNeeded
                busy = false
                if (epoch == agent.watchBindingEpoch) {
                    for (f in futures) {
                        val (item, node, reading) = runCatching { f.join() }.getOrNull() ?: continue
                        val row = items.indexOf(item)
                        if (row >= 0 && agent.tuningSymbol(item) == node) {
                            readings[item] = reading
                            model.fireTableRowsUpdated(row, row)
                        }
                    }
                }
                updateActions()
            }
        }
    }

    private fun updateValue(write: Boolean) {
        val item = items.getOrNull(table.selectedRow) ?: return
        val epoch = agent.watchBindingEpoch
        val node = agent.tuningSymbol(item) ?: return
        val initialVal = readings[item]?.value?.takeIf { it.isNotBlank() }
        val input = if (write) Messages.showInputDialog(
            project,
            "变量 ${item.expression}（类型：${node.typeName}）\n输入新值（支持十进制、0x 十六进制或 true/false）：",
            "调参 · ${item.expression}",
            AllIcons.Actions.Edit,
            initialVal,
            null,
        ) ?: return else null
        val data = input?.let {
            WatchValueFormatter.encodeValue(it.trim(), node.encoding, node.size) ?: run {
                Messages.showErrorDialog(project, "数值无法按 ${node.typeName} 写入。", "调参")
                return
            }
        }
        busy = true
        updateActions()
        val pending = if (data == null) agent.readTuningValue(item, node, epoch).thenApply {
            Reading(WatchValueFormatter.formatNativeValue(node, it), "已读取")
        } else agent.writeMem(node.address, data, epoch, verify = true, current = { agent.tuningSymbol(item) == node }).thenApply {
            Reading(it.bytes?.let { value -> WatchValueFormatter.formatNativeValue(node, value) }.orEmpty(), it.message())
        }
        pending.whenComplete { reading, error ->
            UIUtil.invokeLaterIfNeeded {
                if (closed || project.isDisposed) return@invokeLaterIfNeeded
                busy = false
                val row = items.indexOf(item)
                if (row >= 0 && epoch == agent.watchBindingEpoch && agent.tuningSymbol(item) == node) {
                    readings[item] = reading ?: Reading("", (if (write) "写入未确认" else "读取失败") +
                        "（${error?.cause?.message ?: error?.message.orEmpty()}）")
                    model.fireTableRowsUpdated(row, row)
                } else if (write) {
                    agent.notify("调参现场已切换 · ${item.expression} · ${reading?.status ?: "原写入未确认"}")
                }
                updateActions()
            }
        }
    }

    private fun removeSelected() {
        val index = table.selectedRow.takeIf { it in items.indices } ?: return
        readings.remove(items.removeAt(index))
        model.fireTableRowsDeleted(index, index)
        if (items.isNotEmpty()) table.setRowSelectionInterval(minOf(index, items.lastIndex), minOf(index, items.lastIndex))
        updateActions()
    }

    override fun dispose() {
        closed = true
        refresh.stop()
        super.dispose()
    }
}
