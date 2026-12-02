package org.embedded.monitor.watch

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.settings.PersistedTuningItem
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.table.AbstractTableModel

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
        emptyText.text = "在实时变量监视中右键固定一个参数。"
        getColumnModel().getColumn(3).preferredWidth = 290
    }
    private val read = JButton("读取当前值").apply { addActionListener { updateValue(write = false) } }
    private val edit = JButton("写入并回读…").apply { addActionListener { updateValue(write = true) } }
    private val remove = JButton("移除").apply { addActionListener { removeSelected() } }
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
        updateActions()
        refresh.start()
    }

    override fun createActions() = arrayOf(okAction)

    override fun getPreferredFocusedComponent(): JComponent = table

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        preferredSize = JBUI.size(740, 300)
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEADING)).apply { add(read); add(edit); add(remove) }, BorderLayout.NORTH)
    }

    private fun updateActions() {
        val item = items.getOrNull(table.selectedRow)
        val ready = !busy && connected() && item?.let(agent::tuningSymbol) != null
        read.isEnabled = ready
        edit.isEnabled = ready
        remove.isEnabled = !busy && item != null
    }

    private fun connected() = agent.engineState == "running" || agent.engineState == "halted"

    private fun updateValue(write: Boolean) {
        val item = items.getOrNull(table.selectedRow) ?: return
        val epoch = agent.watchBindingEpoch
        val node = agent.tuningSymbol(item) ?: return
        val input = if (write) Messages.showInputDialog(project, "输入新值（十进制、0x 十六进制或 true/false）",
            "调参 · ${item.expression}", null) ?: return else null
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
