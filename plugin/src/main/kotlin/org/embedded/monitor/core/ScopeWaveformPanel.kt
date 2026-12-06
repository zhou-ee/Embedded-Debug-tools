package org.embedded.monitor.core

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Path2D
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.Timer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.ui.MonitorUiTokens

/** 悬停游标读数：时间戳、相对时间差、各可见变量在光标处的值，以及游标测距信息。 */
data class HoverState(
    val timeText: String,
    val deltaText: String,
    val values: List<Pair<String, Float>>,
    val cursorAMeasuring: Boolean = false,
    val cursorATimeText: String = "",
    val deltaSecText: String = "",
    val freqText: String = "",
    val deltas: List<Pair<String, Float>> = emptyList(),
)

/**
 * 多变量示波器波形画布：
 * - 绝对时间轴驱动（对照 software_ref/src/scope/plot.ts），拖拽历史时锁定绝对时间，停止波形刷新漂移；
 * - 区分实时跟随（Follow Latest）与历史查看（Manual Pan），提供醒目的“返回实时”指示与交互按钮；
 * - 自动/手动 Y 轴量程（Auto Range），支持围绕光标的值缩放；
 * - 悬停游标十字线 + 标记游标 A 测距（dt、频率 1/dt、各通道 dV）；
 * - min/max 包络降采样与暗黑主题霓虹微发光渲染；
 * - 自适应网格刻度与时间小数位数。
 */
class ScopeWaveformPanel : JPanel() {
    private var variables: List<ScopeVariable> = emptyList()
    private var data: Map<Long, List<ScopeSample>> = emptyMap()
    private var xyData: Map<Long, ScopeXYSeries> = emptyMap()
    private var variableXAxis: ScopeXAxis? = null
    private var variableSpan: Double? = null

    /** 曲线显示策略：连线（缺样维持）/ 散点 / 阶梯（step-after）/ 平滑（二次中点）。 */
    enum class DisplayMode(val label: String) {
        LINE("连线"), SCATTER("散点"), STEP("阶梯"), SMOOTH("平滑");
        override fun toString() = label
    }

    var displayMode: DisplayMode = DisplayMode.LINE
        set(value) {
            field = value
            needsRepaint = true
        }

    // 视图状态（绝对时间轴，单位：秒）
    private var timeSpanSec: Double = 5.0
    private var viewEndSec: Double = 0.0
    private var followLatest: Boolean = true
    private var autoRange: Boolean = true
    private var isPaused: Boolean = false
    private var yMin: Double = -1.0
    private var yMax: Double = 1.0

    // 自动量程防抖与滞后控制状态
    private var autoRangeNeedsImmediateFit: Boolean = true
    private var autoRangeShrinkHoldDeadline: Long = 0L

    // 交互拖拽状态
    private var isDragging: Boolean = false
    private var dragStartX: Int = 0
    private var dragStartY: Int = 0
    private var verticalPanUnlocked: Boolean = false
    private var lastMouseX: Int = 0
    private var lastMouseY: Int = 0
    private var hoverX: Int = -1
    private var hoverY: Int = -1
    private var needsRepaint: Boolean = true

    // 游标 A（测距基准）
    private var pinnedCursorTimeSec: Double? = null
    private data class CursorReading(val atHover: Float?, val atPin: Float?)
    private data class CursorReadings(
        val x: Double, val pin: Double?, val tolerance: Double, val readings: Map<Long, CursorReading>,
    )
    private var cursorReadings: CursorReadings? = null

    // “返回实时” 按钮热区
    private var returnToLiveBounds: Rectangle? = null

    /** 跟随状态变化回调（通知外部工具栏同步按钮状态）。 */
    var onFollowChange: ((Boolean) -> Unit)? = null

    /** 自动量程状态变化回调（通知外部工具栏同步按钮状态）。 */
    var onAutoRangeChange: ((Boolean) -> Unit)? = null

    /** 悬停读数回调（供变量表 Cursor 列联动）。 */
    var onCursorChange: ((HoverState?) -> Unit)? = null
    internal var onHorizontalChange: (() -> Unit)? = null
    internal var onHoverPositionChange: (() -> Unit)? = null
    internal var onPlotActivated: (() -> Unit)? = null
    internal var showPlotStatus = true
    private var linkedCursor: Double? = null
    private var timelineEvents: List<ScopeTimelineEvent> = emptyList()
    private var timelineOriginNs = 0L
    private var focusedTimelineNs: Long? = null
    private var timeSelection: ScopeMcpBounds? = null
    private var dragAnchorNs: Long? = null
    private var rangeDraft: ScopeMcpBounds? = null
    internal var onTimeSelection: ((ScopeMcpBounds) -> Unit)? = null

    internal fun setTimeSelection(bounds: ScopeMcpBounds?) {
        if (timeSelection == bounds) return
        timeSelection = bounds
        needsRepaint = true
    }

    internal fun cancelTimeSelectionDrag() {
        dragAnchorNs = null
        rangeDraft = null
        needsRepaint = true
    }

    private fun sampleTimeAt(x: Int): Long {
        val (start, end) = timeRange()
        val ratio = ((x - marginLeft).toDouble() / plotW().coerceAtLeast(1)).coerceIn(0.0, 1.0)
        return ((start + (end - start) * ratio) * 1e9).toLong().coerceAtLeast(0L)
    }

    internal fun setTimelineEvents(events: List<ScopeTimelineEvent>, originNs: Long = 0L) {
        timelineEvents = events
        timelineOriginNs = originNs
        if (events.none { it.anchorNs == focusedTimelineNs }) focusedTimelineNs = null
        needsRepaint = true
    }

    internal fun revealTimelineEvent(timestampNs: Long): Boolean {
        val time = (timestampNs - timelineOriginNs) / 1e9
        if (variableXAxis != null || cachedLatestNanos == Long.MIN_VALUE || time !in earliestTimeSec()..latestTimeSec()) return false
        focusedTimelineNs = timestampNs
        followLatest = false
        viewEndSec = time + horizontalSpan() / 2
        needsRepaint = true
        onHorizontalChange?.invoke()
        return true
    }

    internal data class HorizontalView(
        val timeSpan: Double, val variableSpan: Double?, val end: Double,
        val follow: Boolean, val pinned: Double?,
    )

    internal fun horizontalView() = HorizontalView(timeSpanSec, variableSpan, viewEndSec, followLatest, pinnedCursorTimeSec)

    internal fun applyHorizontalView(view: HorizontalView) {
        if (view == horizontalView()) return
        timeSpanSec = view.timeSpan
        variableSpan = view.variableSpan
        viewEndSec = view.end
        followLatest = view.follow
        pinnedCursorTimeSec = view.pinned
        needsRepaint = true
    }

    internal fun setLinkedCursor(position: Double?) {
        if (linkedCursor == position) return
        linkedCursor = position
        needsRepaint = true
    }

    internal fun clearHover() {
        hoverX = -1
        hoverY = -1
        linkedCursor = null
        needsRepaint = true
    }

    internal fun hoverPosition(): Double? {
        val width = plotW()
        if (width <= 0 || hoverX !in marginLeft..(marginLeft + width) ||
            hoverY !in marginTop..(marginTop + plotH())
        ) return null
        val (left, right) = timeRange()
        return left + ((hoverX - marginLeft).toDouble() / width) * (right - left)
    }

    /** 真实采样率（Hz），由外部更新，用于右上角状态显示。 */
    private var currentRateHz: Double = 0.0

    /** 右键菜单动作回调（由持有方处理弹窗/服务调用）。 */
    var onRequestSetTimePerDiv: (() -> Unit)? = null
    var onRequestSetValuePerDiv: (() -> Unit)? = null
    var onRequestClearData: (() -> Unit)? = null
    var onRequestExportCsv: (() -> Unit)? = null
    var onTogglePauseRequest: (() -> Unit)? = null
    var onGridChange: ((Boolean) -> Unit)? = null
    var onClearTimeSelectionRequest: (() -> Unit)? = null

    /** 是否在画布内部左上角绘制图例（底部已有高交互通道栏时默认关闭以节省空间）。 */
    var showInCanvasLegend: Boolean = false

    /** 是否显示网格线（默认开启，可在顶部工具栏一键切换）。 */
    var showGrid: Boolean = true
        set(value) {
            field = value
            needsRepaint = true
        }

    private val repaintTimer = Timer(33) {
        // 工具窗隐藏时跳过：33ms 空转唤醒 EDT 纯耗电；needsRepaint 保留，显示后照常重绘
        if (!isShowing()) return@Timer
        if (needsRepaint) {
            needsRepaint = false
            repaint()
        }
    }

    /** 由持有方在 dispose 链调用。Timer 不停会经 TimerQueue 钉住整个组件图（含 project）。 */
    fun stopRepaintTimer() {
        repaintTimer.stop()
    }

    override fun addNotify() {
        super.addNotify()
        repaintTimer.start()
    }

    override fun removeNotify() {
        repaintTimer.stop()
        super.removeNotify()
    }

    private val marginLeft get() = JBUI.scale(68)
    private val marginTop get() = JBUI.scale(20)
    private val marginRight get() = JBUI.scale(18)
    private val marginBottom get() = JBUI.scale(30)

    /** 网格分格数（Y 方向标准 8 格，X 方向 10 格，示波器标准分格）。 */
    val H_DIVS = 8
    val V_DIVS = 10

