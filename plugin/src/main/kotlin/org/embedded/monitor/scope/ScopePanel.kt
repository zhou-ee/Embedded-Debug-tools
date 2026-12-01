package org.embedded.monitor.scope

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColorChooserService
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.ScopeFrameState
import org.embedded.monitor.core.ScopePalette
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ScopeWaveformPanel
import org.embedded.monitor.core.ScopeXAxis
import org.embedded.monitor.core.SCOPE_LANE_COUNT
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.mcp.ScopeMcpData
import org.embedded.monitor.mcp.ScopeMcpRange
import org.embedded.monitor.mcp.EmbeddedMonitorMcpAccess
import org.embedded.monitor.mcp.ScopeDiagnostics
import org.embedded.monitor.settings.EmbeddedMonitorSettings
import org.embedded.monitor.settings.ScopeFrequencyField
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.DefaultCellEditor
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JToggleButton
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellRenderer
import kotlin.math.abs

class ScopeToolWindowFactory : ToolWindowFactory {
    override fun shouldBeAvailable(project: Project): Boolean = true

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.stripeTitle = "示波器"
        val panel = ScopePanel(project)
        val content = com.intellij.ui.content.ContentFactory.getInstance().createContent(panel, null, false)
        Disposer.register(content, panel)
        toolWindow.contentManager.addContent(content)
    }
}

/**
 * 示波器面板：
 * - 紧凑高信息密度布局，适合 1/4 屏幕空间；
 * - 顶部：极简操作工具栏（开始/停止/暂停/清空/跟随/自动量程/采样率/到达率/导出 CSV）；
 * - 主体：占绝大部分面积的示波器波形画布（ScopeWaveformPanel）；
 * - 底部：正下方极简通道芯片/标签栏（Channel Chips），支持单击显隐、点击×去除、右击改颜色/改格式/调节Y轴/查地址。
 */
class ScopePanel(private val project: Project) : JBPanel<ScopePanel>(BorderLayout()), Disposable {

    private val service = AgentService.getInstance(project)
    private val settings get() = EmbeddedMonitorSettings.getInstance(project)

    // 顶部控制条（极简紧凑图标化，适配 1/4 屏幕空间）
    private val scopeFrequency = ScopeFrequencyField()
    private val followButton = JToggleButton("", true)
    private val autoRangeButton = JToggleButton("", true)
    private val gridButton = JToggleButton("", true)
    private val pauseButton = JToggleButton("")
    private val startButton = JButton("")
    private val stopButton = JButton("")
    private val clearButton = JButton("")
    private val exportButton = JButton("")
    private val statisticsButton = JButton("统计")
    private val spectrumButton = JButton("频谱")
    private val diagnosticsButton = JButton("记录")
    private val actualRateLabel = JBLabel("0 Hz")
    private val droppedLabel = JBLabel("")

    // 主体画布
    private val waveform = ScopePlotDeck()

