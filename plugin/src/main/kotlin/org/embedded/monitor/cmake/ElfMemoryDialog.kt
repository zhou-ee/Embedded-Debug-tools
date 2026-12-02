package org.embedded.monitor.cmake

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import org.embedded.monitor.agent.AgentService
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.io.File
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JPanel
import javax.swing.table.AbstractTableModel

@Service(Service.Level.PROJECT)
internal class ElfMemoryBaseline {
    var usage: ElfMemoryUsage? = null
}

internal class ElfMemoryDialog(private val project: Project) : DialogWrapper(project) {
    private val baseline = project.service<ElfMemoryBaseline>()
    private var current: ElfMemoryUsage? = null
    private var currentFile: File? = AgentService.getInstance(project).elfPath?.let(::File)
    private val baseLabel = JBLabel()
    private val currentLabel = JBLabel()
    private val totals = JBLabel("请选择构建产物。")
    private val status = JBLabel("按 ELF 装载地址和节属性估算静态占用，单位为字节。")
    private val freeze = JButton("冻结当前为基线").apply {
        addActionListener { baseline.usage = current; updateSummary() }
    }
    private val loadBaseline = JButton("选择基线 ELF…").apply { addActionListener { choose(true) } }
    private val loadCurrent = JButton("选择当前 ELF…").apply { addActionListener { choose(false) } }
    private val reload = JButton("重读当前 ELF").apply { addActionListener { currentFile?.let { load(it, false) } } }
    private val model = object : AbstractTableModel() {
        private val names = listOf("节", "基线 Flash", "当前 Flash", "Δ Flash", "基线 RAM", "当前 RAM", "Δ RAM")
        private var rows = emptyList<List<Any>>()

        fun update(before: ElfMemoryUsage?, after: ElfMemoryUsage?) {
            val left = before?.sections.orEmpty().associateBy { it.name }
            val right = after?.sections.orEmpty().associateBy { it.name }
            rows = (left.keys + right.keys).sorted().map { name ->
                val old = left[name]
                val now = right[name]
                val lf = old?.flashBytes ?: 0L
                val rf = now?.flashBytes ?: 0L
                val lr = old?.ramBytes ?: 0L
                val rr = now?.ramBytes ?: 0L
                listOf(name, lf, rf, rf - lf, lr, rr, rr - lr)
            }
            fireTableDataChanged()
        }

        override fun getColumnName(column: Int) = names[column]
        override fun getColumnCount() = names.size
        override fun getRowCount() = rows.size
        override fun getColumnClass(column: Int) = if (column == 0) String::class.java else Long::class.javaObjectType
        override fun getValueAt(row: Int, column: Int): Any? =
            rows[row][column].takeIf { column == 0 || when (column) {
                1, 4 -> baseline.usage != null
                2, 5 -> current != null
                else -> baseline.usage != null && current != null
            } }
    }
    private val table = JBTable(model).apply {
        autoCreateRowSorter = true
        columnModel.getColumn(0).preferredWidth = 150
    }
    private var closed = false

    init {
        title = "构建产物 Flash / RAM 对比"
        setOKButtonText("关闭")
        init()
        updateSummary()
        currentFile?.let { load(it, false) }
    }

    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        preferredSize = JBUI.size(830, 440)
        add(JPanel(java.awt.GridLayout(0, 1)).apply {
            add(JPanel(FlowLayout(FlowLayout.LEADING)).apply {
                add(loadBaseline); add(loadCurrent); add(reload); add(freeze)
            })
            add(baseLabel); add(currentLabel); add(totals)
        }, BorderLayout.NORTH)
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
    }

    private fun choose(isBaseline: Boolean) {
        val chooser = JFileChooser(currentFile?.parentFile ?: project.basePath?.let(::File)).apply {
            dialogTitle = if (isBaseline) "选择基线固件" else "选择当前固件"
        }
        if (chooser.showOpenDialog(table) == JFileChooser.APPROVE_OPTION) load(chooser.selectedFile, isBaseline)
    }

    private fun load(file: File, isBaseline: Boolean) {
        setBusy(true)
        status.text = "正在读取 ${file.name}…"
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val result = runCatching { ElfMemoryUsage.read(file) }
            javax.swing.SwingUtilities.invokeLater {
                if (closed || project.isDisposed) return@invokeLater
                result.onSuccess {
                    if (isBaseline) baseline.usage = it else {
                        currentFile = file
                        current = it
                    }
                }
                status.text = result.exceptionOrNull()?.let { "读取失败 · ${it.message ?: file.name}" }
                    ?: "仅统计可装载节与静态 RAM，区域填充及动态栈和堆按链接脚本与运行时另计。"
                setBusy(false)
                updateSummary()
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        loadBaseline.isEnabled = !busy
        loadCurrent.isEnabled = !busy
        reload.isEnabled = !busy && currentFile != null
        freeze.isEnabled = !busy && current != null
    }

    private fun updateSummary() {
        val before = baseline.usage
        val after = current
        baseLabel.text = before?.let { "基线 · ${File(it.path).name} · Flash ${it.flashBytes} B · RAM ${it.ramBytes} B" } ?: "基线 · 未选择"
        baseLabel.toolTipText = before?.path
        currentLabel.text = after?.let { "当前 · ${File(it.path).name} · Flash ${it.flashBytes} B · RAM ${it.ramBytes} B" } ?: "当前 · 未选择"
        currentLabel.toolTipText = after?.path
        totals.text = if (before != null && after != null)
            "差值 · Flash ${signed(after.flashBytes - before.flashBytes)} B · RAM ${signed(after.ramBytes - before.ramBytes)} B"
        else ""
        setBusy(false)
        model.update(before, after)
    }

    private fun signed(bytes: Long) = if (bytes > 0) "+$bytes" else bytes.toString()

    override fun dispose() {
        closed = true
        super.dispose()
    }
}