    init {
        background = JBColor.background()
        border = BorderFactory.createLineBorder(JBColor.border())
        preferredSize = Dimension(JBUI.scale(640), JBUI.scale(360))
        isFocusable = true
        installKeyboardShortcuts()
        val mouse = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                onPlotActivated?.invoke()
                if (e.isPopupTrigger) {
                    buildContextMenu(e.x, e.y).show(this@ScopeWaveformPanel, e.x, e.y)
                    return
                }
                if (e.button == MouseEvent.BUTTON1) {
                    requestFocusInWindow()
                    if (e.isShiftDown && variableXAxis == null && onTimeSelection != null && plotW() > 0 &&
                        e.x in marginLeft..(marginLeft + plotW()) && e.y in marginTop..(marginTop + plotH())) {
                        setFollowLatest(false)
                        dragAnchorNs = sampleTimeAt(e.x)
                        return
                    }
                    // 优先检查是否点击了“返回实时”按钮
                    if (!followLatest && returnToLiveBounds?.contains(e.point) == true) {
                        setFollowLatest(true)
                        return
                    }
                    isDragging = true
                    dragStartX = e.x
                    dragStartY = e.y
                    verticalPanUnlocked = !autoRange
                    lastMouseX = e.x
                    lastMouseY = e.y
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                }
            }