    // 底部通道芯片栏（只占极少垂直空间，水平自适应滚动）
    private val chipsContainer = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(3))).apply {
        isOpaque = false
    }
    private val chipsScrollPane = JBScrollPane(
        chipsContainer,
        JBScrollPane.VERTICAL_SCROLLBAR_NEVER,
        JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED,
    ).apply {
        border = null
        isOpaque = false
        viewport.isOpaque = false
        preferredSize = Dimension(100, JBUI.scale(32))
        minimumSize = Dimension(50, JBUI.scale(28))
    }

    // 状态栏
    private val statusLabel = JBLabel("就绪").apply {
        font = JBFont.label().deriveFont(10.5f)
        foreground = JBColor.GRAY
    }

    // 表格模型（保留用于底层数据同步及单元测试兼容性）
    private val tableModel = ScopeChannelTableModel(
        onVariableVisibleChange = service::setScopeVariableVisible,
        onVariableFormatChange = service::setScopeVariableFormat,
    )
    private val table = JBTable(tableModel)

    /** 曲线显示策略：连线/散点/阶梯/平滑（独立前端选择，仅影响渲染） */
    /** 示波数据源：SWD 轮询 / RTT 推送 / UART（COM 口，同时供 Watch/日志） */
    private val scopeSourceCombo = JComboBox(arrayOf("SWD 轮询", "RTT 推送", "UART (COM 口)")).apply {
        preferredSize = Dimension(JBUI.scale(96), JBUI.scale(22))
        font = JBFont.label().deriveFont(10.5f)
        toolTipText = "示波数据来源：SWD 轮询（默认）/ RTT（目标机经调试通道推送）/ UART（COM 口独立通路，" +
                "承载示波与日志链路；实时变量监视不走 UART，仍需 SWD 调试态）"
        addActionListener {
            // 恢复已保存的选择或同步其他面板时，无需重发源配置。
            if (suppressSourceEvents) return@addActionListener
            val kind = when (selectedIndex) {
                1 -> "rtt"; 2 -> "uart"; else -> "swd"
            }
            service.setScopeSource(kind)
            updateUartControlsVisibility(kind)
            syncScopeFrequency(kind)
        }
    }

    /** 初始化或同步其他面板时抑制编程式选中事件。 */
    private var suppressSourceEvents = true

    /** UART 子控件可见性：源=UART 时显示串口号/波特率选择。 */
    private fun updateUartControlsVisibility(kind: String) {
        val show = kind == "uart"
        uartPortCombo.isVisible = show
        uartBaudCombo.isVisible = show
        uartPortLabel.isVisible = show
        revalidate(); repaint()
    }
    /** UART 串口号：下拉列出系统串口，亦可手输（agent 经注册表枚举） */
    private val uartPortCombo = JComboBox<String>().apply {
        isEditable = true
        preferredSize = Dimension(JBUI.scale(88), JBUI.scale(22))
        font = JBFont.label().deriveFont(10.5f)
        toolTipText = "UART 串口号（可手输；下拉枚举系统串口）"
        isVisible = false
        addItemListener {
            if (it.stateChange == java.awt.event.ItemEvent.SELECTED) applyUartPortBaud()
        }
    }
    private val uartPortLabel = JBLabel("串口").apply {
        font = JBFont.label().deriveFont(10.5f); foreground = JBColor.GRAY
        isVisible = false
    }
    private val uartBaudCombo = JComboBox(arrayOf("921600", "460800", "230400", "115200")).apply {
        isEditable = true
        preferredSize = Dimension(JBUI.scale(80), JBUI.scale(22))
        font = JBFont.label().deriveFont(10.5f)
        toolTipText = "UART 波特率（下位机固件匹配）"
        isVisible = false
        addItemListener {
            if (it.stateChange == java.awt.event.ItemEvent.SELECTED) applyUartPortBaud()
        }
    }

    /** true = UART 控件初始化/后台枚举期间（编程式选中同样触发
     *  ItemListener——不抑制会把保存的非默认波特率覆盖回 921600，
     *  并把空串口配置写死成 COM5，丢失自动枚举语义） */
    private var suppressUartEvents = true

    /** 应用端口/波特率：持久化 + 源为 UART 时重发（驱动重开串口）。 */
    private fun applyUartPortBaud() {
        if (suppressUartEvents) return
        val port = (uartPortCombo.selectedItem as? String)?.trim().orEmpty()
        val baud = (uartBaudCombo.selectedItem as? String)?.toIntOrNull() ?: 921600
        if (port.isEmpty()) return
        runCatching {
            settings.setScopeSerialPort(port)
            settings.setScopeSerialBaud(baud)
        }
        if (settings.scopeSource == "uart") {
            service.setScopeSource("uart")
        }
    }

    private val displayModeCombo = JComboBox(arrayOf("连线", "散点", "阶梯", "平滑")).apply {
        preferredSize = Dimension(JBUI.scale(72), JBUI.scale(22))
        font = JBFont.label().deriveFont(10.5f)
        toolTipText = "曲线显示策略：连线（缺样维持）/ 散点 / 阶梯 / 平滑"
    }
    private val plotLayoutCombo = JComboBox(arrayOf("叠加", "分区")).apply {
        toolTipText = "分区共用横轴和游标，每区独立设置 Y 轴。在通道菜单中分配分区。"
        accessibleContext.accessibleName = "示波器布局"
    }
    private val timeAxisCombo = JComboBox(arrayOf("主机时间")).apply {
        preferredSize = Dimension(JBUI.scale(110), JBUI.scale(22))
        font = JBFont.label().deriveFont(10.5f)
        toolTipText = "选择横轴来源：主机时间或变量原值。无符号整数按位宽展开回绕。"
        accessibleContext.accessibleName = "横轴来源"
    }
    /** 时间轴变量下拉的项签名（地址集合变化才重建，避免 250ms 重建闪烁） */
    private var timeAxisChannels: List<Pair<Long, String>> = emptyList()
    private var timeAxisSelecting = false

    private val refreshTimer = Timer(50) { refreshWaveform() }
    private val metricsTimer = Timer(500) { refreshMetrics() }
    private val tableTimer = Timer(250) { refreshTable() }

    init {
        border = BorderFactory.createEmptyBorder(2, 2, 2, 2)
        scopeSourceCombo.selectedIndex = when (settings.scopeSource) {
            "rtt" -> 1; "uart" -> 2; else -> 0
        }
        // 恢复控件选中值期间抑制 UART 监听（编程式选中触发 SELECTED）
        uartPortCombo.selectedItem = settings.scopeSerialPort.ifEmpty { "COM5" }
        uartBaudCombo.selectedItem = settings.scopeSerialBaud.toString()
        updateUartControlsVisibility(settings.scopeSource)
        suppressSourceEvents = false
        suppressUartEvents = false
        // 面板间同步：另一面板切换源时更新本下拉（避免双向监听回环）
        service.addScopeSourceListener(this) { kind ->
            val idx = when (kind) { "rtt" -> 1; "uart" -> 2; else -> 0 }
            if (scopeSourceCombo.selectedIndex != idx) {
                suppressSourceEvents = true
                scopeSourceCombo.selectedIndex = idx
                suppressSourceEvents = false
            }
            updateUartControlsVisibility(kind)
            syncScopeFrequency(kind)
        }
        // 枚举系统串口（后台请求 agent，不阻塞 EDT）
        com.intellij.util.ui.update.UiNotifyConnector.doWhenFirstShown(uartPortCombo) {
            ApplicationManager.getApplication().executeOnPooledThread {
                val ports = service.listUartPorts()
                if (ports.isNotEmpty()) {
                    javax.swing.SwingUtilities.invokeLater {
                        // 枚举重建条目同样触发 SELECTED 监听：抑制期间只改
                        // UI，不持久化、不触发换源/重开串口
                        suppressUartEvents = true
                        val current = uartPortCombo.selectedItem as? String
                        uartPortCombo.removeAllItems()
                        ports.forEach { uartPortCombo.addItem(it) }
                        current?.let { uartPortCombo.selectedItem = it }
                        suppressUartEvents = false
                    }
                }
            }
        }
        syncScopeFrequency(settings.scopeSource)

        add(buildControls(), BorderLayout.NORTH)
        add(waveform, BorderLayout.CENTER)
        add(buildBottomBar(), BorderLayout.SOUTH)

        waveform.onCursorChange = { hover ->
            tableModel.setCursorValues(if (hover == null) emptyMap() else hover.values.toMap())
        }
        waveform.onFollowChange = { follow ->
            followButton.isSelected = follow
        }
        waveform.onAutoRangeChange = { auto ->
            autoRangeButton.isSelected = auto
        }
        waveform.onRequestSetTimePerDiv = { promptSetTimePerDiv() }
        waveform.onRequestSetValuePerDiv = { promptSetValuePerDiv() }
        waveform.onRequestClearData = {
            service.clearScopeData()
            waveform.clear()
            actualRateLabel.text = "0 Hz"
            droppedLabel.text = ""
        }
        waveform.onRequestExportCsv = { exportCsv() }

        // 支持水平鼠标滚轮平滑滚动通道栏
        chipsScrollPane.addMouseWheelListener { e: MouseWheelEvent ->
            if (e.scrollType == MouseWheelEvent.WHEEL_UNIT_SCROLL) {
                val hbar = chipsScrollPane.horizontalScrollBar
                if (hbar != null && hbar.isVisible) {
                    hbar.value += e.unitsToScroll * JBUI.scale(12)
                    e.consume()
                }
            }
        }

        // 按钮动作绑定
        startButton.addActionListener { startSampling() }
        stopButton.addActionListener { service.disconnectEngine() }
        pauseButton.addActionListener {
            waveform.setPaused(pauseButton.isSelected)
            service.isScopePaused = pauseButton.isSelected
            pauseButton.icon = if (pauseButton.isSelected) AllIcons.Actions.Resume else AllIcons.Actions.Pause
            pauseButton.toolTipText = if (pauseButton.isSelected) "继续采样更新" else "暂停采样更新"
        }
        clearButton.addActionListener {
            service.clearScopeData()
            waveform.clear()
            actualRateLabel.text = "0 Hz"
            droppedLabel.text = ""
        }
        followButton.addActionListener { waveform.setFollowLatest(followButton.isSelected) }
        autoRangeButton.addActionListener { waveform.setAutoRange(autoRangeButton.isSelected) }
        gridButton.addActionListener { waveform.setGrid(gridButton.isSelected) }
        exportButton.addActionListener { exportCsv() }
        statisticsButton.addActionListener { showStatistics() }
        spectrumButton.addActionListener { showSpectrum() }
        diagnosticsButton.addActionListener { showDiagnosticActions() }
        displayModeCombo.addActionListener {
            waveform.setDisplayMode(when (displayModeCombo.selectedIndex) {
                1 -> ScopeWaveformPanel.DisplayMode.SCATTER
                2 -> ScopeWaveformPanel.DisplayMode.STEP
                3 -> ScopeWaveformPanel.DisplayMode.SMOOTH
                else -> ScopeWaveformPanel.DisplayMode.LINE
            })
        }
        plotLayoutCombo.selectedIndex = if (settings.state.scopeSplitDisplay) 1 else 0
        waveform.setSplitDisplay(settings.state.scopeSplitDisplay)
        plotLayoutCombo.addActionListener {
            val split = plotLayoutCombo.selectedIndex == 1
            settings.update { it.scopeSplitDisplay = split }
            waveform.setSplitDisplay(split)
            refreshChannelChips()
        }
        timeAxisCombo.addActionListener {
            if (timeAxisSelecting) return@addActionListener
            applyTimeAxisSelection()
        }

        scopeFrequency.addRateChangeListener { rate ->
            service.setScopeFreq(rate)
            syncScopeFrequency(settings.scopeSource)
        }

        stopButton.isEnabled = false
        refreshTimer.start()
        metricsTimer.start()
        tableTimer.start()
        refreshChannelChips()
        refreshTimeAxisItems()
    }

    private fun syncScopeFrequency(kind: String) {
        scopeFrequency.showRate(kind, settings.scopeFrequency(kind))
    }

    private fun buildControls(): JBPanel<JBPanel<*>> {
        // 两行布局：第一行主操作/状态，第二行显示策略与时间轴（一行摆不下）
        val root = JBPanel<JBPanel<*>>(java.awt.BorderLayout())
        val bar = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2)))
        bar.border = BorderFactory.createEmptyBorder(1, 2, 0, 2)
        val bar2 = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(0)))
        bar2.border = BorderFactory.createEmptyBorder(0, 2, 2, 2)
        root.add(bar, java.awt.BorderLayout.NORTH)
        root.add(bar2, java.awt.BorderLayout.CENTER)

        val btnDim = Dimension(JBUI.scale(24), JBUI.scale(22))

        startButton.icon = AllIcons.Actions.Execute
        startButton.toolTipText = "开始采样"
        startButton.preferredSize = btnDim

        stopButton.icon = AllIcons.Actions.Suspend
        stopButton.toolTipText = "停止采样"
        stopButton.preferredSize = btnDim

        pauseButton.icon = AllIcons.Actions.Pause
        pauseButton.toolTipText = "暂停/继续更新"
        pauseButton.preferredSize = btnDim

        clearButton.icon = AllIcons.Actions.GC
        clearButton.toolTipText = "清空波形数据"
        clearButton.preferredSize = btnDim

        followButton.icon = AllIcons.General.ArrowRight
        followButton.toolTipText = "X 轴跟随最新数据 (Follow Latest)"
        followButton.preferredSize = btnDim

        autoRangeButton.icon = AllIcons.Actions.MoveTo2
        autoRangeButton.toolTipText = "当前波形分区的 Y 轴自动量程"
        autoRangeButton.preferredSize = btnDim

        gridButton.icon = GridIcon(JBUI.scale(14))
        gridButton.toolTipText = "显示/隐藏网格 (Grid)"
        gridButton.preferredSize = btnDim

        scopeFrequency.preferredSize = Dimension(JBUI.scale(85), JBUI.scale(22))
        scopeFrequency.minimumSize = Dimension(JBUI.scale(75), JBUI.scale(22))

        exportButton.icon = AllIcons.ToolbarDecorator.Export
        exportButton.toolTipText = "导出 CSV"
        exportButton.preferredSize = btnDim
        statisticsButton.toolTipText = "查看最近 2 秒的通道统计与保峰预览"
        statisticsButton.accessibleContext.accessibleName = "示波统计与预览"
        spectrumButton.toolTipText = "对可见通道的原始采样执行 FFT"
        spectrumButton.accessibleContext.accessibleName = "FFT 频谱分析"
        diagnosticsButton.toolTipText = "保存、打开或对比本地诊断记录"
        diagnosticsButton.accessibleContext.accessibleName = "示波诊断记录"

        actualRateLabel.font = JBFont.label().deriveFont(10.5f)
        droppedLabel.font = JBFont.label().deriveFont(10.5f)

        bar.add(startButton)
        bar.add(stopButton)
        bar.add(pauseButton)
        bar.add(clearButton)
        bar.add(separator())
        bar.add(followButton)
        bar.add(autoRangeButton)
        bar.add(gridButton)
        bar.add(separator())
        bar.add(scopeFrequency)
        bar.add(JBLabel("Hz").apply { font = JBFont.label().deriveFont(10.5f); foreground = JBColor.GRAY })
        bar.add(separator())
        bar.add(actualRateLabel)
        bar.add(droppedLabel)
        bar.add(separator())
        bar.add(separator())
        bar.add(exportButton)
        bar.add(statisticsButton)
        bar.add(spectrumButton)
        bar.add(diagnosticsButton)

        bar2.add(JBLabel("数据源").apply { font = JBFont.label().deriveFont(10.5f); foreground = JBColor.GRAY })
        bar2.add(scopeSourceCombo)
        bar2.add(uartPortLabel)
        bar2.add(uartPortCombo)
        bar2.add(uartBaudCombo)
        bar2.add(JBLabel("显示").apply { font = JBFont.label().deriveFont(10.5f); foreground = JBColor.GRAY })
        bar2.add(displayModeCombo)
        bar2.add(plotLayoutCombo)
        bar2.add(JBLabel("横轴").apply { font = JBFont.label().deriveFont(10.5f); foreground = JBColor.GRAY })
        bar2.add(timeAxisCombo)

        return root
    }

    private fun separator(): javax.swing.JSeparator =
        javax.swing.JSeparator(javax.swing.SwingConstants.VERTICAL).apply {
            preferredSize = Dimension(JBUI.scale(2), JBUI.scale(16))
            foreground = com.intellij.util.ui.JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()
        }

    private fun buildBottomBar(): JComponent {
        val bar = JPanel(BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, JBColor.border()),
                BorderFactory.createEmptyBorder(1, 4, 2, 4),
            )
            background = JBColor.PanelBackground
        }
        bar.add(chipsScrollPane, BorderLayout.CENTER)
        bar.add(statusLabel, BorderLayout.SOUTH)
        return bar
    }

    /** 刷新底部通道芯片栏。 */
    private fun refreshChannelChips() {
        val vars = service.scopeVariables.toList()
        val lastValues = service.scopeLastValues()
        val existing = chipsContainer.components.filterIsInstance<ChannelChipPanel>()
            .associateBy { it.variable.channelId }
        val desired = mutableListOf<Component>()
        if (vars.isEmpty()) {
            val empty = chipsContainer.components.filterIsInstance<JBLabel>().firstOrNull()
                ?: JBLabel("暂无通道 · 点击 [+] 添加").apply {
                    foreground = JBColor.GRAY
                    font = JBFont.label().deriveFont(11f)
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    addMouseListener(object : MouseAdapter() {
                        override fun mousePressed(e: MouseEvent) {
                            if (e.button == MouseEvent.BUTTON1) promptAddChannel()
                        }
                    })
                }
            desired.add(empty)
        }
        for (channel in vars) {
            val last = lastValues[channel.channelId]
            val chip = existing[channel.channelId] ?: ChannelChipPanel(channel, last)
            chip.variable = channel
            chip.lastValue = last
            chip.updateTooltip()
            chip.repaint()
            desired.add(chip)
        }
        desired.add(chipsContainer.components.filterIsInstance<AddChannelChip>().firstOrNull() ?: AddChannelChip())
        if (chipsContainer.components.toList() != desired) {
            chipsContainer.components.filterNot { it in desired }.forEach { chipsContainer.remove(it) }
            desired.forEachIndexed { index, component ->
                if (component.parent !== chipsContainer) chipsContainer.add(component, index)
                else if (chipsContainer.getComponentZOrder(component) != index) chipsContainer.setComponentZOrder(component, index)
            }
            chipsContainer.revalidate()
            chipsContainer.repaint()
        }
    }

    /** 单个通道标签/芯片（Channel Chip）。 */
    private inner class ChannelChipPanel(
        var variable: ScopeVariable,
        var lastValue: Float?,
    ) : JPanel() {
        private var isHovered = false
        private var isCloseHovered = false

        init {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            updateTooltip()

            val mouseListener = object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    isHovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    isHovered = false
                    isCloseHovered = false
                    repaint()
                }

                override fun mouseMoved(e: MouseEvent) {
                    val closeBoxX = width - JBUI.scale(18)
                    val inClose = e.x >= closeBoxX
                    if (isCloseHovered != inClose) {
                        isCloseHovered = inClose
                        repaint()
                    }
                }

                override fun mousePressed(e: MouseEvent) {
                    handleMouse(e)
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (e.isPopupTrigger) {
                        showChannelContextMenu(variable, e)
                    }
                }

                private fun handleMouse(e: MouseEvent) {
                    if (e.isPopupTrigger || e.button == MouseEvent.BUTTON3) {
                        showChannelContextMenu(variable, e)
                        return
                    }
                    if (e.button == MouseEvent.BUTTON1) {
                        val closeBoxX = width - JBUI.scale(18)
                        if (e.x >= closeBoxX) {
                            // 点击右侧小 × 移除该变量
                            service.removeScopeVariable(variable.channelId)
                            refreshChannelChips()
                        } else if (variable.channelId != service.scopeXAxisChannelId) {
                            // 点击变量标签快速切换显示/隐藏
                            val newVal = !variable.visible
                            service.setScopeVariableVisible(variable.channelId, newVal)
                            variable.visible = newVal
                            waveform.repaint()
                            updateTooltip()
                            repaint()
                        }
                    }
                }
            }
            addMouseListener(mouseListener)
            addMouseMotionListener(mouseListener)
        }

        fun updateTooltip() {
            val valStr = lastValue?.let { formatValue(it) } ?: "-"
            val isXAxis = variable.channelId == service.scopeXAxisChannelId
            val visStr = when {
                isXAxis -> "横轴"
                else -> listOfNotNull(
                    "分区 ${variable.displayLane}".takeIf { settings.state.scopeSplitDisplay },
                    if (variable.visible) "已显示" else "已隐藏",
                ).joinToString(" · ")
            }
            val addrStr = if (variable.resolved && !service.watchBindingsSuspended)
                String.format(Locale.ROOT, "0x%08X", variable.address) else "待定位"
            toolTipText = "<html><b>${variable.name}</b> ($visStr)<br/>" +
                "地址: $addrStr (${variable.size}B, ${variable.format})<br/>" +
                (variable.bindingIssue?.let { "$it<br/>" } ?: "") +
                "末值: $valStr<br/>" +
                "<hr/>" +
                (if (isXAxis) "" else "• 左键单击：切换显示/隐藏<br/>") +
                "• 右击：分配分区 / 更改颜色 / 调节 Y 轴 / 数据格式<br/>" +
                "• 点击右侧 ×：移除该通道</html>"
        }

        override fun getPreferredSize(): Dimension {
            val fm = getFontMetrics(JBFont.label().deriveFont(11f))
            val text = buildText()
            val textW = fm.stringWidth(text).coerceAtMost(JBUI.scale(160))
            val w = JBUI.scale(7 + 8 + 6 + 18) + textW
            val h = JBUI.scale(22)
            return Dimension(w, h)
        }

        private fun buildText(): String {
            if (variable.channelId == service.scopeXAxisChannelId) return "X · ${variable.name}"
            val valStr = lastValue?.let { ": " + formatValue(it) } ?: ""
            val lane = if (settings.state.scopeSplitDisplay) "${variable.displayLane} · " else ""
            return "$lane${variable.name}$valStr"
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

                val w = width
                val h = height
                val arc = JBUI.scale(12)
                val isDark = !JBColor.isBright()
                val color = ScopePalette.colorForVar(variable)

                // 背景
                val bg = when {
                    !variable.visible -> if (isDark) Color(0x23, 0x25, 0x28, 140) else Color(0xf0, 0xf2, 0xf5, 140)
                    isHovered -> if (isDark) Color(0x38, 0x3d, 0x45) else Color(0xe2, 0xe7, 0xf0)
                    else -> if (isDark) Color(0x2d, 0x31, 0x38) else Color(0xec, 0xf0, 0xf6)
                }
                g2.color = bg
                g2.fillRoundRect(0, 0, w, h, arc, arc)

                // 边框（隐藏时虚线灰显，悬停时高亮通道色）
                val borderColor = when {
                    isHovered -> color
                    !variable.visible -> if (isDark) Color(0x3a, 0x3f, 0x47) else Color(0xd8, 0xde, 0xe6)
                    else -> if (isDark) Color(0x45, 0x4b, 0x55) else Color(0xc8, 0xd0, 0xdc)
                }
                g2.color = borderColor
                if (!variable.visible) {
                    val dashed = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(3f, 2f), 0f)
                    g2.stroke = dashed
                } else {
                    g2.stroke = BasicStroke(1.2f)
                }
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc)

                // 1. 颜色指示点 (Dot)
                val dotSize = JBUI.scale(8)
                val dotX = JBUI.scale(7)
                val dotY = (h - dotSize) / 2
                if (variable.visible) {
                    g2.color = color
                    g2.fillOval(dotX, dotY, dotSize, dotSize)
                } else {
                    g2.stroke = BasicStroke(1.2f)
                    g2.color = JBColor.GRAY
                    g2.drawOval(dotX, dotY, dotSize, dotSize)
                }

                // 2. 文本 (Name + Value) 带防溢出裁切
                val closeBoxX = w - JBUI.scale(16)
                val textX = dotX + dotSize + JBUI.scale(6)
                val maxTextW = closeBoxX - textX - JBUI.scale(4)

                g2.font = JBFont.label().deriveFont(11f)
                val fm = g2.fontMetrics
                val textY = (h - fm.height) / 2 + fm.ascent
                g2.color = if (variable.visible) {
                    if (isHovered) JBColor.foreground() else JBColor(Color(0x24, 0x29, 0x2f), Color(0xdf, 0xe2, 0xe7))
                } else {
                    JBColor.GRAY
                }
                if (maxTextW > 0) {
                    val oldClip = g2.clip
                    g2.clipRect(textX, 0, maxTextW, h)
                    g2.drawString(buildText(), textX, textY)
                    g2.clip = oldClip
                }

                // 3. 右侧小 × (Close Button)
                val closeBoxY = (h - JBUI.scale(10)) / 2
                val closeSize = JBUI.scale(10)

                if (isCloseHovered) {
                    g2.color = if (isDark) Color(0x5c, 0x22, 0x22, 180) else Color(0xff, 0xdd, 0xdd)
                    g2.fillOval(closeBoxX - JBUI.scale(2), closeBoxY - JBUI.scale(1), closeSize + JBUI.scale(4), closeSize + JBUI.scale(4))
                    g2.color = JBColor.RED
                } else {
                    g2.color = if (isDark) Color(0x78, 0x82, 0x8f) else Color(0x9a, 0xa4, 0xb2)
                }

                g2.stroke = BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val cx = closeBoxX + JBUI.scale(1)
                val cy = closeBoxY + JBUI.scale(1)
                val cs = closeSize - JBUI.scale(2)
                g2.drawLine(cx, cy, cx + cs, cy + cs)
                g2.drawLine(cx + cs, cy, cx, cy + cs)

            } finally {
                g2.dispose()
            }
        }
    }

    /** "+ 添加通道" 标签芯片。 */
    private inner class AddChannelChip : JPanel() {
        private var isHovered = false

        init {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = "添加示波通道（符号名、结构体成员 a.b.c、裸地址）"
            val mouseListener = object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) { isHovered = true; repaint() }
                override fun mouseExited(e: MouseEvent) { isHovered = false; repaint() }
                override fun mousePressed(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) {
                        promptAddChannel()
                    }
                }
            }
            addMouseListener(mouseListener)
        }

        override fun getPreferredSize(): Dimension {
            val fm = getFontMetrics(font)
            val w = fm.stringWidth("+ 添加通道") + JBUI.scale(16)
            val h = JBUI.scale(22)
            return Dimension(w, h)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val w = width
                val h = height
                val arc = JBUI.scale(12)
                val isDark = !JBColor.isBright()

                if (isHovered) {
                    g2.color = if (isDark) Color(0x35, 0x3d, 0x48) else Color(0xe5, 0xec, 0xf6)
                    g2.fillRoundRect(0, 0, w, h, arc, arc)
                }

                val accentColor = JBColor(Color(0x2B, 0x73, 0xEB), Color(0x58, 0x9D, 0xF6))
                g2.color = if (isHovered) accentColor else if (isDark) Color(0x45, 0x4d, 0x58) else Color(0xc8, 0xd0, 0xdc)
                val dashed = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(3f, 2f), 0f)
                g2.stroke = dashed
                g2.drawRoundRect(0, 0, w - 1, h - 1, arc, arc)

                g2.font = JBFont.label().deriveFont(11f)
                g2.color = if (isHovered) accentColor else JBColor.GRAY
                val text = "+ 添加通道"
                val fm = g2.fontMetrics
                val textX = (w - fm.stringWidth(text)) / 2
                val textY = (h - fm.height) / 2 + fm.ascent
                g2.drawString(text, textX, textY)
            } finally {
                g2.dispose()
            }
        }
    }

    /** 通道芯片右键上下文菜单。 */
    private fun showChannelContextMenu(variable: ScopeVariable, e: MouseEvent) {
        val menu = JPopupMenu()

        // 1. 显示 / 隐藏
        val toggleText = if (variable.visible) "隐藏该通道波形" else "显示该通道波形"
        val toggleIcon = if (variable.visible) AllIcons.Actions.Show else AllIcons.Actions.CheckMulticaret
        menu.add(JMenuItem(toggleText, toggleIcon).apply {
            isEnabled = variable.channelId != service.scopeXAxisChannelId
            addActionListener {
                val newVal = !variable.visible
                service.setScopeVariableVisible(variable.channelId, newVal)
                variable.visible = newVal
                waveform.repaint()
                refreshChannelChips()
            }
        })

        menu.addSeparator()

        val laneMenu = JMenu("移动到波形分区").apply {
            isEnabled = variable.channelId != service.scopeXAxisChannelId
        }
        for (lane in 1..SCOPE_LANE_COUNT) {
            laneMenu.add(javax.swing.JRadioButtonMenuItem("分区 $lane", variable.displayLane == lane).apply {
                addActionListener {
                    service.setScopeDisplayLane(variable.channelId, lane)
                    if (plotLayoutCombo.selectedIndex != 1) plotLayoutCombo.selectedIndex = 1
                    refreshChannelChips()
                }
            })
        }
        menu.add(laneMenu)

        // 2. 更改通道颜色 (Preset + Custom Color)
        val colorMenu = JMenu("更改通道颜色").apply {
            icon = AllIcons.General.Modified
        }
        val presetNames = listOf(
            "天蓝 (Blue)", "浅绿 (Green)", "珊瑚红 (Red)", "金黄 (Yellow)",
            "亮紫 (Purple)", "青色 (Cyan)", "霓虹青 (Neon Cyan)", "霓虹洋红 (Neon Magenta)",
        )
        for (i in ScopePalette.COLORS.indices) {
            val c = ScopePalette.COLORS[i]
            val name = presetNames.getOrElse(i) { "颜色 #${i + 1}" }
            val item = JMenuItem(name, ColorDotIcon(c, 10)).apply {
                addActionListener {
                    service.setScopeVariableColor(variable.channelId, c)
                    variable.customColor = c
                    waveform.repaint()
                    refreshChannelChips()
                }
            }
            colorMenu.add(item)
        }
        colorMenu.addSeparator()
        colorMenu.add(JMenuItem("更多自定义颜色...", AllIcons.Actions.Colors).apply {
            addActionListener {
                val currentColor = ScopePalette.colorForVar(variable)
                val chosen = ColorChooserService.getInstance().showDialog(
                    project,
                    this@ScopePanel,
                    "选择通道颜色 - ${variable.name}",
                    currentColor,
                    true,
                )
                if (chosen != null) {
                    service.setScopeVariableColor(variable.channelId, chosen)
                    variable.customColor = chosen
                    waveform.repaint()
                    refreshChannelChips()
                }
            }
        })
        menu.add(colorMenu)

        // 3. 数据解码格式 (Format)
        val formatMenu = JMenu("数据解码格式 (${variable.format})").apply {
            icon = AllIcons.Actions.Edit
        }
        if (variable.expression != null) {
            formatMenu.add(JMenuItem(if (variable.formatOverride) "自动（跟随固件类型）" else "自动（跟随固件类型）  ✓").apply {
                addActionListener {
                    service.setScopeVariableFormat(variable.channelId, null)
                    refreshChannelChips()
                }
            })
        }
        for (fmt in ValueFormat.entries) {
            val isCurrent = variable.format == fmt && (variable.expression == null || variable.formatOverride)
            val mark = if (isCurrent) "  ✓" else ""
            formatMenu.add(JMenuItem("${fmt.name} (${fmt.byteSize}B)$mark").apply {
                if (isCurrent) font = font.deriveFont(Font.BOLD)
                isEnabled = variable.expression == null || fmt.byteSize == variable.size
                addActionListener {
                    service.setScopeVariableFormat(variable.channelId, fmt)
                    waveform.repaint()
                    refreshChannelChips()
                }
            })
        }
        menu.add(formatMenu)

        // 4. 调节 Y 轴范围 (Y-Axis Range)
        val yMenu = JMenu("调节 Y 轴范围").apply {
            icon = AllIcons.Actions.MoveTo2
            isEnabled = variable.channelId != service.scopeXAxisChannelId
        }
        yMenu.add(JMenuItem("自适应此通道范围 (Fit Channel Range)").apply {
            addActionListener {
                // 单通道轻量快照：scopeSnapshot() 在版本变化时全通道整份克隆
                val series = service.scopeSeriesSnapshot(variable.channelId)
                val valid = series?.map { it.value }?.filter { !it.isNaN() && !it.isInfinite() }
                if (valid.isNullOrEmpty()) {
                    Messages.showInfoMessage(project, "该通道暂无有效采样数据", "自适应范围")
                    return@addActionListener
                }
                val minV = valid.minOrNull()!!.toDouble()
                val maxV = valid.maxOrNull()!!.toDouble()
                val span = if (maxV > minV) maxV - minV else if (abs(maxV) > 0) abs(maxV) * 0.2 else 1.0
                val pad = span * 0.15
                waveform.setYRange(minV - pad, maxV + pad, variable.displayLane)
            }
        })
        yMenu.add(JMenuItem("手动设置 Y 轴每格数值...").apply {
            addActionListener { promptSetValuePerDiv(variable.displayLane) }
        })
        yMenu.add(JMenuItem("恢复此分区自动量程").apply {
            addActionListener {
                waveform.setAutoRange(true, variable.displayLane)
            }
        })
        menu.add(yMenu)

        menu.addSeparator()

        // 5. 通道信息与复制
        val addrStr = String.format(Locale.ROOT, "0x%08X", variable.address)
        menu.add(JMenuItem("复制地址 ($addrStr)").apply {
            icon = AllIcons.Actions.Copy
            isEnabled = variable.resolved && !service.watchBindingsSuspended
            addActionListener {
                val current = service.scopeVariables.firstOrNull { it.channelId == variable.channelId && it.resolved }
                    ?: return@addActionListener
                if (service.watchBindingsSuspended) return@addActionListener
                val address = String.format(Locale.ROOT, "0x%08X", current.address)
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(address), null)
            }
        })
        menu.add(JMenuItem("复制变量名 (${variable.name})").apply {
            icon = AllIcons.Actions.Copy
            addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(variable.name), null)
            }
        })

        menu.addSeparator()

        // 6. 移除 / 全部清空
        menu.add(JMenuItem("移除该通道", AllIcons.Actions.Close).apply {
            addActionListener {
                service.removeScopeVariable(variable.channelId)
                refreshChannelChips()
            }
        })
        menu.add(JMenuItem("清空所有通道", AllIcons.Actions.GC).apply {
            addActionListener {
                service.clearScopeVariables()
                refreshChannelChips()
            }
        })

        menu.show(e.component, e.x, e.y)
    }

    private fun startSampling() {
        waveform.setFollowLatest(true)
        followButton.isSelected = true
        val freq = scopeFrequency.rateHz
        service.checkBandwidth(freq).whenComplete { check, err ->
            ApplicationManager.getApplication().invokeLater {
                if (err == null && !check.first) {
                    val mb = check.second / 1024.0 / 1024.0
                    val ok = Messages.showYesNoDialog(
                        project,
                        String.format(Locale.ROOT, "估计带宽 %.2f MB/s 超过 750 KB/s 上限，采样可能丢帧。仍要继续吗？", mb),
                        "带宽告警",
                        Messages.getWarningIcon(),
                    ) == Messages.YES
                    if (!ok) return@invokeLater
                }
                service.connectEngine().whenComplete { _, e2 ->
                    if (e2 != null && !service.isHaltedByDebug && service.engineState != "halted") {
                        val msg = org.embedded.monitor.agent.AgentService.extractError(e2) ?: e2.cause?.message ?: e2.message ?: "未知错误"
                        service.notify("示波启动失败: $msg")
                    }
                }
            }
        }
    }

    private fun promptAddChannel() {
        val expr = Messages.showInputDialog(
            project,
            "通道表达式：符号名 / a.b.c / float @ 0x20000000 / 0x20000000:u32",
            "添加示波通道",
            null,
        )?.trim() ?: return
        if (expr.isEmpty()) return
        service.addWatch(expr).whenComplete { item, err ->
            if (err != null) {
                service.notify("添加通道失败: ${err.message ?: "未知错误"}")
                return@whenComplete
            }
            if (item.address < 0x1000L) {
                service.removeWatch(item.id)
                service.notify(
                    "添加通道失败：表达式「${item.expr}」地址无效或指针尚未有效解引用，请在实时变量监视中展开后右键添加到示波器",
                    com.intellij.notification.NotificationType.WARNING,
                )
                return@whenComplete
            }
            ApplicationManager.getApplication().invokeLater {
                val added = service.addScopeVariable(item.expr, item.address, item.size, item.encoding,
                    declarationFile = item.declarationFile)
                if (added == null) {
                    service.notify("该地址已在通道列表中。", com.intellij.notification.NotificationType.INFORMATION)
                } else {
                    refreshChannelChips()
                    service.checkBandwidth(scopeFrequency.rateHz).whenComplete { check, _ ->
                        if (!check.first) {
                            ApplicationManager.getApplication().invokeLater {
                                service.notify(
                                    String.format(Locale.ROOT, "带宽预警：估计带宽 %.2f MB/s 超过上限", check.second / 1024.0 / 1024.0),
                                    com.intellij.notification.NotificationType.WARNING,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun promptSetTimePerDiv() {
        val current = waveform.timePerDivision()
        val unit = if (service.scopeXAxisChannelId == null) "时间（秒）" else "数值"
        val input = Messages.showInputDialog(
            project,
            String.format(Locale.ROOT, "X 轴每格%s，当前 %.6g", unit, current),
            "设置 X 单位长度", null,
        )?.trim() ?: return
        val value = input.toDoubleOrNull()
        if (value == null || !value.isFinite() || value <= 0) {
            Messages.showErrorDialog(project, "请输入有限的正数。", "设置 X 单位长度")
            return
        }
        waveform.setTimePerDivision(value)
    }

    private fun promptSetValuePerDiv(lane: Int? = null) {
        val current = waveform.valuePerDivision(lane)
        val input = Messages.showInputDialog(
            project,
            String.format(Locale.ROOT, "Y 轴每格数值，当前 %.4g：", current),
            "设置 Y 单位长度", null,
        )?.trim() ?: return
        val value = input.toDoubleOrNull()
        if (value == null || !value.isFinite() || value <= 0) {
            Messages.showErrorDialog(project, "请输入正数。", "设置 Y 单位长度")
            return
        }
        waveform.setValuePerDivision(value, lane)
    }

    private fun showDiagnosticActions() {
        JPopupMenu().apply {
            add(JMenuItem("打开诊断记录…").apply { addActionListener { openDiagnosticRecords() } })
            add(JMenuItem("保存最近一次 MCP 抓取…").apply { addActionListener { saveDiagnosticRecord(latestCapture = true) } })
            add(JMenuItem("保存最近 2 秒波形…").apply { addActionListener { saveDiagnosticRecord(latestCapture = false) } })
            show(diagnosticsButton, 0, diagnosticsButton.height)
        }
    }

    private fun openDiagnosticRecords() {
        val store = ScopeDiagnostics.getInstance(project).store
        runDiagnosticWork(store::list) { records ->
            if (records.isEmpty()) Messages.showInfoMessage(project, "这个项目还没有保存的诊断记录。", "诊断记录")
            else ScopeDiagnosticDialog(project, store, records).show()
        }
    }

    private fun saveDiagnosticRecord(latestCapture: Boolean) {
        val input = Messages.showInputDialog(project, "输入诊断记录名称", "保存诊断记录", null) ?: return
        val title = input.trim().takeIf { it.isNotEmpty() }
        val visibleIds = if (latestCapture) emptySet() else
            service.scopeVariables.filter { it.visible && it.resolved }.mapTo(linkedSetOf()) { it.channelId.toString() }
        val store = ScopeDiagnostics.getInstance(project).store
        runDiagnosticWork({
            val frame = if (latestCapture) {
                requireNotNull(EmbeddedMonitorMcpAccess.getInstance(project).latestCapture()) { "没有可保存的 MCP 抓取。" }
            } else {
                val live = service.scopeMcpFrame(visibleIds)
                val ids = live.channels.filter { it.latestNs != null }.map { it.id }
                require(ids.isNotEmpty()) { "可见通道暂无可保存的采样数据。" }
                require(ids.size <= ScopeMcpData.MAX_CHANNELS) { "请选择最多 ${ScopeMcpData.MAX_CHANNELS} 个可见通道。" }
                ScopeMcpData.capture(live, ids, ScopeMcpRange(null, null))
            }
            store.save(frame, title)
        }) { saved ->
            Messages.showInfoMessage(project, "已保存「${saved.record.title}」。可在「记录」菜单打开。", "保存诊断记录")
        }
    }

    private fun <T> runDiagnosticWork(work: () -> T, show: (T) -> Unit) {
        val app = ApplicationManager.getApplication()
        diagnosticsButton.isEnabled = false
        app.executeOnPooledThread {
            val result = runCatching(work)
            app.invokeLater {
                if (disposed || project.isDisposed) return@invokeLater
                diagnosticsButton.isEnabled = true
                result.fold(show) { Messages.showErrorDialog(project, it.message ?: "无法访问本地诊断记录。", "诊断记录") }
            }
        }
    }

    private fun showStatistics() {
        val variables = service.scopeVariables.filter { it.visible && it.resolved }.associateBy { it.channelId.toString() }
        val app = ApplicationManager.getApplication()
        statisticsButton.isEnabled = false
        app.executeOnPooledThread {
            try {
                val frame = service.scopeMcpFrame(variables.keys)
                val channels = frame.channels.filter { it.resolved && !it.xAxis && it.latestNs != null }
                val latest = channels.mapNotNull { it.latestNs }.maxOrNull()
                val bounds = latest?.let {
                    ScopeMcpBounds(maxOf(it - 2_000_000_000L, channels.mapNotNull { c -> c.oldestNs }.min()), it)
                }
                val rows = if (bounds == null) emptyList() else channels.chunked(ScopeMcpData.MAX_CHANNELS).flatMap { batch ->
                    ScopeMcpData.read(frame, batch.map { it.id }, ScopeMcpRange(bounds.fromNs, bounds.toNs), rawLimit = null,
                        includeStatistics = true, previewBuckets = 64).channels
                }
                val selectedChannels = if (bounds == null) emptyMap() else {
                    val range = ScopeMcpRange(bounds.fromNs, bounds.toNs)
                    channels.associate { channel ->
                        channel.id to channel.copy(samples = range.select(channel.samples, bounds.fromNs, bounds.toNs).toList())
                    }
                }
                app.invokeLater {
                    if (disposed || project.isDisposed) return@invokeLater
                    if (bounds == null) Messages.showInfoMessage(project, "可见通道暂无采样数据。", "示波统计与预览")
                    else ScopeStatisticsDialog(project, rows, variables, bounds, selectedChannels).show()
                }
            } finally {
                app.invokeLater { if (!disposed) statisticsButton.isEnabled = true }
            }
        }
    }

    private fun showSpectrum() {
        val snapshot = waveform.spectrumSnapshot()
        if (snapshot.channels.isEmpty()) {
            Messages.showInfoMessage(project, "可见通道在选定区间内暂无采样数据。", "频谱分析")
            return
        }
        ScopeSpectrumDialog(project, snapshot.channels, if (snapshot.withinTimeWindow) "当前时间窗" else "保留采样").show()
    }

    private fun exportCsv() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val frame = service.scopeSnapshot()
            val (vars, snapshot) = frame
            if (vars.isEmpty() || snapshot.isEmpty()) {
                com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                    Messages.showInfoMessage(project, "暂无数据可导出。", "导出 CSV")
                }
                return@executeOnPooledThread
            }
            com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                val chooser = javax.swing.JFileChooser()
                chooser.dialogTitle = "导出 CSV"
                chooser.selectedFile = java.io.File("scope_data.csv")
                if (chooser.showSaveDialog(this) != javax.swing.JFileChooser.APPROVE_OPTION) return@invokeLaterIfNeeded
                val path = chooser.selectedFile.path.let { if (it.endsWith(".csv", true)) it else "$it.csv" }
                writeCsvPooled(frame, path)
            }
        }
    }

    private fun writeCsvPooled(
        frame: AgentService.ScopeSnapshot,
        path: String,
    ) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val rows = java.io.File(path).bufferedWriter(Charsets.UTF_8).use { writer ->
                    org.embedded.monitor.core.ScopeCsv.write(writer, frame.channels, frame.samples, frame.xAxis)
                }
                ApplicationManager.getApplication().invokeLater {
                    Messages.showInfoMessage(
                        project,
                        "已导出 $rows 行数据到：\n$path",
                        "导出 CSV",
                    )
                }
            } catch (e: Exception) {
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, "导出失败：${e.message}", "导出 CSV")
                }
            }
        }
    }

    private val axisProjector = ScopeXAxis.Projector()
    private val snapshotInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var displayedScopeFrame: ScopeFrameState.Stamp? = null
    @Volatile private var disposed = false

    private fun applyTimeAxisSelection() {
        if (service.selectScopeXAxis(timeAxisChannels.getOrNull(timeAxisCombo.selectedIndex - 1)?.first)) {
            waveform.clear()
            refreshChannelChips()
        }
    }

    /** Keep the selected time base attached to the channel when its address moves. */
    private fun refreshTimeAxisItems() {
        val selected = service.scopeXAxisChannelId
        val next = service.scopeVariables.map { channel ->
            val address = if (channel.resolved) "0x%08x".format(channel.address) else "待定位"
            channel.channelId to "${channel.name}@$address"
        }
        if (next == timeAxisChannels) return
        val selectedIndex = next.indexOfFirst { it.first == selected } + 1
        timeAxisChannels = next
        timeAxisSelecting = true
        try {
            timeAxisCombo.removeAllItems()
            timeAxisCombo.addItem("主机时间")
            next.forEach { timeAxisCombo.addItem(it.second) }
            timeAxisCombo.selectedIndex = selectedIndex
        } finally {
            timeAxisSelecting = false
        }
    }

    private fun refreshWaveform() {
        // 工具窗隐藏时跳过轮询（定时器仅在面板可见时有意义）
        if (disposed || !isShowing()) return
        val state = service.engineState
        waveform.setSampleRate(service.actualRateHz)
        if (service.scopeFrameStamp != displayedScopeFrame && snapshotInFlight.compareAndSet(false, true)) {
            com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
                var frame: AgentService.ScopeSnapshot? = null
                try {
                    frame = service.scopeSnapshot(axisProjector)
                } finally {
                    UIUtil.invokeLaterIfNeeded {
                        try {
                            val snapshot = frame ?: return@invokeLaterIfNeeded
                            if (disposed || !isShowing()) return@invokeLaterIfNeeded
                            val applied = service.applyScopeFrame(snapshot, displayedScopeFrame) {
                                waveform.setFrame(snapshot.samples, snapshot.channels, snapshot.xAxis)
                            }
                            if (applied) displayedScopeFrame = snapshot.stamp
                        } finally {
                            snapshotInFlight.set(false)
                        }
                    }
                }
            }
        }

        startButton.isEnabled = state != "running" && state != "connecting" && state != "halted"
        stopButton.isEnabled = state == "running" || state == "halted" || state == "connecting"
    }

    private fun refreshMetrics() {
        if (!isShowing()) return
        syncScopeFrequency(settings.scopeSource)
        val state = service.engineState
        val isRtt = settings.scopeSource == "rtt"
        if (isRtt) service.refreshRttScopeDiagnostics()
        val rtt = if (isRtt) service.rttScopeDiagnostics else null
        val actualHz = service.actualRateHz
        val bufSpan = service.scopeBufferSpanSec()
        val bufHz = service.scopeBufferRateHz()
        val dropped = service.scopeDroppedCount()
        val gaps = service.scopeGapCount()
        val lost = service.scopeTransportLostCount()
        val targetDrops = rtt?.targetDrops ?: service.edtScopeTargetDrops

        actualRateLabel.text = String.format(Locale.ROOT, "%.0f Hz", actualHz)
        if (isRtt) {
            val invalidLabel = if (rtt?.scopeOnlyCounters == false) "RTT 无效帧（含日志）" else "RTT 无效帧"
            val slowLabel = if (rtt?.scopeOnlyCounters == false) "RTT 慢排空（含日志）" else "RTT 慢排空"
            droppedLabel.text = listOf(
                "目标序号缺样" to rtt?.sampleIndexGaps,
                "目标丢弃" to targetDrops,
                "RTT 帧缺口" to rtt?.frameGaps,
                invalidLabel to rtt?.invalidFrames,
                slowLabel to rtt?.slowDrains,
                "IPC 样本缺口" to lost,
            ).filter { (_, n) -> n != null && n > 0 }.joinToString(" · ") { (label, n) -> "$label $n" }
            droppedLabel.foreground = JBColor.RED
            droppedLabel.toolTipText = "RTT 慢排空指单次读取超过 25 ms。帧缺口、无效帧和采样序号缺样可能重叠。"
        } else if (dropped > 0 || gaps > 0 || lost > 0 || (targetDrops ?: 0) > 0) {
            val targetPart = targetDrops?.let { " · 目标丢弃 $it" } ?: ""
            droppedLabel.text = String.format(
                Locale.ROOT, "缺样 %d · 空档 %d · 丢帧 %d%s", dropped, gaps, lost, targetPart)
            droppedLabel.foreground = JBColor.RED
        } else {
            droppedLabel.text = ""
        }
        if (!isRtt) droppedLabel.toolTipText = null

        val bufText = if (bufSpan > 0) String.format(Locale.ROOT, " (缓冲 %.0fHz/%.1fs)", bufHz, bufSpan) else ""
        val rateText = if (isRtt) {
            val confirmed = rtt?.confirmedRateHz?.let { String.format(Locale.ROOT, "%.0f Hz", it) } ?: "待确认"
            String.format(Locale.ROOT, "设定 %.0f Hz | 固件 %s | 接收 %.1f Hz", scopeFrequency.rateHz, confirmed, actualHz)
        } else String.format(Locale.ROOT, "目标 %.0f Hz | 实际 %.1f Hz", scopeFrequency.rateHz, actualHz)
        statusLabel.text = when {
            service.watchBindingsSuspended -> if (service.isElfBindingPending) "正在同步固件符号，暂缓采样…"
                else service.lastAgentError ?: "等待固件符号"
            state == "running" -> String.format(
                Locale.ROOT,
                "采样中 | %s%s | 样本 %d | 缺样 %d | 空档 %d | IPC 样本缺口 %d | 错误 %d",
                rateText,
                bufText,
                service.scopeSampleCount(),
                dropped,
                gaps,
                lost,
                service.scopeErrorCount(),
            ) + (service.lastEngineError?.let { " | $it" } ?: "")
            state == "halted" -> "目标已暂停"
            state == "connecting" -> "连接中..." + (service.lastEngineError?.let { " | $it" } ?: "")
            else -> "就绪（监视/调试请在实时变量监视窗口或 CLion 调试器操作）" +
                (service.lastEngineError?.let { " | $it" } ?: service.lastAgentError?.let { " | $it" } ?: "")
        }
    }

    private fun refreshTable() {
        if (!isShowing()) return
        val vars = service.scopeVariables.toList()
        val lastValues = service.scopeLastValues()
        val selected = tableModel.variableAt(table.selectedRow)?.channelId
        tableModel.update(vars, lastValues)
        if (selected != null && table.selectedRow < 0) {
            val row = vars.indexOfFirst { it.channelId == selected }
            if (row >= 0) table.setRowSelectionInterval(row, row)
        }
        refreshChannelChips()
        refreshTimeAxisItems()
    }

    override fun dispose() {
        disposed = true
        refreshTimer.stop()
        metricsTimer.stop()
        tableTimer.stop()
        // 波形画布内部还有自己的 33ms repaintTimer，不在此停会泄漏整个组件图
        waveform.stopRepaintTimer()
    }

    companion object {
        fun formatValue(value: Float): String = ScopeWaveformPanel.formatValue(value)
    }
}

