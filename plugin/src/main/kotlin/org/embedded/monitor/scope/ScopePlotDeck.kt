package org.embedded.monitor.scope

import com.intellij.icons.AllIcons
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import org.embedded.monitor.core.HoverState
import org.embedded.monitor.core.SampleSeries
import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ScopeTimelineEvent
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ScopeWaveformPanel
import org.embedded.monitor.core.ScopeXAxis
import org.embedded.monitor.mcp.ScopeMcpChannel
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.mcp.ScopeMcpRange
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridLayout
import java.awt.Rectangle
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.JViewport
import javax.swing.Scrollable
import kotlin.math.ceil

/** A single overlaid chart or stacked charts with one horizontal viewport and separate Y axes. */
internal class ScopePlotDeck : JPanel(BorderLayout()) {
    private data class Pane(val plot: ScopeWaveformPanel, val row: JPanel, val header: JPanel?)
    data class SpectrumSnapshot(val channels: List<ScopeMcpChannel>, val withinTimeWindow: Boolean)

    private val panes = mutableMapOf<Int, Pane>()
    private val rows = StackedPlots()
    private val scroll = JBScrollPane(rows, JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply {
        border = JBUI.Borders.empty()
    }
    private var visible = listOf(0)
    private var active = 0
    private var hovered: Int? = null
    private var installing = false
    private var split = false
    private var data: Map<Long, List<ScopeSample>> = emptyMap()
    private var channels: List<ScopeVariable> = emptyList()
    private var axis: ScopeXAxis? = null
    private var paused = false
    private var rate = 0.0
    private var grid = true
    private var mode = ScopeWaveformPanel.DisplayMode.LINE
    private var timelineEvents: List<ScopeTimelineEvent> = emptyList()
    private var timeSelection: ScopeMcpBounds? = null

    var onFollowChange: ((Boolean) -> Unit)? = null
    var onAutoRangeChange: ((Boolean) -> Unit)? = null
    var onCursorChange: ((HoverState?) -> Unit)? = null
    var onRequestSetTimePerDiv: (() -> Unit)? = null
    var onRequestSetValuePerDiv: (() -> Unit)? = null
    var onRequestClearData: (() -> Unit)? = null
    var onRequestExportCsv: (() -> Unit)? = null
    var onTimeSelection: ((ScopeMcpBounds) -> Unit)? = null
    var onTogglePauseRequest: (() -> Unit)? = null
    var onGridChange: ((Boolean) -> Unit)? = null
    var onClearTimeSelectionRequest: (() -> Unit)? = null

    init {
        add(pane(0).plot, BorderLayout.CENTER)
    }

    private fun pane(lane: Int): Pane = panes.getOrPut(lane) {
        val plot = ScopeWaveformPanel()
        val auto = JToggleButton("", true).withScopeIcon(AllIcons.General.FitContent, "分区 $lane 的 Y 轴自动量程").apply {
            addActionListener {
                activate(lane)
                plot.setAutoRange(isSelected)
            }
        }
        val header = if (lane > 0) {
            JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(1, 6, 1, 4)
                add(JBLabel("分区 $lane").apply { font = com.intellij.util.ui.JBFont.small().asBold() }, BorderLayout.WEST)
                add(auto, BorderLayout.EAST)
            }
        } else null
        val row = JPanel(BorderLayout()).apply {
            if (lane > 0) {
                plot.border = JBUI.Borders.customLine(com.intellij.ui.JBColor.border(), 1, 0, 1, 0)
                add(header!!, BorderLayout.NORTH)
                add(plot, BorderLayout.CENTER)
            }
        }
        plot.setPaused(paused)
        plot.setSampleRate(rate)
        plot.showGrid = grid
        plot.displayMode = mode
        plot.setTimelineEvents(timelineEvents)
        plot.setTimeSelection(timeSelection)
        plot.onTimeSelection = { onTimeSelection?.invoke(it) }
        plot.onPlotActivated = { activate(lane) }
        plot.onAutoRangeChange = {
            auto.isSelected = it
            if (!installing && active == lane) onAutoRangeChange?.invoke(it)
        }
        plot.onHorizontalChange = {
            if (!installing && lane in visible) {
                syncHorizontal(plot)
                updateHover()
            }
        }
        plot.onCursorChange = { if (!installing && lane in visible) onCursorChange?.invoke(it) }
        plot.onHoverPositionChange = {
            if (!installing && lane in visible) {
                hovered = lane.takeIf { plot.hoverPosition() != null }
                updateHover()
            }
        }
        plot.onRequestSetTimePerDiv = { activate(lane); onRequestSetTimePerDiv?.invoke() }
        plot.onRequestSetValuePerDiv = { activate(lane); onRequestSetValuePerDiv?.invoke() }
        plot.onRequestClearData = { onRequestClearData?.invoke() }
        plot.onRequestExportCsv = { onRequestExportCsv?.invoke() }
        plot.onTogglePauseRequest = { onTogglePauseRequest?.invoke() }
        plot.onGridChange = { visibleGrid ->
            setGrid(visibleGrid)
            onGridChange?.invoke(visibleGrid)
        }
        plot.onClearTimeSelectionRequest = { onClearTimeSelectionRequest?.invoke() }
        Pane(plot, row, header)
    }