            override fun mouseDragged(e: MouseEvent) {
                dragAnchorNs?.let { anchor ->
                    val end = sampleTimeAt(e.x)
                    rangeDraft = ScopeMcpBounds(minOf(anchor, end), maxOf(anchor, end))
                    needsRepaint = true
                    return
                }
                if (!isDragging) return
                val dx = e.x - lastMouseX
                val dy = e.y - lastMouseY
                val plotW = plotW()
                val plotH = plotH()

                // X 轴拖拽：平移绝对时间窗口，并立即退出跟随模式（防止波形随实时数据持续跑动）
                if (abs(dx) > 0 && plotW > 0) {
                    val span = horizontalSpan()
                    val dt = (dx.toDouble() / plotW) * span
                    if (followLatest) {
                        viewEndSec = timeRange().second
                        if (variableXAxis != null) variableSpan = span
                        followLatest = false
                        onFollowChange?.invoke(false)
                    }
                    viewEndSec -= dt
                    val minEnd = earliestTimeSec() + span * 0.05
                    val maxEnd = latestTimeSec()
                    viewEndSec = viewEndSec.coerceIn(minEnd, max(minEnd, maxEnd))
                    onHorizontalChange?.invoke()
                }

                // Y 轴拖拽：在 autoRange 模式下增加垂直死区与主轴角判定，避免横向回看时手抖误关自动量程
                if (abs(dy) > 0 && plotH > 0) {
                    val totalDx = abs(e.x - dragStartX)
                    val totalDy = abs(e.y - dragStartY)
                    if (!verticalPanUnlocked && totalDy >= JBUI.scale(8) && totalDy > totalDx * 0.65) {
                        verticalPanUnlocked = true
                    }
                    if (verticalPanUnlocked) {
                        if (autoRange) {
                            autoRange = false
                            onAutoRangeChange?.invoke(false)
                        }
                        val rangeY = yMax - yMin
                        val dv = (dy.toDouble() / plotH) * rangeY
                        yMin += dv
                        yMax += dv
                    }
                }

                lastMouseX = e.x
                lastMouseY = e.y
                hoverX = e.x
                hoverY = e.y
                onCursorChange?.invoke(buildHoverState(e.x, e.y))
                onHoverPositionChange?.invoke()
                needsRepaint = true
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger) {
                    buildContextMenu(e.x, e.y).show(this@ScopeWaveformPanel, e.x, e.y)
                    return
                }
                if (e.button == MouseEvent.BUTTON1) {
                    val selected = rangeDraft
                    if (dragAnchorNs != null) {
                        cancelTimeSelectionDrag()
                        if (selected != null && selected.fromNs < selected.toNs) onTimeSelection?.invoke(selected)
                    }
                    isDragging = false
                    updateCursorForHover(e.x, e.y)
                    needsRepaint = true
                }
            }

            override fun mouseMoved(e: MouseEvent) {
                hoverX = e.x
                hoverY = e.y
                updateCursorForHover(e.x, e.y)
                onCursorChange?.invoke(buildHoverState(e.x, e.y))
                onHoverPositionChange?.invoke()
                needsRepaint = true
            }

            override fun mouseExited(e: MouseEvent) {
                hoverX = -1
                hoverY = -1
                cursor = Cursor.getDefaultCursor()
                onCursorChange?.invoke(null)
                onHoverPositionChange?.invoke()
                needsRepaint = true
            }

            override fun mouseWheelMoved(e: MouseWheelEvent) {
                val delta = e.preciseWheelRotation
                if (delta == 0.0) return
                onPlotActivated?.invoke()
                val factor = if (delta > 0) 1.25 else 0.8

                // Shift+滚轮 或 鼠标位于 Y 轴标签区（左侧 marginLeft 内）：纵向缩放（围绕光标处数值）
                if (e.isShiftDown || e.x < marginLeft) {
                    val plotH = plotH()
                    if (plotH > 0) {
                        val frac = ((e.y - marginTop).toDouble() / plotH).coerceIn(0.0, 1.0)
                        val pivot = yMax - frac * (yMax - yMin)
                        if (autoRange) {
                            autoRange = false
                            onAutoRangeChange?.invoke(false)
                        }
                        yMin = pivot - (pivot - yMin) * factor
                        yMax = pivot + (yMax - pivot) * factor
                    }
                } else {
                    // 默认滚轮：横向缩放时间窗口，围绕光标所在时间点展开
                    val plotW = plotW()
                    val (t0, t1) = timeRange()
                    val frac = if (plotW > 0) ((e.x - marginLeft).toDouble() / plotW).coerceIn(0.0, 1.0) else 0.5
                    val pivotT = t0 + frac * (t1 - t0)
                    val newSpan = setHorizontalSpan(horizontalSpan() * factor)
                    if (!followLatest) {
                        viewEndSec = pivotT + (1.0 - frac) * newSpan
                        val minEnd = earliestTimeSec() + newSpan * 0.05
                        val maxEnd = latestTimeSec()
                        viewEndSec = viewEndSec.coerceIn(minEnd, max(minEnd, maxEnd))
                    }
                    onHorizontalChange?.invoke()
                }

                if (hoverX >= 0) onCursorChange?.invoke(buildHoverState(hoverX, hoverY))
                onHoverPositionChange?.invoke()
                needsRepaint = true
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.isShiftDown) return
                if (e.clickCount == 2) {
                    resetView()
                } else if (e.isAltDown) {
                    // Alt + 单击：在光标处放置/切换标记游标 A
                    val (t0, t1) = timeRange()
                    val plotW = plotW()
                    if (plotW > 0 && e.x in marginLeft..(marginLeft + plotW)) {
                        pinnedCursorTimeSec = t0 + ((e.x - marginLeft).toDouble() / plotW) * (t1 - t0)
                        onHorizontalChange?.invoke()
                        onHoverPositionChange?.invoke()
                        needsRepaint = true
                    }
                }
            }
        }
        addMouseListener(mouse)
        addMouseMotionListener(mouse)
        addMouseWheelListener(mouse)
    }

    private fun updateCursorForHover(x: Int, y: Int) {
        cursor = if (!followLatest && returnToLiveBounds?.contains(x, y) == true) {
            Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        } else if (x in marginLeft..(marginLeft + plotW()) && y in marginTop..(marginTop + plotH())) {
            Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
        } else {
            Cursor.getDefaultCursor()
        }
    }

    fun setFrame(data: Map<Long, List<ScopeSample>>, variables: List<ScopeVariable>) = setFrame(data, variables, null)

    internal fun setFrame(
        data: Map<Long, List<ScopeSample>>, variables: List<ScopeVariable>, xAxis: ScopeXAxis?,
        sharedTimeBounds: Pair<Long, Long>? = null,
    ) {
        val previous = variableXAxis
        val axisChanged = previous?.channel?.channelId != xAxis?.channel?.channelId ||
            previous?.channel?.format != xAxis?.channel?.format
        if (axisChanged) {
            variableSpan = null
            pinnedCursorTimeSec = null
        } else if (previous != null && xAxis != null && previous.origin != xAxis.origin) {
            val shift = (previous.origin - xAxis.origin).toDouble()
            if (shift.isFinite()) {
                viewEndSec += shift
                pinnedCursorTimeSec = pinnedCursorTimeSec?.plus(shift)
            }
        }
        val visualsChanged = axisChanged || this.variables != variables
        variableXAxis = xAxis
        this.data = data
        xyData = if (xAxis == null) emptyMap() else data.mapValues { (_, series) ->
            series as? ScopeXYSeries ?: ScopeXYSeries.index(series)
        }
        this.variables = variables
        cursorReadings = null
        if (xAxis == null) {
            if (sharedTimeBounds == null) recomputeTimeExtremes()
            else {
                cachedEarliestNanos = sharedTimeBounds.first
                cachedLatestNanos = sharedTimeBounds.second
            }
        }
        if (axisChanged) resetView()
        if (!isPaused || visualsChanged) {
            needsRepaint = true
        }
    }

    fun clear() {
        data = emptyMap()
        xyData = emptyMap()
        variables = emptyList()
        variableXAxis = null
        variableSpan = null
        cursorReadings = null
        cachedLatestNanos = Long.MIN_VALUE
        cachedEarliestNanos = Long.MAX_VALUE
        viewEndSec = 0.0
        followLatest = true
        autoRange = true
        autoRangeNeedsImmediateFit = true
        autoRangeShrinkHoldDeadline = 0L
        pinnedCursorTimeSec = null
        linkedCursor = null
        hoverX = -1
        hoverY = -1
        returnToLiveBounds = null
        onFollowChange?.invoke(true)
        onAutoRangeChange?.invoke(true)
        onCursorChange?.invoke(null)
        onHorizontalChange?.invoke()
        needsRepaint = true
    }

    fun setFollowLatest(follow: Boolean) {
        if (!follow && followLatest) {
            viewEndSec = timeRange().second
            if (variableXAxis != null) variableSpan = horizontalSpan()
        }
        followLatest = follow
        if (follow) {
            viewEndSec = latestTimeSec()
        }
        onFollowChange?.invoke(follow)
        onHorizontalChange?.invoke()
        needsRepaint = true
    }

    fun isFollowLatest(): Boolean = followLatest

    fun setAutoRange(auto: Boolean) {
        autoRange = auto
        if (auto) {
            autoRangeNeedsImmediateFit = true
            autoRangeShrinkHoldDeadline = 0L
        }
        onAutoRangeChange?.invoke(auto)
        needsRepaint = true
    }

    fun isAutoRange(): Boolean = autoRange

    fun setPaused(paused: Boolean) {
        isPaused = paused
        needsRepaint = true
    }

    fun isPaused(): Boolean = isPaused

    fun resetView() {
        followLatest = true
        variableSpan = null
        autoRange = true
        autoRangeNeedsImmediateFit = true
        autoRangeShrinkHoldDeadline = 0L
        viewEndSec = latestTimeSec()
        onFollowChange?.invoke(true)
        onAutoRangeChange?.invoke(true)
        hoverX = -1
        hoverY = -1
        onCursorChange?.invoke(null)
        onHorizontalChange?.invoke()
        onHoverPositionChange?.invoke()
        needsRepaint = true
    }

    fun setSampleRate(rate: Double) {
        if (currentRateHz == rate) return
        currentRateHz = rate
        if (!isPaused) needsRepaint = true
    }

    /** Current horizontal units per division (seconds on the host time axis). */
    fun timePerDivision(): Double = horizontalSpan() / V_DIVS

    fun setTimePerDivision(value: Double) {
        if (value.isFinite() && value > 0) {
            setHorizontalSpan(value * V_DIVS)
            onHorizontalChange?.invoke()
        }
        needsRepaint = true
    }

    private fun horizontalSpan(): Double {
        val axis = variableXAxis ?: return timeSpanSec
        return variableSpan ?: if (axis.max > axis.min) ((axis.max - axis.min) * 1.06).coerceAtMost(Double.MAX_VALUE) else 1.0
    }

    private fun setHorizontalSpan(span: Double): Double {
        val axis = variableXAxis
        if (axis == null) {
            timeSpanSec = span.coerceIn(0.005, 3600.0)
            return timeSpanSec
        }
        val minimum = Math.ulp(max(abs(axis.min), abs(axis.max))) * 16
        return span.coerceIn(minimum, Double.MAX_VALUE).also { variableSpan = it }
    }

    /** 当前 Y 轴每格数值。 */
    fun valuePerDivision(): Double = (yMax - yMin) / H_DIVS

    /** 设置 Y 轴每格数值。 */
    fun setValuePerDivision(value: Double) {
        if (value <= 0) return
        val range = value * H_DIVS
        val center = (yMax + yMin) / 2.0
        yMin = center - range / 2.0
        yMax = center + range / 2.0
        autoRange = false
        onAutoRangeChange?.invoke(false)
        needsRepaint = true
    }

    /** 设置 Y 轴固定显示范围 [min, max]。 */
    fun setYRange(min: Double, max: Double) {
        if (min >= max) return
        yMin = min
        yMax = max
        autoRange = false
        onAutoRangeChange?.invoke(false)
        needsRepaint = true
    }

    /** 获取当前 Y 轴显示范围 (min, max)。 */
    fun yRange(): Pair<Double, Double> = Pair(yMin, yMax)

    /** 构建波形画布右键菜单。 */
    private fun buildContextMenu(clickX: Int, clickY: Int): JPopupMenu {
        val menu = JPopupMenu()

        if (!followLatest) {
            menu.add(JMenuItem("返回实时跟随最新 (Follow)").apply {
                addActionListener { setFollowLatest(true) }
            })
        }
        if (!autoRange) {
            menu.add(JMenuItem("恢复 Y 轴自动量程 (Auto Range)").apply {
                addActionListener { setAutoRange(true) }
            })
        }
        menu.addSeparator()

        val plotW = plotW()
        val (t0, t1) = timeRange()
        val clickT = if (plotW > 0 && clickX in marginLeft..(marginLeft + plotW)) {
            t0 + ((clickX - marginLeft).toDouble() / plotW) * (t1 - t0)
        } else null

        if (clickT != null) {
            menu.add(JMenuItem("在此放置标记游标 A (${formatPosition(clickT)})").apply {
                addActionListener {
                    pinnedCursorTimeSec = clickT
                    onHorizontalChange?.invoke()
                    onHoverPositionChange?.invoke()
                    needsRepaint = true
                }
            })
        }
        if (pinnedCursorTimeSec != null) {
            menu.add(JMenuItem("清除标记游标 A").apply {
                addActionListener {
                    pinnedCursorTimeSec = null
                    onHorizontalChange?.invoke()
                    onHoverPositionChange?.invoke()
                    needsRepaint = true
                }
            })
        }
        menu.addSeparator()

        val horizontalUnit = if (variableXAxis == null) "时间" else "数值"
        menu.add(JMenuItem("设置 X 单位长度（每格$horizontalUnit）...").apply {
            addActionListener { onRequestSetTimePerDiv?.invoke() }
        })
        menu.add(JMenuItem("设置 Y 单位长度（每格数值）...").apply {
            addActionListener { onRequestSetValuePerDiv?.invoke() }
        })
        menu.addSeparator()
        menu.add(JMenuItem("清除采样数据").apply {
            addActionListener { onRequestClearData?.invoke() }
        })
        menu.add(JMenuItem("导出 CSV...").apply {
            addActionListener { onRequestExportCsv?.invoke() }
        })
        return menu
    }

    private fun installKeyboardShortcuts() {
        fun bind(keyStroke: KeyStroke, id: String, action: () -> Unit) {
            getInputMap(WHEN_FOCUSED).put(keyStroke, id)
            actionMap.put(id, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = action()
            })
        }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "scope.togglePause") {
            onTogglePauseRequest?.invoke() ?: setPaused(!isPaused)
        }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "scope.clearOverlay") {
            clearCursorsOrSelection()
        }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_R, 0), "scope.resetView") { resetView() }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0), "scope.returnLive") { resetView() }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_G, 0), "scope.toggleGrid") {
            showGrid = !showGrid
            onGridChange?.invoke(showGrid)
        }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_EQUALS, 0), "scope.zoomInEq") { zoomHorizontal(0.8) }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_ADD, 0), "scope.zoomInAdd") { zoomHorizontal(0.8) }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_MINUS, 0), "scope.zoomOutMin") { zoomHorizontal(1.25) }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_SUBTRACT, 0), "scope.zoomOutSub") { zoomHorizontal(1.25) }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), "scope.panLeft") { panHorizontal(-0.15) }
        bind(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), "scope.panRight") { panHorizontal(0.15) }
    }

    internal fun clearCursorsOrSelection() {
        var changed = false
        if (pinnedCursorTimeSec != null) {
            pinnedCursorTimeSec = null
            onHorizontalChange?.invoke()
            onHoverPositionChange?.invoke()
            changed = true
        }
        if (timeSelection != null || rangeDraft != null) {
            cancelTimeSelectionDrag()
            timeSelection = null
            onClearTimeSelectionRequest?.invoke()
            changed = true
        }
        if (changed) needsRepaint = true
    }

    internal fun zoomHorizontal(factor: Double) {
        val (t0, t1) = timeRange()
        val pivotT = (t0 + t1) * 0.5
        val newSpan = setHorizontalSpan(horizontalSpan() * factor)
        if (!followLatest) {
            viewEndSec = pivotT + 0.5 * newSpan
            val minEnd = earliestTimeSec() + newSpan * 0.05
            val maxEnd = latestTimeSec()
            viewEndSec = viewEndSec.coerceIn(minEnd, max(minEnd, maxEnd))
        }
        onHorizontalChange?.invoke()
        if (hoverX >= 0) onCursorChange?.invoke(buildHoverState(hoverX, hoverY))
        onHoverPositionChange?.invoke()
        needsRepaint = true
    }

    internal fun panHorizontal(fraction: Double) {
        val span = horizontalSpan()
        if (followLatest) {
            viewEndSec = timeRange().second
            if (variableXAxis != null) variableSpan = span
            followLatest = false
            onFollowChange?.invoke(false)
        }
        viewEndSec += span * fraction
        val minEnd = earliestTimeSec() + span * 0.05
        val maxEnd = latestTimeSec()
        viewEndSec = viewEndSec.coerceIn(minEnd, max(minEnd, maxEnd))
        onHorizontalChange?.invoke()
        if (hoverX >= 0) onCursorChange?.invoke(buildHoverState(hoverX, hoverY))
        onHoverPositionChange?.invoke()
        needsRepaint = true
    }

    private fun isDark(): Boolean = MonitorUiTokens.isDarkTheme()

    /** 查找具有最多有效样本的参考通道。 */
    fun referenceSeries(): List<ScopeSample>? =
        data.values.maxByOrNull { it.size }

    // 时间戳极值缓存：paint/hover/drag 每帧多次查询，若每次都对全部样本 O(n) 扫描，
    // 50k×通道×30fps 会造成每秒数百万次比较。setFrame/clear 写入点重算一次，查询 O(1)。
    private var cachedLatestNanos: Long = Long.MIN_VALUE
    private var cachedEarliestNanos: Long = Long.MAX_VALUE

    private fun recomputeTimeExtremes() {
        // 乱序防御语义不变：全局 min/max 与逐点全扫严格一致。
        // 冻结快照在捕获时保留极值；外部构造的列表仍支持乱序数据。
        var latest = Long.MIN_VALUE
        var earliest = Long.MAX_VALUE
        for (series in data.values) {
            val range = when (series) {
                is SampleSeries.FrozenSamples -> series.nanosRange
                is SampleSeries -> series.nanosRange()
                else -> null
            }
            if (range != null) {
                earliest = minOf(earliest, range.first)
                latest = maxOf(latest, range.second)
            } else {
                for (s in series) {
                    if (s.timestampNanos > latest) latest = s.timestampNanos
                    if (s.timestampNanos < earliest) earliest = s.timestampNanos
                }
            }
        }
        cachedLatestNanos = latest
        cachedEarliestNanos = earliest
    }

    /** 数据集中的最新时间戳（秒）。 */
    fun latestTimeSec(): Double {
        variableXAxis?.let { return it.max }
        val latest = cachedLatestNanos
        if (latest == Long.MIN_VALUE) return 0.0
        return (latest / 1e9).coerceAtLeast(0.0)
    }

    /** 数据集中的最早时间戳（秒）。 */
    fun earliestTimeSec(): Double {
        variableXAxis?.let { return it.min }
        val earliest = cachedEarliestNanos
        if (earliest == Long.MAX_VALUE) return 0.0
        return earliest / 1e9
    }

    private fun labelFont(style: Int, sizePt: Float): Font =
        MonitorUiTokens.labelFont(style, sizePt)

    private fun monoFont(style: Int, sizePt: Float): Font =
        MonitorUiTokens.monoFont(style, sizePt)

    /**
     * 当前可见时间区间 [t0, t1]（秒）。
     * - followLatest=true 时：右边缘为真实最新时间 latestTimeSec()；
     * - followLatest=false 时：右边缘为手动拖拽定位的绝对 viewEndSec，不会随着新采样数据注入而持续前进。
     */
    fun timeRange(): Pair<Double, Double> {
        val span = horizontalSpan()
        val end = if (followLatest) {
            val axis = variableXAxis
            if (axis != null && variableSpan == null) axis.max + (span - (axis.max - axis.min)).coerceAtLeast(0.0) / 2
            else latestTimeSec()
        } else viewEndSec
        return Pair(end - span, end)
    }

    private fun readingsAt(x: Double): Map<Long, CursorReading> {
        val pin = pinnedCursorTimeSec
        val tolerance = if (variableXAxis != null) horizontalSpan() * (6.0 / max(1, plotW())) else 0.0
        cursorReadings?.let {
            if (it.x == x && it.pin == pin && it.tolerance == tolerance) return it.readings
        }
        val readings = buildMap {
            for (variable in variables) {
                if (!variable.visible) continue
                val series = data[variable.channelId] ?: continue
                val xySeries = xyData[variable.channelId]
                fun read(at: Double): Float? = if (xySeries == null) {
                    ScopeSamples.valueAt(series, (at * 1e9).toLong())
                } else xySeries.nearestValue(at, tolerance)
                put(variable.channelId, CursorReading(read(x), pin?.let(::read)))
            }
        }
        cursorReadings = CursorReadings(x, pin, tolerance, readings)
        return readings
    }

    /**
     * 计算规范 1-2-5 分度步进的 Y 轴 [min, max] 视窗范围（共 H_DIVS = 8 格）：
     * - 双极对称交流/正弦信号：0 点强制锁定在正中间第 4 格；
     * - 单极偏正信号（如 0~3.3V / 0~100）：0 点对齐底部；
     * - 单极偏负信号：0 点对齐顶部；
     * - 偏移信号：整倍数分度网格整数对齐。
     */
    internal fun calculateNiceRange(minVal: Double, maxVal: Double): Pair<Double, Double> {
        if (!minVal.isFinite() || !maxVal.isFinite()) return Pair(-1.0, 1.0)
        var low = minVal
        var high = maxVal
        if (low == high) {
            val span = if (abs(low) > 1e-6) abs(low) * 0.2 else 2.0
            low -= span / 2.0
            high += span / 2.0
        } else if (low > high) {
            val tmp = low
            low = high
            high = tmp
        }

        val dataSpan = high - low
        if (!dataSpan.isFinite() || dataSpan <= 0.0) return Pair(-1.0, 1.0)
        val rawUnit = dataSpan / 6.0
        val unit = niceUnit(rawUnit)

        // 1. 双极对称信号（零点在中间附近，如正弦波/交流信号）：
        if (low < 0.0 && high > 0.0) {
            val maxAbs = max(abs(low), abs(high))
            val minAbs = min(abs(low), abs(high))
            if (minAbs / maxAbs >= 0.2) {
                var symUnit = unit
                if (symUnit * 3.6 < maxAbs) {
                    symUnit = niceUnit(maxAbs / 3.6)
                }
                return Pair(-symUnit * 4.0, symUnit * 4.0)
            }
        }

        // 2. 单极性偏正信号（如 0~3.3V, 0~5V, 计数器 0~100）：
        if (low >= -unit * 0.5 && high > 0.0) {
            val targetMin = if (low < 0.0) -unit else 0.0
            var finalUnit = niceUnit((high - targetMin) / 7.0)
            if (targetMin + finalUnit * H_DIVS < high) {
                finalUnit = niceUnit((high - targetMin) / (H_DIVS - 1.0))
            }
            var guard = 0
            while (targetMin + finalUnit * H_DIVS < high && finalUnit.isFinite() && guard++ < 64) {
                val grown = niceUnit(finalUnit * 1.5)
                finalUnit = if (grown > finalUnit) grown else finalUnit * 2.0
            }
            return Pair(targetMin, targetMin + finalUnit * H_DIVS)
        }

        // 3. 单极性偏负信号（如 -12V~0）：
        if (high <= unit * 0.5 && low < 0.0) {
            val targetMax = if (high > 0.0) unit else 0.0
            var finalUnit = niceUnit((targetMax - low) / 7.0)
            if (targetMax - finalUnit * H_DIVS > low) {
                finalUnit = niceUnit((targetMax - low) / (H_DIVS - 1.0))
            }
            var guard = 0
            while (targetMax - finalUnit * H_DIVS > low && finalUnit.isFinite() && guard++ < 64) {
                val grown = niceUnit(finalUnit * 1.5)
                finalUnit = if (grown > finalUnit) grown else finalUnit * 2.0
            }
            return Pair(targetMax - finalUnit * H_DIVS, targetMax)
        }

        // 4. 通用带偏移信号（如 50~60 或 -100~-80）：
        val center = (low + high) / 2.0
        val centerQuantized = round(center / unit) * unit
        var targetMin = centerQuantized - 4.0 * unit
        var targetMax = centerQuantized + 4.0 * unit
        if (low < targetMin) {
            val shift = ceil((targetMin - low) / unit) * unit
            targetMin -= shift
            targetMax -= shift
        }
        if (high > targetMax) {
            val shift = ceil((high - targetMax) / unit) * unit
            targetMin += shift
            targetMax += shift
        }
        return Pair(targetMin, targetMax)
    }

    /**
     * 计算可见时间范围内的 Y 轴范围。
     * 采用规范 1-2-5 步进量程、全量采样扫描以及滞后防抖机制（Hysteresis + Hold-off），
     * 彻底解决正弦波等周期波形滚动时 Y 轴不断跳动颤抖的问题。
     */
    private fun computeAutoRange(t0: Double, t1: Double) {
        val variableAxis = variableXAxis != null
        val t0Nanos = (t0 * 1e9).toLong()
        val t1Nanos = ((t1 + 1e-9) * 1e9).toLong()
        var minVal = Double.POSITIVE_INFINITY
        var maxVal = Double.NEGATIVE_INFINITY

        for (v in variables) {
            if (!v.visible) continue
            if (variableAxis) {
                val (low, high) = xyData[v.channelId]?.valueRange(t0, t1) ?: continue
                minVal = minOf(minVal, low)
                maxVal = maxOf(maxVal, high)
                continue
            }
            val series = data[v.channelId] ?: continue
            if (series.isEmpty()) continue
            val startIdx = ScopeSamples.firstAtOrAfter(series, t0Nanos)
            val endIdx = ScopeSamples.firstAtOrAfter(series, t1Nanos)
            if (startIdx >= endIdx) continue

            // 完整遍历可见窗口内的有效采样点，杜绝抽样步长跳步造成的波峰漏判与数值抖动
            for (i in startIdx until endIdx) {
                val sample = series[i]
                val valF = sample.value
                if (valF.isFinite()) {
                    val d = valF.toDouble()
                    if (d < minVal) minVal = d
                    if (d > maxVal) maxVal = d
                }
            }
        }

        if (minVal.isInfinite() || maxVal.isInfinite()) {
            if (yMin == yMax) {
                yMin = -1.0
                yMax = 1.0
            }
            return
        }

        // 首次初始化、切换模式或点击清空/复位后立即快速对齐最佳量程
        if (autoRangeNeedsImmediateFit || yMin >= yMax) {
            val (tMin, tMax) = calculateNiceRange(minVal, maxVal)
            yMin = tMin
            yMax = tMax
            autoRangeNeedsImmediateFit = false
            autoRangeShrinkHoldDeadline = 0L
            return
        }

        val currentSpan = yMax - yMin
        val dataSpan = maxVal - minVal

        // 1. 扩大量程判断（Expansion）：
        // 若波形溢出当前可视坐标系（或贴近边缘，占比超 95%），立即外扩
        val isOverflow = minVal < yMin || maxVal > yMax || (currentSpan > 0.0 && dataSpan > 0.95 * currentSpan)
        if (isOverflow) {
            val (tMin, tMax) = calculateNiceRange(minVal, maxVal)
            yMin = tMin
            yMax = tMax
            autoRangeShrinkHoldDeadline = 0L
            return
        }

        // 2. 滞后死区判断（Hysteresis Deadband）：
        // 评估波形在当前视窗内的有效显示占用比例（考虑零基准与对称基准）：
        val effectiveOccupancy = when {
            abs(yMin) < 1e-6 && minVal >= -1e-6 && yMax > 0.0 -> maxVal / yMax
            abs(yMax) < 1e-6 && maxVal <= 1e-6 && yMin < 0.0 -> abs(minVal) / abs(yMin)
            abs(yMin + yMax) < 1e-6 && yMax > 0.0 -> max(abs(minVal), abs(maxVal)) / yMax
            else -> if (currentSpan > 0.0) dataSpan / currentSpan else 0.5
        }

        // 若波形处于 30% ~ 95% 的合理可视高度，保持现有量程 100% 绝对静止，彻底消灭逐帧跳动
        if (effectiveOccupancy >= 0.30) {
            autoRangeShrinkHoldDeadline = 0L
            return
        }

        // 3. 收缩量程判断（Contraction / Hold-off）：
        // 若幅度显著降低（占比 < 30%），绝不立即缩小，必须持续低幅 1200ms 以上方允许收缩
        val now = System.currentTimeMillis()
        if (autoRangeShrinkHoldDeadline == 0L) {
            autoRangeShrinkHoldDeadline = now + 1200L
        } else if (now >= autoRangeShrinkHoldDeadline) {
            val (tMin, tMax) = calculateNiceRange(minVal, maxVal)
            yMin = tMin
            yMax = tMax
            autoRangeShrinkHoldDeadline = 0L
        }
    }

    private fun formatNum(v: Double): String {
        if (abs(v) < 1e-9) return "0"
        val a = abs(v)
        return when {
            a >= 1e6 || a < 1e-4 -> String.format(Locale.ROOT, "%.2e", v)
            a >= 1000.0 -> String.format(Locale.ROOT, "%.0f", v)
            a >= 10.0 -> String.format(Locale.ROOT, "%.2f", v)
            else -> String.format(Locale.ROOT, "%.4f", v)
        }
    }

    private fun formatPosition(x: Double, decimals: Int = 4): String {
        val axis = variableXAxis ?: return String.format(Locale.ROOT, "%.${decimals}fs", x)
        return if (x.isFinite()) formatVariablePosition(axis.absolute(x)) else ""
    }

    private fun formatDelta(dx: Double): String {
        if (variableXAxis == null) return String.format(Locale.ROOT, "%+.4fs", dx)
        if (!dx.isFinite()) return ""
        return (if (dx >= 0) "+" else "") + formatVariablePosition(BigDecimal.valueOf(dx))
    }

    private fun formatVariablePosition(position: BigDecimal): String {
        val step = horizontalSpan() / V_DIVS
        val scale = (ceil(-log10(step)).toInt().coerceIn(-1, 323) + 1)
        val rounded = position.setScale(scale, RoundingMode.HALF_UP).stripTrailingZeros()
        return if (rounded.scale() > 12 || rounded.precision() - rounded.scale() > 25) rounded.toString()
            else rounded.toPlainString()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

            val dark = isDark()
            val bgColor = JBColor.background()
            val gridColor = if (dark) Color(255, 255, 255, 18) else Color(0xDB, 0xE2, 0xEE)
            val minorGrid = if (dark) Color(255, 255, 255, 9) else Color(0xED, 0xF1, 0xF7)
            val axisColor = if (dark) Color(0x62, 0x6A, 0x78) else Color(0x9A, 0xA4, 0xB2)
            val textColor = if (dark) Color(0xC0, 0xC7, 0xD2) else Color(0x4B, 0x55, 0x65)

            g2.color = bgColor
            g2.fillRect(0, 0, width, height)

            val plotW = plotW()
            val plotH = plotH()
            if (plotW <= 0 || plotH <= 0) return

            val ref = referenceSeries()
            val total = ref?.size ?: 0
            if (total < if (variableXAxis == null) 2 else 1) {
                drawEmptyState(g2, dark, textColor, plotW, plotH)
                return
            }

            // 自适应/最新时间范围
            val (t0, t1) = timeRange()
            if (autoRange) {
                computeAutoRange(t0, t1)
            }
            val rangeY = if (abs(yMax - yMin) < 1e-9) 1.0 else yMax - yMin
            val dt = if (variableXAxis == null) (t1 - t0).coerceAtLeast(1e-9) else horizontalSpan()

            fun xOf(t: Double): Double =
                marginLeft + ((t - t0) / dt) * plotW

            fun yOf(v: Double): Double =
                marginTop + (1.0 - (v - yMin) / rangeY) * plotH

            if (variableXAxis == null) {
                val selection = rangeDraft ?: timeSelection
                if (selection != null) {
                    val from = maxOf(selection.fromNs / 1e9, t0)
                    val to = minOf(selection.toNs / 1e9, t1)
                    if (to >= from) {
                        val start = xOf(from).toInt()
                        val end = xOf(to).toInt()
                        val selW = (end - start).coerceAtLeast(1)
                        g2.color = MonitorUiTokens.selectionFill(dark)
                        g2.fillRect(start, marginTop, selW, plotH)
                        g2.color = MonitorUiTokens.selectionBorder(dark)
                        g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1f))
                        g2.drawLine(start, marginTop, start, marginTop + plotH)
                        if (end > start) g2.drawLine(end, marginTop, end, marginTop + plotH)
                        val durSec = (selection.toNs - selection.fromNs) / 1e9
                        val selLabel = String.format(Locale.ROOT, "%.3fs - %.3fs (%.3fs)", selection.fromNs / 1e9, selection.toNs / 1e9, durSec)
                        g2.font = labelFont(Font.BOLD, 9.5f)
                        val sfm = g2.fontMetrics
                        val padH = JBUI.scale(8)
                        val pillW = sfm.stringWidth(selLabel) + padH
                        val pillH = sfm.height + JBUI.scale(4)
                        if (plotW >= pillW + JBUI.scale(8)) {
                            val pillX = ((start + end) / 2 - pillW / 2).coerceIn(marginLeft + JBUI.scale(2), max(marginLeft + JBUI.scale(2), marginLeft + plotW - pillW - JBUI.scale(2)))
                            val pillY = marginTop + JBUI.scale(3)
                            g2.color = MonitorUiTokens.pillBackground(dark)
                            g2.fillRoundRect(pillX, pillY, pillW, pillH, JBUI.scale(4), JBUI.scale(4))
                            g2.color = MonitorUiTokens.selectionBorder(dark)
                            g2.drawRoundRect(pillX, pillY, pillW, pillH, JBUI.scale(4), JBUI.scale(4))
                            g2.color = MonitorUiTokens.hudPrimaryText(dark)
                            g2.drawString(selLabel, pillX + padH / 2, pillY + sfm.ascent + JBUI.scale(2))
                        }
                    }
                }
                for (event in timelineEvents) {
                    val anchor = event.anchorNs ?: continue
                    val time = (anchor - timelineOriginNs) / 1e9
                    if (time !in t0..t1) continue
                    val x = xOf(time).toInt()
                    val selected = anchor == focusedTimelineNs
                    g2.color = if (event.kind == ScopeEventKind.FAULT) JBColor(0xBC3131, 0xFF7770) else JBColor(0x125B93, 0x70B8F0)
                    g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(if (selected) 2f else 1f))
                    g2.drawLine(x, marginTop, x, if (selected) height - marginBottom else marginTop + JBUI.scale(9))
                }
            }

            // --- Y 网格与刻度数值（按高度自适应分格密度，避免矮分屏下标签重叠）---
            val yDivs = max(2, min(H_DIVS, plotH / JBUI.scale(28).coerceAtLeast(1)))
            val tickLen = JBUI.scale(3)
            g2.font = monoFont(Font.PLAIN, 9f)
            for (i in 0..yDivs) {
                val yPos = marginTop + (i * plotH / yDivs.toDouble())
                val value = yMax - (i * rangeY / yDivs)
                if (showGrid) {
                    g2.color = if (i == 0 || i == yDivs) gridColor else minorGrid
                    g2.stroke = BasicStroke(1f)
                    g2.drawLine(marginLeft, yPos.toInt(), width - marginRight, yPos.toInt())
                } else {
                    // 网格关闭时，绘制左侧刻度短线
                    g2.color = axisColor
                    g2.stroke = BasicStroke(1f)
                    g2.drawLine(marginLeft - tickLen, yPos.toInt(), marginLeft, yPos.toInt())
                }
                g2.color = textColor
                drawRightAligned(g2, formatNum(value), marginLeft - JBUI.scale(8), yPos.toInt())
            }

            // --- X 网格与自适应时间小数位数 ---
            val stepSec = (t1 - t0) / V_DIVS
            val decimals = max(1, min(6, ceil(-log10(max(stepSec, 1e-9))).toInt() + 1))

            g2.font = monoFont(Font.PLAIN, 9f)
            var labelEnd = Double.NEGATIVE_INFINITY
            val minLabelGap = JBUI.scale(8).toDouble()
            for (i in 0..V_DIVS) {
                val xPos = marginLeft + (i * plotW / V_DIVS.toDouble())
                if (showGrid) {
                    g2.color = if (i == 0 || i == V_DIVS) gridColor else minorGrid
                    g2.stroke = BasicStroke(1f)
                    g2.drawLine(xPos.toInt(), marginTop, xPos.toInt(), height - marginBottom)
                } else {
                    // 网格关闭时，绘制底部刻度短线
                    g2.color = axisColor
                    g2.stroke = BasicStroke(1f)
                    g2.drawLine(xPos.toInt(), height - marginBottom, xPos.toInt(), height - marginBottom + tickLen)
                }
                val tVal = t0 + i * stepSec
                g2.color = textColor
                val text = formatPosition(tVal, decimals)
                val halfWidth = g2.fontMetrics.stringWidth(text) / 2.0
                if (xPos - halfWidth >= labelEnd + minLabelGap) {
                    drawCentered(g2, text, xPos.toInt(), height - marginBottom + g2.fontMetrics.ascent + JBUI.scale(4))
                    labelEnd = xPos + halfWidth
                }
            }

            // --- 零刻度线 ---
            if (yMin <= 0.0 && yMax >= 0.0) {
                val zeroY = yOf(0.0)
                g2.color = if (dark) Color(140, 160, 190, 110) else Color(0xBA, 0xC6, 0xD8)
                g2.stroke = BasicStroke(1.1f)
                g2.drawLine(marginLeft, zeroY.toInt(), width - marginRight, zeroY.toInt())
            }

            // --- 坐标轴 ---
            g2.color = axisColor
            g2.stroke = BasicStroke(1.2f)
            g2.drawLine(marginLeft, marginTop, marginLeft, height - marginBottom)
            g2.drawLine(marginLeft, height - marginBottom, width - marginRight, height - marginBottom)

            // --- 曲线（带裁切）---
            g2.clipRect(marginLeft, marginTop, plotW, plotH)
            val visibleVars = variables.filter { it.visible && it.resolved }
            val clipPadding = (3.0 / plotW) * dt
            for (variable in visibleVars) {
                val series = data[variable.channelId] ?: continue
                if (variableXAxis != null) {
                    val xySeries = xyData.getValue(variable.channelId)
                    drawVariableCurve(g2, xySeries, t0 - clipPadding, t0 + dt + clipPadding, variable, dark, ::xOf, ::yOf)
                } else if (series.size >= 2) {
                    drawCurve(g2, series, t0, t1, plotW, plotH, dark, variable, ::xOf, ::yOf)
                }
            }
            g2.clip = null

            // --- 游标 A（测距标记线）---
            drawPinnedCursorA(g2, t0, t1, plotW, plotH, dark, ::xOf)

            // --- 状态胶囊 & “返回实时” 交互按钮（先计算 returnToLiveBounds，方便 HUD 自动避让）---
            if (showPlotStatus) {
                drawStatusPill(g2, dark, textColor, plotW)
                drawReturnToLiveButton(g2, dark, plotW)
            } else returnToLiveBounds = null

            // --- 悬停十字线与游标浮层 ---
            drawHoverOverlay(g2, t0, t1, plotW, plotH, dark, visibleVars, ::yOf)
            linkedCursor?.takeIf { it in t0..t1 }?.let { x ->
                val pixel = xOf(x).toInt()
                val dash = MonitorUiTokens.scaleFloat(4f)
                g2.color = MonitorUiTokens.crosshairColor(dark)
                g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0f, floatArrayOf(dash, dash), 0f)
                g2.drawLine(pixel, marginTop, pixel, marginTop + plotH)
                val readings = readingsAt(x)
                val dotR = JBUI.scale(3)
                val dotD = dotR * 2
                for (variable in visibleVars) {
                    val value = readings[variable.channelId]?.atHover ?: continue
                    val y = yOf(value.toDouble()).toInt()
                    if (y !in marginTop..(marginTop + plotH)) continue
                    g2.color = MonitorUiTokens.channelColor(variable, dark)
                    g2.fillOval(pixel - dotR, y - dotR, dotD, dotD)
                    g2.color = MonitorUiTokens.cursorDotHalo(dark)
                    g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1f))
                    g2.drawOval(pixel - dotR, y - dotR, dotD, dotD)
                }
            }

            // --- 通道图例（大窗体开启时自绘；默认由底部紧凑通道芯片栏承载）---
            if (showInCanvasLegend && plotW > JBUI.scale(450) && plotH > JBUI.scale(240)) {
                drawLegend(g2, visibleVars, dark)
            }

        } finally {
            g2.dispose()
        }
    }

    private fun drawVariableCurve(
        g: Graphics2D, series: ScopeXYSeries, left: Double, right: Double, variable: ScopeVariable, dark: Boolean,
        xOf: (Double) -> Double, yOf: (Double) -> Double,
    ) {
        val contextPoints = when (displayMode) {
            DisplayMode.SCATTER -> 0
            DisplayMode.SMOOTH -> 2
            else -> 1
        }
        g.color = MonitorUiTokens.channelColor(variable, dark)
        g.stroke = BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val path = Path2D.Double()
        var previousX = Double.NaN
        var previousY = 0.0
        var points = 0
        fun finishSegment() {
            if (points == 1) g.fillOval(previousX.toInt() - 1, previousY.toInt() - 1, 3, 3)
            if (points > 1 && displayMode == DisplayMode.SMOOTH) path.lineTo(previousX, previousY)
            points = 0
        }
        for (range in series.visibleRanges(left, right, contextPoints)) {
            for (index in range) {
                val sample = series[index]
                val valid = sample.value.isFinite() && sample.plotX.isFinite()
                if (sample.gapBefore || !valid) finishSegment()
                if (!valid) continue
                val x = xOf(sample.plotX).coerceIn(-1e6, width + 1e6)
                val y = yOf(sample.value.toDouble()).coerceIn(-5000.0, height + 5000.0)
                if (displayMode == DisplayMode.SCATTER) {
                    if (x in 0.0..width.toDouble()) g.fillOval(x.toInt() - 2, y.toInt() - 2, 4, 4)
                    continue
                }
                if (points == 0) path.moveTo(x, y) else when (displayMode) {
                    DisplayMode.STEP -> {
                        path.lineTo(x, previousY)
                        path.lineTo(x, y)
                    }
                    DisplayMode.SMOOTH -> path.quadTo(previousX, previousY, (previousX + x) / 2, (previousY + y) / 2)
                    else -> path.lineTo(x, y)
                }
                previousX = x
                previousY = y
                points++
            }
            finishSegment()
        }
        g.draw(path)
    }

    private fun drawCurve(
        g2: Graphics2D,
        series: List<ScopeSample>,
        t0: Double,
        t1: Double,
        plotW: Int,
        plotH: Int,
        dark: Boolean,
        variable: ScopeVariable,
        xOf: (Double) -> Double,
        yOf: (Double) -> Double,
    ) {
        val t0Nanos = (t0 * 1e9).toLong()
        val t1Nanos = ((t1 + 1e-9) * 1e9).toLong()
        val startIdx = ScopeSamples.firstAtOrAfter(series, t0Nanos)
        val endIdx = ScopeSamples.firstAtOrAfter(series, t1Nanos)

        // 包含视野左右各 1 个样本，确保跨像素平滑连接到视窗边缘，避免两端出现空白缺口
        val actualStart = max(0, startIdx - 1)
        val actualEnd = min(series.size, endIdx + 1)
        val n = actualEnd - actualStart
        if (n <= 0) return

        val step = max(1, n / (plotW * 2))
        val baseColor = MonitorUiTokens.channelColor(variable, dark)

        if (displayMode == DisplayMode.SCATTER) {
            // 散点仅绘制真实有限采样点，绝不用 forEachHeld 在缺样/空档区伪造点
            g2.color = baseColor
            val stepS = max(1, n / plotW)
            var i = actualStart
            while (i < actualEnd) {
                val sample = series[i]
                if (sample.value.isFinite()) {
                    val x = xOf(sample.timestampNanos / 1e9)
                    val y = yOf(sample.value.toDouble()).coerceIn(-5000.0, plotH + 5000.0)
                    g2.fillOval((x - 1.6f).toInt(), (y - 1.6f).toInt(), 4, 4)
                }
                i += stepS
            }
            return
        }

        val path = Path2D.Float()
        // 缺样/空档"维持原值"渲染（用户指定语义）：NaN 与缺口区间以前值平延续到
        // 下一个有效采样，不断开。使用原始数组避免每帧装箱分配 Double/Float。
        val ptsT = DoubleArray(n)
        val ptsV = FloatArray(n)
        var ptsCount = 0
        ScopeSamples.forEachHeld(series, actualStart, actualEnd) { tSec, v ->
            if (ptsCount < n) {
                ptsT[ptsCount] = tSec
                ptsV[ptsCount] = v
                ptsCount++
            }
        }

        var first = true
        var prevX = 0.0
        var prevY = 0.0
        fun emitPt(tt: Double, vv: Float) {
            val x = xOf(tt)
            val y = yOf(vv.toDouble()).coerceIn(-5000.0, plotH + 5000.0)
            if (first) {
                path.moveTo(x, y)
                first = false
            } else {
                when (displayMode) {
                    DisplayMode.STEP -> {
                        path.lineTo(x, prevY) // 水平维持前一采样值
                        path.lineTo(x, y)     // 垂直跳变到新值
                    }
                    DisplayMode.SMOOTH -> {
                        val mx = (prevX + x) * 0.5
                        val my = (prevY + y) * 0.5
                        path.quadTo(prevX, prevY, mx, my)
                    }
                    else -> path.lineTo(x, y)
                }
            }
            prevX = x
            prevY = y
        }
        // 降采样点集：连线/平滑用包络（保极值不失真），阶梯只需代表点
        if (step <= 1) {
            for (i in 0 until ptsCount) emitPt(ptsT[i], ptsV[i])
        } else if (displayMode == DisplayMode.STEP) {
            var i = 0
            while (i < ptsCount) {
                emitPt(ptsT[i], ptsV[i])
                i += step
            }
        } else {
            var i = 0
            while (i < ptsCount) {
                val blockEnd = min(ptsCount, i + step)
                var minIdx = i
                var maxIdx = i
                for (j in i + 1 until blockEnd) {
                    if (ptsV[j] < ptsV[minIdx]) minIdx = j
                    if (ptsV[j] > ptsV[maxIdx]) maxIdx = j
                }
                val lastIdx = blockEnd - 1
                val firstExt = if (minIdx <= maxIdx) minIdx else maxIdx
                val secondExt = if (minIdx <= maxIdx) maxIdx else minIdx
                emitPt(ptsT[i], ptsV[i])
                if (firstExt > i) emitPt(ptsT[firstExt], ptsV[firstExt])
                if (secondExt > firstExt) emitPt(ptsT[secondExt], ptsV[secondExt])
                if (lastIdx > secondExt) emitPt(ptsT[lastIdx], ptsV[lastIdx])
                i = blockEnd
            }
        }
        if (!first && displayMode == DisplayMode.SMOOTH) {
            path.lineTo(prevX, prevY)
        }

        if (dark && step <= 2 && displayMode != DisplayMode.SCATTER) {
            g2.color = Color(baseColor.red, baseColor.green, baseColor.blue, 38)
            g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(3.2f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.draw(path)
        }
        g2.color = baseColor
        g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1.3f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g2.draw(path)
    }

    private fun drawPinnedCursorA(
        g2: Graphics2D,
        t0: Double,
        t1: Double,
        plotW: Int,
        plotH: Int,
        dark: Boolean,
        xOf: (Double) -> Double,
    ) {
        val tA = pinnedCursorTimeSec ?: return
        if (tA < t0 || tA > t1) return
        val xA = xOf(tA)
        val dashA = MonitorUiTokens.scaleFloat(5f)
        val dashB = MonitorUiTokens.scaleFloat(3f)
        g2.color = MonitorUiTokens.cursorLineColor(dark)
        g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1.2f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0f, floatArrayOf(dashA, dashB), 0f)
        g2.drawLine(xA.toInt(), marginTop, xA.toInt(), marginTop + plotH)

        // 标签 A
        g2.font = labelFont(Font.BOLD, 10f)
        val pillText = "Cursor A: ${formatPosition(tA)}"
        val fm = g2.fontMetrics
        val padH = JBUI.scale(8)
        val pw = fm.stringWidth(pillText) + padH
        val ph = fm.height + JBUI.scale(4)
        val minX = marginLeft
        val maxX = max(marginLeft, marginLeft + plotW - pw)
        val px = (xA - pw / 2).toInt().coerceIn(minX, maxX)
        g2.color = MonitorUiTokens.pillBackground(dark)
        g2.fillRoundRect(px, marginTop + JBUI.scale(2), pw, ph, JBUI.scale(4), JBUI.scale(4))
        g2.color = MonitorUiTokens.hudCursorAText(dark)
        g2.drawString(pillText, px + padH / 2, marginTop + JBUI.scale(2) + fm.ascent + JBUI.scale(2))
    }

    private fun drawHoverOverlay(
        g2: Graphics2D,
        t0: Double,
        t1: Double,
        plotW: Int,
        plotH: Int,
        dark: Boolean,
        visibleVars: List<ScopeVariable>,
        yOf: (Double) -> Double,
    ) {
        if (hoverX < marginLeft || hoverX > marginLeft + plotW || hoverY < marginTop || hoverY > marginTop + plotH) return
        val tHover = t0 + ((hoverX - marginLeft).toDouble() / plotW) * (t1 - t0)
        val readings = readingsAt(tHover)

        // 十字线
        val crossColor = MonitorUiTokens.crosshairColor(dark)
        val dash = MonitorUiTokens.scaleFloat(4f)
        g2.color = crossColor
        g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 0f, floatArrayOf(dash, dash), 0f)
        g2.drawLine(hoverX, marginTop, hoverX, marginTop + plotH)
        g2.drawLine(marginLeft, hoverY, marginLeft + plotW, hoverY)

        // 各通道取样点高亮圆点
        val dotR = JBUI.scale(3)
        val dotD = dotR * 2
        g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1f))
        for (variable in visibleVars) {
            val valF = readings[variable.channelId]?.atHover ?: continue
            val sy = yOf(valF.toDouble())
            if (sy >= marginTop && sy <= marginTop + plotH) {
                g2.color = MonitorUiTokens.channelColor(variable, dark)
                g2.fillOval(hoverX - dotR, sy.toInt() - dotR, dotD, dotD)
                g2.color = MonitorUiTokens.cursorDotHalo(dark)
                g2.drawOval(hoverX - dotR, sy.toInt() - dotR, dotD, dotD)
            }
        }

        // 浮动数值 HUD 卡片（支持测距 dt、频率与各通道 dV）
        drawHoverTipCard(g2, tHover, plotW, plotH, dark, visibleVars, readings)
    }

    private fun truncateToWidth(text: String, fm: FontMetrics, maxW: Int): String {
        if (maxW <= 0 || fm.stringWidth(text) <= maxW) return text
        val ellipsis = "..."
        val ellipsisW = fm.stringWidth(ellipsis)
        if (ellipsisW >= maxW) return ""
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (fm.stringWidth(text.substring(0, mid)) + ellipsisW <= maxW) lo = mid else hi = mid - 1
        }
        return text.substring(0, lo) + ellipsis
    }

    private fun drawHoverTipCard(
        g2: Graphics2D,
        tHover: Double,
        plotW: Int,
        plotH: Int,
        dark: Boolean,
        visibleVars: List<ScopeVariable>,
        readings: Map<Long, CursorReading>,
    ) {
        val lines = mutableListOf<TipLine>()
        val tA = pinnedCursorTimeSec

        if (tA != null) {
            val dt = tHover - tA
            val freq = if (abs(dt) > 1e-9) 1.0 / abs(dt) else 0.0
            lines.add(TipLine("Cursor A: ${formatPosition(tA)}", MonitorUiTokens.hudCursorAText(dark)))
            lines.add(TipLine("Cursor B: ${formatPosition(tHover)}", MonitorUiTokens.hudCursorBText(dark)))
            val distance = if (variableXAxis != null) "dX = ${formatDelta(dt)}"
                else String.format(Locale.ROOT, "dt = %+.4fs  (f = %.1f Hz)", dt, freq)
            lines.add(TipLine(distance, MonitorUiTokens.hudDeltaText(dark)))
            for (v in visibleVars) {
                val (valB, valA) = readings[v.channelId] ?: continue
                val color = MonitorUiTokens.channelColor(v, dark)
                val valStr = if (valB != null) formatValue(valB) else "-"
                val deltaStr = if (valA != null && valB != null) String.format(Locale.ROOT, " [d%+.4f]", valB - valA) else ""
                lines.add(TipLine("${v.name}: $valStr$deltaStr", color))
            }
        } else {
            val name = variableXAxis?.channel?.name ?: "t"
            lines.add(TipLine("$name = ${formatPosition(tHover)}", MonitorUiTokens.hudPrimaryText(dark)))
            for (v in visibleVars) {
                val valB = (readings[v.channelId] ?: continue).atHover
                val color = MonitorUiTokens.channelColor(v, dark)
                val valStr = if (valB != null) formatValue(valB) else "-"
                lines.add(TipLine("${v.name}: $valStr", color))
            }
        }

        g2.font = labelFont(Font.PLAIN, 11f)
        val fm = g2.fontMetrics
        val padX = JBUI.scale(10)
        val padY = JBUI.scale(6)
        val maxAllowedW = max(JBUI.scale(120), min(JBUI.scale(380), plotW - JBUI.scale(12)))
        val rawMaxLineW = lines.maxOfOrNull { fm.stringWidth(it.text) } ?: JBUI.scale(100)
        val boxW = min(rawMaxLineW + padX * 2, maxAllowedW)
        val maxTextW = max(1, boxW - padX * 2)
        val lineH = fm.height + JBUI.scale(3)
        val boxH = padY * 2 + lines.size * lineH

        val offset = JBUI.scale(16)
        var tipX = hoverX + offset
        var tipY = hoverY + offset
        if (tipX + boxW > marginLeft + plotW) tipX = hoverX - boxW - offset
        if (tipY + boxH > marginTop + plotH) tipY = hoverY - boxH - offset
        val edgePad = JBUI.scale(6)
        val minTipX = marginLeft + edgePad
        val maxTipX = max(minTipX, marginLeft + plotW - boxW - edgePad)
        val minTipY = marginTop + edgePad
        val maxTipY = max(minTipY, marginTop + plotH - boxH - edgePad)
        tipX = tipX.coerceIn(minTipX, maxTipX)
        tipY = tipY.coerceIn(minTipY, maxTipY)

        // 自动避让“返回实时”交互按钮，避免遮挡可点击按钮
        returnToLiveBounds?.let { liveRect ->
            val tipRect = Rectangle(tipX, tipY, boxW, boxH)
            if (tipRect.intersects(liveRect)) {
                val belowY = liveRect.y + liveRect.height + JBUI.scale(6)
                if (belowY + boxH <= marginTop + plotH - edgePad) {
                    tipY = belowY
                } else {
                    val leftX = liveRect.x - boxW - JBUI.scale(8)
                    if (leftX >= minTipX) tipX = leftX
                }
            }
        }

        val arc = JBUI.scale(8)
        g2.color = MonitorUiTokens.hudBackground(dark)
        g2.fillRoundRect(tipX, tipY, boxW, boxH, arc, arc)
        g2.color = MonitorUiTokens.hudBorder(dark)
        g2.stroke = BasicStroke(1f)
        g2.drawRoundRect(tipX, tipY, boxW, boxH, arc, arc)

        var y = tipY + padY + fm.ascent
        for (l in lines) {
            g2.color = l.color
            g2.drawString(truncateToWidth(l.text, fm, maxTextW), tipX + padX, y)
            y += lineH
        }
    }

    private data class TipLine(val text: String, val color: Color)

    private fun drawLegend(g2: Graphics2D, visibleVars: List<ScopeVariable>, dark: Boolean) {
        var idx = 0
        g2.font = labelFont(Font.BOLD, 10f)
        val fm = g2.fontMetrics
        val chipH = fm.height + JBUI.scale(5)
        val stepY = chipH + JBUI.scale(3)
        val dotSize = JBUI.scale(8)
        for (variable in visibleVars) {
            val series = data[variable.channelId] ?: continue
            val lastValid = series.asReversed().firstOrNull { it.value.isFinite() }?.value
            val color = MonitorUiTokens.channelColor(variable, dark)
            val text = "${variable.name}: " + (if (lastValid != null) formatValue(lastValid) else "-")
            val chipW = max(JBUI.scale(90), fm.stringWidth(text) + JBUI.scale(24))
            val rectX = marginLeft + JBUI.scale(12)
            val rectY = marginTop + JBUI.scale(10) + idx * stepY
            g2.color = MonitorUiTokens.pillBackground(dark)
            g2.fillRoundRect(rectX, rectY, chipW, chipH, JBUI.scale(4), JBUI.scale(4))
            g2.color = color
            g2.fillOval(rectX + JBUI.scale(6), rectY + (chipH - dotSize) / 2, dotSize, dotSize)
            g2.drawString(text, rectX + JBUI.scale(18), rectY + (chipH - fm.height) / 2 + fm.ascent)
            idx++
        }
    }

    private fun drawStatusPill(g2: Graphics2D, dark: Boolean, textColor: Color, plotW: Int) {
        if (plotW < JBUI.scale(130)) return
        val compact = plotW < JBUI.scale(300)
        val status = buildList {
            if (isPaused) add(if (compact) "PAUSED" else "PAUSED (已暂停)")
            add(if (followLatest) (if (compact) "Follow" else "Follow Latest") else (if (compact) "History" else "Manual Pan (History)"))
            add(if (autoRange) (if (compact) "Auto" else "Auto Range") else (if (compact) "Zoom(Y)" else "Manual Zoom (Y)"))
            if (currentRateHz > 0) add(String.format(Locale.ROOT, if (compact) "%.0fHz" else "%.1f Hz", currentRateHz))
        }.joinToString(" | ")

        g2.font = labelFont(if (isPaused) Font.BOLD else Font.PLAIN, 10f)
        val fm = g2.fontMetrics
        val padH = JBUI.scale(16)
        val pillW = fm.stringWidth(status) + padH
        val pillH = fm.height + JBUI.scale(6)
        val pillX = max(marginLeft, marginLeft + plotW - pillW)
        val pillY = marginTop - JBUI.scale(2)
        g2.color = MonitorUiTokens.pillBackground(dark)
        g2.fillRoundRect(pillX, pillY, pillW, pillH, JBUI.scale(6), JBUI.scale(6))
        g2.color = if (isPaused) MonitorUiTokens.pillPausedText(dark) else MonitorUiTokens.pillBorder(dark)
        g2.stroke = BasicStroke(1f)
        g2.drawRoundRect(pillX, pillY, pillW, pillH, JBUI.scale(6), JBUI.scale(6))
        g2.color = when {
            isPaused -> MonitorUiTokens.pillPausedText(dark)
            !followLatest || !autoRange -> MonitorUiTokens.pillWarningText(dark)
            else -> textColor
        }
        g2.drawString(status, pillX + padH / 2, pillY + (pillH - fm.height) / 2 + fm.ascent)
    }

    /** 绘制醒目的“返回实时”快捷操作按钮（仅在历史查看模式下出现）。 */
    private fun drawReturnToLiveButton(g2: Graphics2D, dark: Boolean, plotW: Int) {
        if (followLatest) {
            returnToLiveBounds = null
            return
        }
        g2.font = labelFont(Font.BOLD, 10f)
        val fm = g2.fontMetrics
        val text = "Live (返回实时)"
        val arrowW = JBUI.scale(10)
        val gap = JBUI.scale(5)
        val padH = JBUI.scale(16)
        val btnW = max(JBUI.scale(116), arrowW + gap + fm.stringWidth(text) + padH)
        val btnH = fm.height + JBUI.scale(8)
        val btnX = max(marginLeft, marginLeft + plotW - btnW)
        val btnY = marginTop + fm.height + JBUI.scale(10)
        val rect = Rectangle(btnX, btnY, btnW, btnH)
        returnToLiveBounds = rect

        val hovered = hoverX in btnX..(btnX + btnW) && hoverY in btnY..(btnY + btnH)
        val arc = JBUI.scale(6)
        g2.color = MonitorUiTokens.liveButtonFill(dark, hovered)
        g2.fillRoundRect(btnX, btnY, btnW, btnH, arc, arc)
        g2.color = MonitorUiTokens.liveButtonBorder(dark)
        g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1.2f))
        g2.drawRoundRect(btnX, btnY, btnW, btnH, arc, arc)

        val fg = MonitorUiTokens.liveButtonText(dark, hovered)
        g2.color = fg
        val contentW = arrowW + gap + fm.stringWidth(text)
        val startX = btnX + (btnW - contentW) / 2
        val midY = btnY + btnH / 2
        val head = JBUI.scale(3)
        g2.stroke = BasicStroke(MonitorUiTokens.scaleFloat(1.4f), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g2.drawLine(startX + arrowW, midY, startX + JBUI.scale(1), midY)
        g2.drawLine(startX + JBUI.scale(1) + head, midY - head, startX + JBUI.scale(1), midY)
        g2.drawLine(startX + JBUI.scale(1) + head, midY + head, startX + JBUI.scale(1), midY)
        g2.drawString(text, startX + arrowW + gap, btnY + (btnH - fm.height) / 2 + fm.ascent)
    }

    private fun drawEmptyState(g2: Graphics2D, dark: Boolean, textColor: Color, plotW: Int, plotH: Int) {
        val cx = marginLeft + plotW / 2
        val cy = marginTop + plotH / 2
        val title = "暂无采样数据 / No Scope Data"
        g2.color = textColor
        g2.font = labelFont(Font.BOLD, 14f)
        val titleFm = g2.fontMetrics
        g2.drawString(title, cx - titleFm.stringWidth(title) / 2, cy - titleFm.descent - JBUI.scale(4))
        g2.font = labelFont(Font.PLAIN, 11f)
        val hintFm = g2.fontMetrics
        val hintLines = if (plotW < JBUI.scale(460)) {
            listOf(
                "点击顶部 + 添加通道，或编辑器右键变量 → 添加到示波器",
                "然后点击工具栏「开始」按钮开始采样（底部栏管理已添通道）",
            )
        } else {
            listOf("点击顶部 + 添加通道（或编辑器右键变量 → 添加到示波器），然后点击工具栏「开始」按钮")
        }
        g2.color = MonitorUiTokens.emptyHintText(dark)
        val lineGap = hintFm.height + JBUI.scale(3)
        var y = cy + hintFm.ascent + JBUI.scale(4)
        for (line in hintLines) {
            g2.drawString(line, cx - hintFm.stringWidth(line) / 2, y)
            y += lineGap
        }
    }

    private fun buildHoverState(x: Int, y: Int): HoverState? {
        val plotW = plotW()
        if (plotW <= 0 || x !in marginLeft..(marginLeft + plotW)) return null
        val (t0, t1) = timeRange()
        val tHover = t0 + ((x - marginLeft).toDouble() / plotW) * (t1 - t0)

        val timeText = formatPosition(tHover)
        val deltaText = formatDelta(tHover - t0)

        val values = mutableListOf<Pair<String, Float>>()
        val deltas = mutableListOf<Pair<String, Float>>()
        val tA = pinnedCursorTimeSec
        val readings = readingsAt(tHover)

        for (v in variables.filter { it.visible }) {
            val reading = readings[v.channelId] ?: continue
            val valB = reading.atHover ?: Float.NaN
            values.add(v.name to valB)
            val valA = reading.atPin
            if (valA != null && !valB.isNaN()) {
                deltas.add(v.name to (valB - valA))
            }
        }

        val cursorAMeasuring = tA != null
        val cursorATimeText = if (tA != null) formatPosition(tA) else ""
        val deltaSecText = if (tA != null) formatDelta(tHover - tA) else ""
        val freqText = if (variableXAxis == null && tA != null && abs(tHover - tA) > 1e-9)
            String.format(Locale.ROOT, "%.1f Hz", 1.0 / abs(tHover - tA)) else ""

        return HoverState(
            timeText = timeText,
            deltaText = deltaText,
            values = values,
            cursorAMeasuring = cursorAMeasuring,
            cursorATimeText = cursorATimeText,
            deltaSecText = deltaSecText,
            freqText = freqText,
            deltas = deltas,
        )
    }

    private fun plotW(): Int = width - marginLeft - marginRight
    private fun plotH(): Int = height - marginTop - marginBottom

    private fun drawRightAligned(g2: Graphics2D, text: String, rightX: Int, baselineY: Int) {
        val fm = g2.fontMetrics
        val w = fm.stringWidth(text)
        g2.drawString(text, rightX - w, baselineY + fm.ascent / 2 - JBUI.scale(1))
    }

    private fun drawCentered(g2: Graphics2D, text: String, centerX: Int, baselineY: Int) {
        val w = g2.fontMetrics.stringWidth(text)
        g2.drawString(text, centerX - w / 2, baselineY)
    }

    companion object {
        /** 格式化示波器样本数值（保留 4 位小数；极值或极小数切换科学计数法）。 */
        fun formatValue(value: Float): String {
            if (value == 0f) return "0"
            val a = abs(value)
            return when {
                a >= 1e6f || a < 1e-4f -> String.format(Locale.ROOT, "%.4e", value)
                a >= 1000f -> String.format(Locale.ROOT, "%.0f", value)
                else -> String.format(Locale.ROOT, "%.4f", value)
            }
        }

        /** 示波器 1-2-5 规范进位量程步进函数。 */
        fun niceUnit(raw: Double): Double {
            if (raw <= 0.0 || raw.isNaN() || raw.isInfinite()) return 1.0
            val exponent = floor(log10(raw))
            val fraction = raw / 10.0.pow(exponent)
            val niceFraction = when {
                fraction <= 1.0 + 1e-9 -> 1.0
                fraction <= 2.0 + 1e-9 -> 2.0
                fraction <= 5.0 + 1e-9 -> 5.0
                else -> 10.0
            }
            return niceFraction * 10.0.pow(exponent)
        }
    }
}