/** 彩色指示圆点图标。 */
private class ColorDotIcon(private val color: Color, private val size: Int) : javax.swing.Icon {
    override fun getIconWidth(): Int = size + 4
    override fun getIconHeight(): Int = size + 4
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as? Graphics2D ?: return
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            g2.fillOval(x + 2, y + 2, size, size)
        } finally {
            g2.dispose()
        }
    }
}

/** 网格切换图标（2x2 网格线）。 */
private class GridIcon(private val size: Int = 14) : javax.swing.Icon {
    override fun getIconWidth(): Int = size + 4
    override fun getIconHeight(): Int = size + 4
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as? Graphics2D ?: return
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val isSelected = (c as? JToggleButton)?.isSelected ?: true
            g2.color = if (isSelected) JBColor.foreground() else JBColor.GRAY
            g2.stroke = BasicStroke(1.1f)
            val pad = 2
            val ox = x + 2 + pad
            val oy = y + 2 + pad
            val w = size - pad * 2
            val h = size - pad * 2
            g2.drawRect(ox, oy, w, h)
            g2.drawLine(ox + w / 2, oy, ox + w / 2, oy + h)
            g2.drawLine(ox, oy + h / 2, ox + w, oy + h / 2)
        } finally {
            g2.dispose()
        }
    }
}