    private fun updateActiveLaneVisuals() {
        val multi = visible.size > 1
        val focusColor = JBUI.CurrentTheme.Focus.focusColor()
        for (lane in visible) {
            if (lane <= 0) continue
            val row = panes[lane]?.row ?: continue
            row.border = if (multi && lane == active) {
                JBUI.Borders.customLine(focusColor, 0, JBUI.scale(2), 0, 0)
            } else {
                JBUI.Borders.emptyLeft(if (multi) JBUI.scale(2) else 0)
            }
        }
    }

    private fun activate(lane: Int) {
        if (lane !in visible || active == lane) return
        active = lane
        updateActiveLaneVisuals()
        onAutoRangeChange?.invoke(pane(lane).plot.isAutoRange())
    }

    private fun syncHorizontal(source: ScopeWaveformPanel) {
        val state = source.horizontalView()
        for (lane in visible) {
            val other = pane(lane).plot
            if (other !== source) other.applyHorizontalView(state)
        }
        onFollowChange?.invoke(state.follow)
    }

    private fun updateHover() {
        val position = hovered?.let { panes[it]?.plot?.hoverPosition() }
        for (lane in visible) pane(lane).plot.setLinkedCursor(position.takeUnless { lane == hovered })
    }

    fun setSplitDisplay(enabled: Boolean) {
        if (split == enabled) return
        split = enabled
        setFrame(data, channels, axis)
    }

    fun setFrame(data: Map<Long, List<ScopeSample>>, channels: List<ScopeVariable>, axis: ScopeXAxis?) {
        this.data = data
        this.channels = channels
        this.axis = axis
        val byLane = if (split) channels.groupBy { it.displayLane } else mapOf(0 to channels)
        val layout = byLane.keys.sorted().ifEmpty { listOf(1) }
        val anchorLane = active
        val anchor = pane(anchorLane).plot
        val bounds = if (split || anchorLane != 0) commonTimeBounds(data, axis) else null
        fun install(lane: Int) {
            val variables = byLane[lane].orEmpty()
            val samples = if (lane == 0) data else variables.mapNotNull { channel ->
                data[channel.channelId]?.let { channel.channelId to it }
            }.toMap()
            pane(lane).plot.setFrame(samples, variables, axis, bounds)
        }

        installing = true
        try {
            // The current pane owns the viewport, including any offset from rebasing variable X.
            install(anchorLane)
            val horizontal = anchor.horizontalView()
            if (visible != layout) rebuild(layout)
            for (lane in visible) {
                val p = pane(lane)
                val plot = p.plot
                if (lane != anchorLane) {
                    install(lane)
                    plot.applyHorizontalView(horizontal)
                }
                p.header?.isVisible = channels.isNotEmpty()
                plot.showPlotStatus = lane == visible.first()
            }
            updateActiveLaneVisuals()
        } finally {
            installing = false
        }
        onFollowChange?.invoke(anchor.isFollowLatest())
        onAutoRangeChange?.invoke(pane(active).plot.isAutoRange())
        updateHover()
    }

    private fun commonTimeBounds(data: Map<Long, List<ScopeSample>>, axis: ScopeXAxis?): Pair<Long, Long>? {
        if (axis != null) return null
        var first = Long.MAX_VALUE
        var last = Long.MIN_VALUE
        for (series in data.values) {
            val bounds = (series as? SampleSeries.FrozenSamples)?.nanosRange
            if (bounds != null) {
                first = minOf(first, bounds.first)
                last = maxOf(last, bounds.second)
            } else {
                for (sample in series) {
                    first = minOf(first, sample.timestampNanos)
                    last = maxOf(last, sample.timestampNanos)
                }
            }
        }
        return first to last
    }

