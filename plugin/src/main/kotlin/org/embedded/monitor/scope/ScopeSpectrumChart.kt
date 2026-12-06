package org.embedded.monitor.scope

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import org.embedded.monitor.ui.MonitorUiTokens
import java.awt.BasicStroke
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.util.Locale
import javax.swing.AbstractAction
import javax.swing.JPanel
import javax.swing.KeyStroke
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal class ScopeSpectrumChart : JPanel() {
    private var spectrum: ScopeSpectrum? = null
    private var start = 0
    private var end = 0
    private var selectedBin: Int? = null
    private var hoverBin: Int? = null
    var onSelectBin: ((Int?) -> Unit)? = null

    init {
        preferredSize = Dimension(JBUI.scale(700), JBUI.scale(285))
        background = JBColor.PanelBackground
        isFocusable = true
        getAccessibleContext().accessibleName = "FFT 幅度频谱"
        toolTipText = "悬停查看频率/幅值，滚轮缩放，单击选中频点，Esc 清除选中"
        addMouseWheelListener { event ->
            binAt(event)?.let { zoom(event.wheelRotation < 0, it) }
        }
        val mouse = object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val next = binAt(e)
                if (next != hoverBin) {
                    hoverBin = next
                    repaint()
                }
            }

            override fun mouseExited(e: MouseEvent) {
                if (hoverBin != null) {
                    hoverBin = null
                    repaint()
                }
            }

            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1) return
                requestFocusInWindow()
                val bin = binAt(e) ?: return
                selectedBin = bin
                onSelectBin?.invoke(bin)
                repaint()
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)

        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "spectrum.clear")
        actionMap.put("spectrum.clear", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                if (selectedBin != null) {
                    selectedBin = null
                    onSelectBin?.invoke(null)
                    repaint()
                }
            }
        })
    }

    fun setSpectrum(value: ScopeSpectrum?) {
        spectrum = value
        selectedBin = null
        hoverBin = null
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
        if (spectrum == null || !plot.contains(event.point) || end <= start) return null
        return (start + ((event.x - plot.x).toDouble() / plot.width * (end - start)).roundToInt()).coerceIn(start, end)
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
        if (plot.width <= 0 || plot.height <= 0 || end <= start) return
        val bottom = plot.y + plot.height
        val right = plot.x + plot.width
        val maximum = (start..end).maxOf { result.amplitudes[it] }.takeIf { it > 0 } ?: 1.0
        val dark = MonitorUiTokens.isDarkTheme()
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.font = MonitorUiTokens.monoFont(Font.PLAIN, 10f)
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
            g.font = MonitorUiTokens.labelFont(Font.PLAIN, 10.5f)
            val labelMetrics = g.fontMetrics
            g.drawString("幅值", plot.x, JBUI.scale(18))
            val axis = "频率 (Hz)"
            g.drawString(axis, plot.x + (plot.width - labelMetrics.stringWidth(axis)) / 2, bottom + JBUI.scale(39))
            fun x(bin: Int) = plot.x + (bin - start).toDouble() / (end - start) * plot.width
            fun y(bin: Int) = bottom - result.amplitudes[bin] / maximum * plot.height
            g.color = MonitorUiTokens.infoForeground
            g.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1.4f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            val line = Path2D.Double()
            line.moveTo(x(start), y(start))
            for (bin in start + 1..end) line.lineTo(x(bin), y(bin))
            g.draw(line)

            // 悬停十字线与读数浮标
            hoverBin?.takeIf { it in start..end }?.let { bin ->
                val hx = x(bin).roundToInt()
                val hy = y(bin).roundToInt()
                val dash = MonitorUiTokens.scaleFloat(4f)
                g.color = MonitorUiTokens.crosshairColor(dark)
                g.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0f, floatArrayOf(dash, dash), 0f)
                g.drawLine(hx, plot.y, hx, bottom)
                val r = JBUI.scale(3)
                g.color = MonitorUiTokens.infoForeground
                g.fillOval(hx - r, hy - r, r * 2, r * 2)
                g.color = MonitorUiTokens.cursorDotHalo(dark)
                g.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1f))
                g.drawOval(hx - r, hy - r, r * 2, r * 2)

                val tip = "${spectrumNumber(bin * result.binWidthHz, "%.5g")} Hz  |  ${spectrumNumber(result.amplitudes[bin], "%.4g")}"
                g.font = MonitorUiTokens.monoFont(Font.PLAIN, 10.5f)
                val tfm = g.fontMetrics
                val padX = JBUI.scale(8)
                val boxW = tfm.stringWidth(tip) + padX * 2
                val boxH = tfm.height + JBUI.scale(8)
                val minX = plot.x + JBUI.scale(4)
                val maxX = max(minX, right - boxW - JBUI.scale(4))
                val tx = (hx + JBUI.scale(10)).let { if (it + boxW > right) hx - boxW - JBUI.scale(10) else it }.coerceIn(minX, maxX)
                val ty = plot.y + JBUI.scale(4)
                g.color = MonitorUiTokens.hudBackground(dark)
                g.fillRoundRect(tx, ty, boxW, boxH, JBUI.scale(6), JBUI.scale(6))
                g.color = MonitorUiTokens.hudBorder(dark)
                g.drawRoundRect(tx, ty, boxW, boxH, JBUI.scale(6), JBUI.scale(6))
                g.color = MonitorUiTokens.hudPrimaryText(dark)
                g.drawString(tip, tx + padX, ty + (boxH - tfm.height) / 2 + tfm.ascent)
            }

            selectedBin?.takeIf { it in start..end }?.let { bin ->
                val sx = x(bin).roundToInt()
                val sy = y(bin).roundToInt()
                val radius = JBUI.scale(4)
                g.color = MonitorUiTokens.warningForeground
                g.fillOval(sx - radius, sy - radius, 2 * radius, 2 * radius)
                g.color = MonitorUiTokens.cursorDotHalo(dark)
                g.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1.2f))
                g.drawOval(sx - radius, sy - radius, 2 * radius, 2 * radius)
            }
        } finally {
            g.dispose()
        }
    }
}

internal fun spectrumNumber(value: Double, pattern: String = "%.7g"): String = String.format(Locale.ROOT, pattern, value)
