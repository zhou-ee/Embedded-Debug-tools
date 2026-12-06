package org.embedded.monitor.scope

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import org.embedded.monitor.mcp.ScopeMcpChannel
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.table.DefaultTableModel

internal class ScopeSpectrumDialog(project: Project, private val channels: List<ScopeMcpChannel>, source: String) : DialogWrapper(project) {
    private val channelSelector = ComboBox(channels.map { "${it.name} · ${it.format.name}" }.toTypedArray()).apply {
        val label = model.getElementAt(0)
        if (label != null) prototypeDisplayValue = label.take(29)
        maximumRowCount = 12
    }
    private val windowSelector = ComboBox(SpectrumWindow.entries.toTypedArray())
    private val sizeSelector = ComboBox((listOf("自动") + ScopeSpectrum.sizes.map(Int::toString)).toTypedArray())
    private val removeDc = JBCheckBox("去直流", true).apply { toolTipText = "隐藏信号均值对应的 0 Hz 分量" }
    private val summary = JBLabel()
    private val segment = JBLabel()
    private val chart = ScopeSpectrumChart()
    private val peakModel = object : DefaultTableModel(arrayOf("峰值频率 (Hz)", "幅值"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val peakTable = JBTable(peakModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        emptyText.text = "尚无可见交流峰值"
        accessibleContext.accessibleName = "FFT 峰值频率和幅值"
    }
    private val zoomIn = JButton().withScopeIcon(AllIcons.Graph.ZoomIn, "放大频谱", "围绕选中的频率放大")
    private val zoomOut = JButton().withScopeIcon(AllIcons.Graph.ZoomOut, "缩小频谱")
    private val reset = JButton().withScopeIcon(AllIcons.General.FitContent, "恢复全频段")
    private var peaks = emptyList<Int>()
    private var revision = 0

    init {
        title = "频谱分析 · $source"
        setOKButtonText("关闭")
        init()
        channelSelector.addActionListener { update() }
        sizeSelector.addActionListener { update() }
        windowSelector.addActionListener { update() }
        removeDc.addActionListener { update() }
        peakTable.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) chart.highlight(peaks.getOrNull(peakTable.selectedRow)) }
        chart.onSelectBin = { bin ->
            if (bin == null) {
                peakTable.clearSelection()
            } else {
                val nearestIdx = peaks.withIndex().minByOrNull { (_, p) -> kotlin.math.abs(p - bin) }
                    ?.takeIf { (_, p) -> kotlin.math.abs(p - bin) <= 2 }?.index
                if (nearestIdx != null && peakTable.selectedRow != nearestIdx) {
                    peakTable.setRowSelectionInterval(nearestIdx, nearestIdx)
                    peakTable.scrollRectToVisible(peakTable.getCellRect(nearestIdx, 0, true))
                }
            }
        }
        zoomIn.addActionListener { chart.zoom(true) }
        zoomOut.addActionListener { chart.zoom(false) }
        reset.addActionListener { chart.resetView() }
        update()
    }

    override fun createActions() = arrayOf(okAction)
    override fun getPreferredFocusedComponent(): JComponent = channelSelector

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        add(JPanel(BorderLayout(0, JBUI.scale(3))).apply {
            add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                add(JBLabel("通道").apply { labelFor = channelSelector })
                add(channelSelector)
                add(windowSelector.apply { accessibleContext.accessibleName = "窗函数" })
                add(JBLabel("FFT 点数").apply { labelFor = sizeSelector })
                add(sizeSelector)
                add(removeDc)
            }, BorderLayout.NORTH)
            add(JPanel(BorderLayout(0, JBUI.scale(3))).apply {
                add(summary, BorderLayout.NORTH)
                add(segment, BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(chart, BorderLayout.CENTER)
        add(JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
            add(JBScrollPane(peakTable).apply { preferredSize = Dimension(0, JBUI.scale(112)) }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(5), 0)).apply {
                add(zoomIn)
                add(zoomOut)
                add(reset)
            }, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
    }

    private fun update() {
        val channel = channels.getOrNull(channelSelector.selectedIndex) ?: return
        val size = (sizeSelector.selectedItem as? String)?.toIntOrNull()
        val window = windowSelector.selectedItem as SpectrumWindow
        val removeMean = removeDc.isSelected
        val request = ++revision
        setResult(null)
        summary.text = "正在计算频谱…"
        segment.text = " "
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching { ScopeSpectrum.analyze(channel, size, window, removeMean) }
            SwingUtilities.invokeLater {
                if (isDisposed || revision != request) return@invokeLater
                val spectrum = result.getOrNull()
                setResult(spectrum)
                if (spectrum == null) {
                    summary.text = result.exceptionOrNull()?.message ?: "需要至少 ${size ?: ScopeSpectrum.sizes.first()} 个连续且近似等间隔的样本。"
                    segment.text = " "
                } else {
                    summary.text = "${spectrum.sampleCount} 点 · 采样率 ${spectrumNumber(spectrum.sampleRateHz)} Hz · 频率分辨率 ${spectrumNumber(spectrum.binWidthHz)} Hz"
                    val timing = if (spectrum.resampled) " · 已按实际时间重采样" else ""
                    val noPeaks = if (peaks.isEmpty()) " · 无可见交流峰值" else ""
                    segment.text = "分析区间 ${spectrumNumber(spectrum.fromNs / 1e9)}–${spectrumNumber(spectrum.toNs / 1e9)} s$timing$noPeaks"
                }
            }
        }
    }

    private fun setResult(spectrum: ScopeSpectrum?) {
        chart.setSpectrum(spectrum)
        val available = spectrum != null
        zoomIn.isEnabled = available
        zoomOut.isEnabled = available
        reset.isEnabled = available
        peaks = spectrum?.peaks().orEmpty()
        peakModel.rowCount = 0
        if (spectrum != null) for (bin in peaks) peakModel.addRow(arrayOf(
            spectrumNumber(bin * spectrum.binWidthHz), spectrumNumber(spectrum.amplitudes[bin]),
        ))
    }
}
