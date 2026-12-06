package org.embedded.monitor.cmake

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.ui.MonitorUiTokens
import org.embedded.monitor.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Font
import java.io.File
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

@Service(Service.Level.PROJECT)
internal class ElfMemoryBaseline {
    var usage: ElfMemoryUsage? = null
}

internal class ElfMemoryDialog(private val project: Project) : DialogWrapper(project) {
    private val baseline = project.service<ElfMemoryBaseline>()
    private var current: ElfMemoryUsage? = null
    private var currentFile: File? = AgentService.getInstance(project).elfPath?.let(::File)
    private val baseLabel = JBLabel().apply { font = JBFont.small() }
    private val currentLabel = JBLabel().apply { font = JBFont.small() }
    private val totals = JBLabel("请选择构建产物。").apply { font = JBFont.small().asBold() }
    private val status = JBLabel("按 ELF 装载地址和节属性估算静态占用，单位为字节。").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private val freeze = JButton("冻结当前为基线", AllIcons.Actions.PinTab).apply {
        addActionListener { baseline.usage = current; updateSummary() }
    }
    private val loadBaseline = JButton("选择基线 ELF…", AllIcons.Actions.MenuOpen).apply { addActionListener { choose(true) } }
    private val loadCurrent = JButton("选择当前 ELF…", AllIcons.Actions.MenuOpen).apply { addActionListener { choose(false) } }
    private val reload = JButton("重读当前 ELF", AllIcons.Actions.Refresh).apply { addActionListener { currentFile?.let { load(it, false) } } }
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
        emptyText.text = "请选择构建产物 ELF 文件以对比 Flash / RAM 静态占用"
        columnModel.getColumn(0).preferredWidth = JBUI.scale(150)
        val mono = MonitorUiTokens.monoFont(Font.PLAIN, 11f)
        val byteRenderer = object : DefaultTableCellRenderer() {
            init { horizontalAlignment = SwingConstants.RIGHT }
            override fun getTableCellRendererComponent(
                table: JTable?, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
            ): Component {
                val v = value as? Long
                val text = v?.let { MonitorUiTokens.formatByteSize(it) } ?: "—"
                val c = super.getTableCellRendererComponent(table, text, isSelected, hasFocus, row, column)
                font = mono
                if (!isSelected) foreground = table?.foreground
                return c
            }
        }
        val deltaRenderer = object : DefaultTableCellRenderer() {
            init { horizontalAlignment = SwingConstants.RIGHT }
            override fun getTableCellRendererComponent(
                table: JTable?, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
            ): Component {
                val v = value as? Long
                val text = v?.let { MonitorUiTokens.formatSignedDeltaBytes(it) } ?: "—"
                val c = super.getTableCellRendererComponent(table, text, isSelected, hasFocus, row, column)
                font = mono
                if (!isSelected) {
                    foreground = when {
                        v == null || v == 0L -> MonitorUiTokens.secondaryText
                        v > 0L -> MonitorUiTokens.deltaIncreaseForeground
                        else -> MonitorUiTokens.deltaDecreaseForeground
                    }
                }
                return c
            }
        }
        columnModel.getColumn(1).cellRenderer = byteRenderer
        columnModel.getColumn(2).cellRenderer = byteRenderer
        columnModel.getColumn(3).cellRenderer = deltaRenderer
        columnModel.getColumn(4).cellRenderer = byteRenderer
        columnModel.getColumn(5).cellRenderer = byteRenderer
        columnModel.getColumn(6).cellRenderer = deltaRenderer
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

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        preferredSize = JBUI.size(860, 460)
        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            val actions = JPanel(WrapLayout(FlowLayout.LEADING, JBUI.scale(6), JBUI.scale(2))).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                add(loadBaseline); add(loadCurrent); add(reload); add(freeze)
            }
            val meta = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = JBUI.Borders.empty(2, 6, 4, 6)
                alignmentX = Component.LEFT_ALIGNMENT
                baseLabel.alignmentX = Component.LEFT_ALIGNMENT
                currentLabel.alignmentX = Component.LEFT_ALIGNMENT
                totals.alignmentX = Component.LEFT_ALIGNMENT
                add(baseLabel)
                add(Box.createVerticalStrut(JBUI.scale(2)))
                add(currentLabel)
                add(Box.createVerticalStrut(JBUI.scale(2)))
                add(totals)
            }
            add(actions)
            add(meta)
        }
        add(header, BorderLayout.NORTH)
        add(JBScrollPane(table), BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
    }

    private fun choose(isBaseline: Boolean) {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
            .withFileFilter { f ->
                val ext = f.extension?.lowercase()
                ext == null || ext == "elf" || ext == "axf" || ext == "out"
            }.apply {
                title = if (isBaseline) "选择基线固件" else "选择当前固件"
                description = "选择目标构建产物 ELF 文件（.elf / .axf / .out）"
            }
        val initialDir = (currentFile?.parentFile ?: project.basePath?.let(::File))
            ?.let { LocalFileSystem.getInstance().findFileByIoFile(it) }
        val chosen = FileChooser.chooseFile(descriptor, project, initialDir) ?: return
        load(File(chosen.path), isBaseline)
    }

    private fun load(file: File, isBaseline: Boolean) {
        setBusy(true)
        status.foreground = MonitorUiTokens.secondaryText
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
                val err = result.exceptionOrNull()
                if (err != null) {
                    status.foreground = MonitorUiTokens.errorForeground
                    status.text = "读取失败 · ${err.message ?: file.name}"
                } else {
                    status.foreground = MonitorUiTokens.secondaryText
                    status.text = "仅统计可装载节与静态 RAM，区域填充及动态栈和堆按链接脚本与运行时另计。"
                }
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
        baseLabel.text = before?.let {
            "基线 · ${File(it.path).name} · Flash ${MonitorUiTokens.formatByteSize(it.flashBytes)} · RAM ${MonitorUiTokens.formatByteSize(it.ramBytes)}"
        } ?: "基线 · 未选择"
        baseLabel.toolTipText = before?.path
        currentLabel.text = after?.let {
            "当前 · ${File(it.path).name} · Flash ${MonitorUiTokens.formatByteSize(it.flashBytes)} · RAM ${MonitorUiTokens.formatByteSize(it.ramBytes)}"
        } ?: "当前 · 未选择"
        currentLabel.toolTipText = after?.path
        if (before != null && after != null) {
            val dFlash = after.flashBytes - before.flashBytes
            val dRam = after.ramBytes - before.ramBytes
            totals.text = "差值 · Flash ${MonitorUiTokens.formatSignedDeltaBytes(dFlash)} · RAM ${MonitorUiTokens.formatSignedDeltaBytes(dRam)}"
            totals.foreground = when {
                dFlash > 0 || dRam > 0 -> MonitorUiTokens.deltaIncreaseForeground
                dFlash < 0 || dRam < 0 -> MonitorUiTokens.deltaDecreaseForeground
                else -> MonitorUiTokens.secondaryText
            }
            totals.isVisible = true
        } else {
            totals.text = ""
            totals.isVisible = false
        }
        setBusy(false)
        model.update(before, after)
    }

    override fun dispose() {
        closed = true
        super.dispose()
    }
}