    private fun rebuild(layout: List<Int>) {
        removeAll()
        rows.removeAll()
        visible = layout
        active = active.takeIf { it in layout } ?: layout.first()
        hovered = null
        panes.values.forEach { it.plot.clearHover() }
        if (layout == listOf(0)) {
            add(pane(0).plot, BorderLayout.CENTER)
        } else {
            rows.layout = GridLayout(layout.size, 1, 0, JBUI.scale(2))
            rows.preferredSize = Dimension(JBUI.scale(320), JBUI.scale(156) * layout.size)
            for (lane in layout) rows.add(pane(lane).row)
            updateActiveLaneVisuals()
            add(scroll, BorderLayout.CENTER)
        }
        onCursorChange?.invoke(null)
        revalidate()
        repaint()
    }

    fun clear() {
        data = emptyMap()
        axis = null
        installing = true
        try {
            panes.values.forEach { it.plot.clear() }
            hovered = null
        } finally {
            installing = false
        }
        onFollowChange?.invoke(true)
        onAutoRangeChange?.invoke(true)
        onCursorChange?.invoke(null)
    }

    private fun target(lane: Int? = null): ScopeWaveformPanel =
        pane(if (split) lane ?: active else 0).plot

    fun spectrumSnapshot(): SpectrumSnapshot {
        val bounds = currentTimeBounds()
        val snapshot = channels.filter { it.visible && it.resolved && it.channelId != axis?.channel?.channelId }.mapNotNull { channel ->
            val samples = data[channel.channelId] ?: return@mapNotNull null
            val points = if (bounds == null) samples else ScopeMcpRange(bounds.fromNs, bounds.toNs)
                .select(samples, bounds.fromNs, bounds.toNs)
            if (points.isEmpty()) return@mapNotNull null
            ScopeMcpChannel(channel.channelId.toString(), channel.name, channel.format, false, true,
                points.first().timestampNanos, points.last().timestampNanos, points)
        }
        return SpectrumSnapshot(snapshot, bounds != null)
    }

    fun setFollowLatest(follow: Boolean) = target().setFollowLatest(follow)
    fun currentTimeBounds(): ScopeMcpBounds? = if (axis != null) null else target().timeRange().let { (from, to) ->
        ScopeMcpBounds((from * 1e9).toLong().coerceAtLeast(0L), ceil(to * 1e9).toLong().coerceAtLeast(0L))
    }
    fun setTimeSelection(bounds: ScopeMcpBounds?) {
        timeSelection = bounds
        panes.values.forEach { it.plot.setTimeSelection(bounds) }
    }
    fun cancelTimeSelectionDrag() = panes.values.forEach { it.plot.cancelTimeSelectionDrag() }
    fun setTimelineEvents(events: List<ScopeTimelineEvent>) {
        timelineEvents = events
        panes.values.forEach { it.plot.setTimelineEvents(events) }
    }
    fun revealTimelineEvent(timestampNs: Long) = target().revealTimelineEvent(timestampNs)
    fun setAutoRange(auto: Boolean, lane: Int? = null) = target(lane).setAutoRange(auto)
    fun setYRange(min: Double, max: Double, lane: Int? = null) = target(lane).setYRange(min, max)
    fun timePerDivision(): Double = target().timePerDivision()
    fun setTimePerDivision(value: Double) = target().setTimePerDivision(value)
    fun valuePerDivision(lane: Int? = null): Double = target(lane).valuePerDivision()
    fun setValuePerDivision(value: Double, lane: Int? = null) = target(lane).setValuePerDivision(value)

    fun setPaused(value: Boolean) {
        paused = value
        panes.values.forEach { it.plot.setPaused(value) }
    }

    fun setSampleRate(value: Double) {
        rate = value
        panes.values.forEach { it.plot.setSampleRate(value) }
    }

    fun setGrid(value: Boolean) {
        grid = value
        panes.values.forEach { it.plot.showGrid = value }
    }

    fun setDisplayMode(value: ScopeWaveformPanel.DisplayMode) {
        mode = value
        panes.values.forEach { it.plot.displayMode = value }
    }

    fun stopRepaintTimer() = panes.values.forEach { it.plot.stopRepaintTimer() }

    private class StackedPlots : JPanel(), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(rect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(24)
        override fun getScrollableBlockIncrement(rect: Rectangle, orientation: Int, direction: Int): Int = rect.height
        override fun getScrollableTracksViewportWidth(): Boolean = true
        override fun getScrollableTracksViewportHeight(): Boolean = (parent as? JViewport)?.let {
            it.height >= preferredSize.height
        } ?: false
    }
}
