package org.embedded.monitor.scope

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ScopeTimelineEvent
import org.embedded.monitor.core.ScopeWaveformPanel
import org.embedded.monitor.mcp.ScopeMcpAnalysis
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.mcp.ScopeMcpChannel
import org.embedded.monitor.mcp.ScopeMcpReadChannel
import org.embedded.monitor.mcp.ScopeMcpIncident
import org.embedded.monitor.ui.MonitorUiTokens
import java.awt.BorderLayout
import java.awt.Dimension
import java.util.Locale
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.JTabbedPane
import javax.swing.table.DefaultTableModel

internal class ScopeReplayDialog(
    private val project: Project,
    private val rows: List<ScopeMcpReadChannel>,
    private val variables: Map<String, ScopeVariable>,
    private val sampleBounds: ScopeMcpBounds,
    private val channels: Map<String, ScopeMcpChannel>,
    private val replayTitle: String,
    private val recordDetails: String,
    private val events: List<ScopeTimelineEvent>,
    private val incident: ScopeMcpIncident?,
) : DialogWrapper(project) {
    private val plot = ScopeWaveformPanel().apply { displayMode = ScopeWaveformPanel.DisplayMode.SCATTER }
    private val model = object : DefaultTableModel(arrayOf("通道", "有效点", "最小", "最大", "均值", "标准差", "漂移 / 秒"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val table = JBTable(model).apply {
        setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        accessibleContext.accessibleName = "示波通道统计"
    }
    private val lagButton = JButton().withScopeIcon(AllIcons.General.History, "估算通道延迟", "选择两个通道后估算相对延迟").apply {
        isEnabled = false
    }
    private val lagLabel = JBLabel("选择两个通道可估算延迟")

    init {
        title = replayTitle
        setOKButtonText("关闭")
        plot.setTimelineEvents(events, sampleBounds.fromNs)
        for (row in rows) {
            val stats = checkNotNull(row.statistics)
            model.addRow(arrayOf<Any>(row.name, stats.finitePoints, display(row.summary.min?.value), display(row.summary.max?.value),
                display(stats.mean), display(stats.populationStdDev), display(stats.driftPerSecond)))
        }
        table.selectionModel.addListSelectionListener { event ->
            if (!event.valueIsAdjusting) {
                val selectedRows = table.selectedRows
                lagButton.isEnabled = selectedRows.size == 2
                lagLabel.text = if (selectedRows.size == 2) "已选 2 通道：可点击左侧按钮估算延迟（画布叠加对比）" else "选择两个通道可叠加对比并估算延迟"
                if (selectedRows.isNotEmpty()) draw(selectedRows.map { rows[it] })
            }
        }
        lagButton.addActionListener { estimateLag() }
        table.setRowSelectionInterval(0, 0)
        init()
    }

    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel(): JComponent = JTabbedPane().apply {
        addTab("波形", waveformPanel())
        addTab("记录与现场", diagnosticText(recordDetails))
    }

    private fun waveformPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        preferredSize = Dimension(JBUI.scale(760), JBUI.scale(520))
        val span = (sampleBounds.toNs - sampleBounds.fromNs) / 1e9
        val tableSection = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(JBLabel(String.format(Locale.ROOT, "录制时长 %.3f 秒 · 选择 1 个或多个通道回看对比（Shift/Ctrl 多选）", span)), BorderLayout.NORTH)
            add(JBScrollPane(table).apply { minimumSize = Dimension(0, JBUI.scale(84)) }, BorderLayout.CENTER)
        }
        val plotOrEvents: JComponent = if (events.isNotEmpty()) {
            JBSplitter(true, 0.72f, 0.35f, 0.88f).apply {
                firstComponent = plot
                secondComponent = ScopeTimelinePanel(
                    project,
                    plot::revealTimelineEvent,
                    evidence = { event -> timelineEvidence(event, incident) },
                ).apply { setEvents(events) }
            }
        } else {
            plot
        }
        val mainSplitter = JBSplitter(true, 0.28f, 0.16f, 0.55f).apply {
            firstComponent = tableSection
            secondComponent = plotOrEvents
        }
        add(mainSplitter, BorderLayout.CENTER)
        val actions = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(lagButton, BorderLayout.WEST)
            add(lagLabel.apply { foreground = MonitorUiTokens.secondaryText }, BorderLayout.CENTER)
            add(JButton().withScopeIcon(ScopeSpectrumIcon, "FFT 频谱分析", "FFT 频谱分析 · 诊断记录").apply {
                val available = rows.map { channels.getValue(it.id) }.filter { !it.xAxis && it.samples.isNotEmpty() }
                isEnabled = available.isNotEmpty()
                addActionListener {
                    val selected = rows.getOrNull(table.selectedRow)?.id
                    ScopeSpectrumDialog(project, available.sortedBy { it.id != selected }, replayTitle).show()
                }
            }, BorderLayout.EAST)
        }
        add(actions, BorderLayout.SOUTH)
    }

    override fun getPreferredFocusedComponent(): JComponent = table

    private fun estimateLag() {
        val selection = table.selectedRows
        if (selection.size != 2) return
        val first = channels.getValue(rows[selection[0]].id)
        val second = channels.getValue(rows[selection[1]].id)
        lagButton.isEnabled = false
        lagLabel.text = "正在估算延迟…"
        val app = ApplicationManager.getApplication()
        val modality = ModalityState.stateForComponent(table)
        app.executeOnPooledThread {
            val result = ScopeMcpAnalysis.lag(first, second, maxLagSamples = 128)
            app.invokeLater({
                if (isDisposed || !selection.contentEquals(table.selectedRows)) return@invokeLater
                lagButton.isEnabled = true
                val lag = result.lagNs
                lagLabel.text = if (lag == null) "无法估算，需要连续同步采样和有变化的信号。"
                else String.format(Locale.ROOT, "%s 相对 %s：%+.3f ms · 相关系数 %.3f",
                    second.name, first.name, lag / 1e6, result.correlation)
            }, modality)
        }
    }

    private fun draw(selectedRows: List<ScopeMcpReadChannel>) {
        val vars = mutableListOf<ScopeVariable>()
        val sampleMap = mutableMapOf<Long, List<org.embedded.monitor.core.ScopeSample>>()
        for (row in selectedRows) {
            val variable = variables.getValue(row.id)
            val points = channels.getValue(row.id).samples.map {
                it.copy(timestampNanos = it.timestampNanos - sampleBounds.fromNs)
            }
            vars.add(variable)
            sampleMap[variable.channelId] = points
        }
        val span = (sampleBounds.toNs - sampleBounds.fromNs) / 1e9
        plot.clear()
        plot.setTimePerDivision((span / plot.V_DIVS).coerceAtLeast(0.001))
        plot.setFrame(sampleMap, vars,
            xAxis = null, sharedTimeBounds = 0L to (sampleBounds.toNs - sampleBounds.fromNs))
        plot.repaint()
    }

    private fun display(value: Any?): String = when (value) {
        null -> "—"
        is Double -> String.format(Locale.ROOT, "%.8g", value)
        else -> value.toString()
    }
}

internal fun diagnosticText(value: String): JComponent = JBScrollPane(JBTextArea(value).apply {
    isEditable = false
    font = MonitorUiTokens.monoFont(java.awt.Font.PLAIN, 11.5f)
    border = JBUI.Borders.empty(6)
    rows = 20
    columns = 72
    caretPosition = 0
})