/**
 * 示波通道表格模型（保持公共 API 与单元测试完全兼容）。
 */
class ScopeChannelTableModel(
    private val onVariableVisibleChange: (Long, Boolean) -> Unit = { _, _ -> },
    private val onVariableFormatChange: (Long, ValueFormat) -> Unit = { _, _ -> },
) : AbstractTableModel() {
    private val columns = arrayOf("显示", "通道", "格式", "地址", "大小", "末值", "光标")
    private var vars: List<ScopeVariable> = emptyList()
    private var lastValues: Map<Long, Float?> = emptyMap()
    private var cursorValues: Map<String, Float> = emptyMap()

    fun update(variables: List<ScopeVariable>, last: Map<Long, Float?>) {
        val structureChanged = vars.size != variables.size || vars.indices.any { vars[it].channelId != variables[it].channelId }
        vars = variables
        lastValues = last
        if (structureChanged) {
            fireTableDataChanged()
        } else if (rowCount > 0) {
            fireTableRowsUpdated(0, rowCount - 1)
        }
    }

    fun setCursorValues(values: Map<String, Float>) {
        cursorValues = values
        if (rowCount > 0) {
            fireTableRowsUpdated(0, rowCount - 1)
        }
    }

    fun addressAt(row: Int): Long? = vars.getOrNull(row)?.address
    fun variableAt(row: Int): ScopeVariable? = vars.getOrNull(row)

    override fun getRowCount(): Int = vars.size
    override fun getColumnCount(): Int = columns.size
    override fun getColumnName(column: Int): String = columns[column]
    override fun getColumnClass(columnIndex: Int): Class<*> = when (columnIndex) {
        0 -> Boolean::class.javaObjectType
        2 -> ValueFormat::class.java
        else -> String::class.java
    }

    override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean =
        columnIndex == 2 // 仅格式列可下拉编辑，显示勾选由鼠标单次点击瞬时切换

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val v = vars[rowIndex]
        return when (columnIndex) {
            0 -> v.visible
            1 -> v.name
            2 -> v.format
            3 -> if (v.resolved) String.format(Locale.ROOT, "0x%08X", v.address) else "待定位"
            4 -> "${v.size} B"
            5 -> if (v.resolved) lastValues[v.channelId]?.let { formatValue(it) } ?: "-" else "-"
            6 -> if (v.resolved) cursorValues[v.name]?.let { formatValue(it) } ?: "-" else "-"
            else -> ""
        }
    }

    override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
        val v = vars.getOrNull(rowIndex) ?: return
        when (columnIndex) {
            0 -> onVariableVisibleChange(v.channelId, aValue as Boolean)
            2 -> onVariableFormatChange(v.channelId, aValue as ValueFormat)
        }
    }

    private fun formatValue(value: Float): String = ScopePanel.formatValue(value)
}
