package org.embedded.monitor.scope

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.util.Locale
import javax.swing.JPanel
import kotlin.math.roundToInt

internal class ScopeSpectrumChart : JPanel() {
    private var spectrum: ScopeSpectrum? = null
    private var start = 0
    private var end = 0
    private var selectedBin: Int? = null

    init {
        preferredSize = Dimension(JBUI.scale(700), JBUI.scale(285))
        background = JBColor.PanelBackground
        getAccessibleContext().accessibleName = "FFT 幅度频谱"
        toolTipText = "频率和幅值"
        addMouseWheelListener { event ->
            binAt(event)?.let { zoom(event.wheelRotation < 0, it) }
        }
    }

    fun setSpectrum(value: ScopeSpectrum?) {
        spectrum = value
        selectedBin = null
        resetView()
    }

    fun resetView() {
        start = 0
        end = spectrum?.amplitudes?.lastIndex ?: 0
        repaint()
    }

    fun highlight(bin: Int?) {
        selectedBin = bin
        if (bin != null && bin !in start..end) setRange(bin, end - start, 0.5)
        repaint()
    }

    fun zoom(inward: Boolean, anchor: Int = selectedBin?.takeIf { it in start..end } ?: (start + end) / 2) {
        val span = end - start
        if (span <= 0) return
        setRange(anchor, if (inward) span / 2 else span * 2, (anchor - start).toDouble() / span)
        repaint()
    }

    private fun setRange(anchor: Int, span: Int, anchorFraction: Double) {
        val limit = spectrum?.amplitudes?.lastIndex ?: return
        val width = span.coerceIn(minOf(8, limit), limit)
        start = (anchor - (width * anchorFraction).roundToInt()).coerceIn(0, limit - width)
        end = start + width
    }

    private fun plot() = Rectangle(JBUI.scale(82), JBUI.scale(26),
        width - JBUI.scale(106), height - JBUI.scale(74))

    private fun binAt(event: MouseEvent): Int? {
        val plot = plot()
        if (spectrum == null || !plot.contains(event.point)) return null
        return start + ((event.x - plot.x).toDouble() / plot.width * (end - start)).roundToInt()
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val bin = binAt(event) ?: return null
        val result = spectrum ?: return null
        return "${spectrumNumber(bin * result.binWidthHz)} Hz · 幅值 ${spectrumNumber(result.amplitudes[bin])}"
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val result = spectrum ?: return
        val plot = plot()
        if (plot.width <= 0 || plot.height <= 0) return
        val bottom = plot.y + plot.height
        val right = plot.x + plot.width
        val maximum = (start..end).maxOf { result.amplitudes[it] }.takeIf { it > 0 } ?: 1.0
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val metrics = g.fontMetrics
            val foreground = JBColor.foreground()
            val grid = JBColor.border()
            for (tick in 0..4) {
                val fraction = tick / 4.0
                val x = plot.x + (plot.width * fraction).roundToInt()
                val y = bottom - (plot.height * fraction).roundToInt()
                g.color = grid
                g.drawLine(x, plot.y, x, bottom)
                g.drawLine(plot.x, y, right, y)
                g.color = foreground
                val frequency = spectrumNumber((start + fraction * (end - start)) * result.binWidthHz, "%.5g")
                val amplitude = spectrumNumber(fraction * maximum, "%.4g")
                g.drawString(frequency, (x - metrics.stringWidth(frequency) / 2).coerceIn(0, maxOf(0, width - metrics.stringWidth(frequency))),
                    bottom + JBUI.scale(17))
                g.drawString(amplitude, maxOf(0, plot.x - JBUI.scale(7) - metrics.stringWidth(amplitude)), y + metrics.ascent / 2)
            }
            g.drawString("幅值", plot.x, JBUI.scale(18))
            val axis = "频率 (Hz)"
            g.drawString(axis, plot.x + (plot.width - metrics.stringWidth(axis)) / 2, bottom + JBUI.scale(39))
            fun x(bin: Int) = plot.x + (bin - start).toDouble() / (end - start) * plot.width
            fun y(bin: Int) = bottom - result.amplitudes[bin] / maximum * plot.height
            g.color = JBColor(0x0068B5, 0x64B6F6)
            val line = Path2D.Double()
            line.moveTo(x(start), y(start))
            for (bin in start + 1..end) line.lineTo(x(bin), y(bin))
            g.draw(line)
            selectedBin?.takeIf { it in start..end }?.let { bin ->
                val radius = JBUI.scale(4)
                g.fillOval(x(bin).roundToInt() - radius, y(bin).roundToInt() - radius, 2 * radius, 2 * radius)
            }
        } finally {
            g.dispose()
        }
    }
}

internal fun spectrumNumber(value: Double, pattern: String = "%.7g"): String = String.format(Locale.ROOT, pattern, value)
