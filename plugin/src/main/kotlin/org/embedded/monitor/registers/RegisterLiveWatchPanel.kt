package org.embedded.monitor.registers

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.TargetWriteVerification
import org.embedded.monitor.agent.VerificationState
import org.embedded.monitor.agent.registerWord
import org.embedded.monitor.settings.EmbeddedMonitorSettings
import org.embedded.monitor.ui.MonitorUiTokens
import org.embedded.monitor.ui.WrapLayout
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ItemEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.JToggleButton
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeCellRenderer
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/**
 * 嵌入式外设寄存器实时监视面板（Register Live Watch）。
 * 架构与交互对标 software_ref 中的 SvdPanel：
 * 1. 顶部控制栏：加载/重新加载 SVD、单次刷新、动态刷新总开关、刷新频率下拉框（1Hz/2Hz/5Hz/10Hz）与状态指示；
 * 2. 左右结构主体（JBSplitter 左右分布）：
 *    - 左侧：搜索过滤输入栏 + 外设/寄存器树（移除文件夹图标，使用纯净树形折叠箭头，行首提供独立 [x] 实时监视复选框与数值）；
 *    - 右侧：选中寄存器卡片头部（名称、物理地址、复位值、当前值与便捷操作按钮） + 位域（Bitfield）切片详情表格；
 * 3. 内存访问与调度：基于相邻地址合并块（readRegisterBlocks）进行低开销无干扰实时内存读取；
 * 4. 支持右键与快捷操作：添加到实时变量监视（Watch）、添加到示波器（Scope）与直接修改寄存器数值（写内存）。
 */
class RegisterLiveWatchPanel(private val project: Project) : JBPanel<RegisterLiveWatchPanel>(BorderLayout()), Disposable {

    private val agentService get() = runCatching { AgentService.getInstance(project) }.getOrNull()
    private val settings get() = runCatching { EmbeddedMonitorSettings.getInstance(project) }.getOrNull()

    // 内存数据缓存：path -> 32/64 位原始数值
    val registerValues = ConcurrentHashMap<String, Long>()

    // 勾选了动态刷新的寄存器路径集合
    val autoRefreshPaths = ConcurrentHashMap.newKeySet<String>()

    // 全局动态刷新开关与频率
    var autoRefreshAll: Boolean = false
        private set
    var autoRefreshFreq: Int = 2
        private set

    // SVD 模型与树模型（pooled 线程写、EDT 读，需要 @Volatile 保证可见性）
    @Volatile private var svdDevice: SvdDevice? = null
    private var readPolicy = SvdRegisterReadPolicy()
    @Volatile private var disposed = false
    private var svdLoadRevision = 0L
    private val bulkReadPending = java.util.concurrent.atomic.AtomicBoolean()
    private lateinit var editRegButton: JButton
    private lateinit var readRegButton: JButton
    private lateinit var addWatchButton: JButton
    private lateinit var addScopeButton: JButton
    private val treeRoot = DefaultMutableTreeNode("Root")
    private val treeModel = DefaultTreeModel(treeRoot)
    private val tree = Tree(treeModel)

    // 搜索过滤文本（带清空按钮与 Ctrl+F 聚焦）
    private val filterField = SearchTextField(false)
    private var currentFilter: String = ""

    // 当前选中的寄存器
    private var selectedRegister: SvdRegister? = null

    // 右侧卡片面板（空状态 vs 位域详情）
    private val rightCardLayout = CardLayout()
    private val rightCardPanel = JPanel(rightCardLayout)

    // 右侧寄存器头部信息组件
    private val regNameLabel = JBLabel("未选择寄存器").apply {
        font = JBFont.h4().asBold()
    }
    private val metaLabel = JBLabel("").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private val descLabel = JBLabel("").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }

    // 位域详情表模型与表格
    private val bitfieldModel = object : DefaultTableModel(
        arrayOf("Field", "Bits", "Value", "Enum / Description"), 0
    ) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }
    private val bitfieldTable = JBTable(bitfieldModel)

    // 工具栏组件
    private val deviceLabel = JBLabel("未加载 SVD").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    /** 读内存失败/空返回计数（成功后清零），反馈到状态栏避免"数值停在旧值"不可见 */
    private val readFailCount = java.util.concurrent.atomic.AtomicInteger(0)

    private val statusLabel = JBLabel("未连接").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private val autoRefreshBtn = JToggleButton("动态刷新", AllIcons.Actions.SyncPanels)
    private val freqCombo = JComboBox(arrayOf("1 Hz", "2 Hz", "5 Hz", "10 Hz"))

    // 动态刷新轮询定时器
    private var refreshTimer: Timer? = null

    // 状态回调注销器
    private var stateListenerRemover: (() -> Unit)? = null

    init {
        border = JBUI.Borders.empty()

        // 从持久化设置中恢复配置
        runCatching {
            val s = settings
            if (s != null) {
                autoRefreshAll = s.registerAutoRefreshAll
                autoRefreshFreq = s.registerRefreshFreq.coerceIn(1, 10)
                autoRefreshPaths.addAll(s.registerAutoRefreshPaths)
            }
        }

        buildUi()
        initListeners()
        syncTimer()
        updateStatusLabel()

        // 尝试自动加载工程匹配的 SVD 文件
        ApplicationManager.getApplication()?.executeOnPooledThread {
            val autoFile = SvdAutoLocator.locateSvdFile(project)
            if (autoFile != null) {
                loadSvdFile(autoFile)
            }
        }
    }

    private fun buildUi() {
        // 1. 顶部控制栏（使用 WrapLayout 适配窄侧栏，自动折行不裁切）
        val topPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(4, 6, 4, 6),
            )
        }

        val toolbarLeft = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(4), JBUI.scale(2))).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        val loadBtn = JButton("加载 SVD", AllIcons.Actions.MenuOpen).apply {
            toolTipText = "选择 CMSIS-SVD 外设描述文件 (.svd / .xml)"
            addActionListener { openSvdFileChooser() }
        }
        val reloadBtn = JButton(AllIcons.Actions.Refresh).apply {
            toolTipText = "重新加载当前 SVD 文件"
            addActionListener { reloadSvd() }
        }
        val refreshOnceBtn = JButton("单次刷新", AllIcons.Actions.ForceRefresh).apply {
            toolTipText = "立即读取当前展开的所有可见寄存器数值"
            addActionListener { refreshVisible() }
        }

        autoRefreshBtn.apply {
            isSelected = autoRefreshAll
            toolTipText = if (autoRefreshAll) "关闭全局动态刷新（全部展开项）" else "开启全局动态刷新（全部展开项约 ${autoRefreshFreq}Hz）"
            addItemListener { e ->
                autoRefreshAll = (e.stateChange == ItemEvent.SELECTED)
                toolTipText = if (autoRefreshAll) "关闭全局动态刷新（全部展开项）" else "开启全局动态刷新（全部展开项约 ${autoRefreshFreq}Hz）"
                settings?.update { s -> s.registerAutoRefreshAll = autoRefreshAll }
                syncTimer()
                updateStatusLabel()
                tree.repaint()
            }
        }

        freqCombo.apply {
            selectedItem = "$autoRefreshFreq Hz"
            toolTipText = "动态刷新频率（1Hz ~ 10Hz）"
            addActionListener {
                val selected = selectedItem?.toString()?.substringBefore(" ")?.toIntOrNull() ?: 2
                autoRefreshFreq = selected
                settings?.update { s -> s.registerRefreshFreq = autoRefreshFreq }
                syncTimer()
                updateStatusLabel()
            }
        }

        toolbarLeft.add(loadBtn)
        toolbarLeft.add(reloadBtn)
        toolbarLeft.add(refreshOnceBtn)
        toolbarLeft.add(autoRefreshBtn)
        toolbarLeft.add(freqCombo)

        val toolbarStatus = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(1))).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            add(statusLabel)
            add(deviceLabel)
        }

        topPanel.add(toolbarLeft)
        topPanel.add(toolbarStatus)
        add(topPanel, BorderLayout.NORTH)

        // Ctrl+F 快速聚焦搜索框
        val ctrlF = javax.swing.KeyStroke.getKeyStroke(KeyEvent.VK_F, MonitorUiTokens.menuShortcutKeyMask())
        getInputMap(javax.swing.JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ctrlF, "registers.focusSearch")
        actionMap.put("registers.focusSearch", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                filterField.requestFocusInWindow()
                filterField.textEditor.selectAll()
            }
        })

        // 2. 主体左右分割面板（Horizontal Splitter, vertical = false）
        val splitter = JBSplitter(false, 0.42f, 0.15f, 0.85f).apply {
            splitterProportionKey = "EmbeddedRegisters.SplitterProportion"
        }

        // --- 左侧：搜索过滤与外设/寄存器树 ---
        val leftPanel = JPanel(BorderLayout())

        val searchPanel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4)
            filterField.textEditor.emptyText.text = "过滤外设 / 寄存器… (Ctrl+F)"
            filterField.addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) = applyFilter(filterField.text.trim())
            })
            add(filterField, BorderLayout.CENTER)
        }
        leftPanel.add(searchPanel, BorderLayout.NORTH)

        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.rowHeight = JBUI.scale(22)
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.cellRenderer = RegisterTreeCellRenderer()
        tree.emptyText.text = "未加载 SVD 或无匹配外设"
        tree.emptyText.appendSecondaryText("点击上方「加载 SVD」选择芯片描述文件 (.svd / .xml)", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES, null)

        val treeScroll = JBScrollPane(tree).apply {
            border = JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 1)
        }
        leftPanel.add(treeScroll, BorderLayout.CENTER)
        splitter.firstComponent = leftPanel

        // --- 右侧：寄存器位域（Bitfields）详情面板 ---
        val emptyPanel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(32)
            val hint = JBLabel("请在左侧选择寄存器以查看位域详情 (Bitfields)", AllIcons.General.ArrowLeft, SwingConstants.CENTER).apply {
                font = JBFont.medium()
                foreground = MonitorUiTokens.secondaryText
                iconTextGap = JBUI.scale(6)
            }
            add(hint, BorderLayout.CENTER)
        }
        rightCardPanel.add(emptyPanel, "EMPTY")

        val detailsPanel = JPanel(BorderLayout())

        // 详情面板头部 Card
        val headerCard = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(8, 12, 8, 12),
            )
            background = UIUtil.getPanelBackground()
        }

        val headerTop = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(regNameLabel, BorderLayout.CENTER)

            val actionsBar = JPanel(WrapLayout(FlowLayout.RIGHT, JBUI.scale(4), JBUI.scale(2))).apply {
                isOpaque = false
                editRegButton = JButton("修改数值", AllIcons.Actions.Edit).apply {
                    addActionListener { selectedRegister?.let(::promptEditRegisterValue) }
                }
                readRegButton = JButton(AllIcons.Actions.Refresh).apply {
                    accessibleContext.accessibleName = "读取寄存器"
                    addActionListener { selectedRegister?.let(::refreshRegister) }
                }
                addWatchButton = JButton(AllIcons.Debugger.Watch).apply {
                    accessibleContext.accessibleName = "添加到实时变量监视"
                    addActionListener { selectedRegister?.let(::addRegisterWatch) }
                }
                addScopeButton = JButton(AllIcons.Toolwindows.ToolWindowPalette).apply {
                    accessibleContext.accessibleName = "添加到示波器"
                    addActionListener { selectedRegister?.let(::addRegisterScope) }
                }
                add(editRegButton)
                add(readRegButton)
                add(addWatchButton)
                add(addScopeButton)
            }
            add(actionsBar, BorderLayout.EAST)
        }

        val headerMeta = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(metaLabel, BorderLayout.CENTER)
        }
        val headerDesc = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(descLabel, BorderLayout.CENTER)
        }

        val headerContent = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(headerTop)
            add(Box.createVerticalStrut(JBUI.scale(4)))
            add(headerMeta)
            add(headerDesc)
        }
        headerCard.add(headerContent, BorderLayout.CENTER)
        detailsPanel.add(headerCard, BorderLayout.NORTH)

        // 位域表格（动态行高适配 HiDPI，补齐空态提示）
        bitfieldTable.setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION)
        bitfieldTable.emptyText.text = "该寄存器未定义位域（可直接点击上方「修改数值」按整字读写）"
        val fieldFont = MonitorUiTokens.monoFont(java.awt.Font.BOLD, 11.5f)
        val fieldFm = bitfieldTable.getFontMetrics(fieldFont)
        bitfieldTable.rowHeight = maxOf(JBUI.scale(24), fieldFm.height + JBUI.scale(8))
        bitfieldTable.tableHeader.font = JBFont.small().asBold()

        bitfieldTable.columnModel.getColumn(0).preferredWidth = JBUI.scale(120)
        bitfieldTable.columnModel.getColumn(1).preferredWidth = JBUI.scale(70)
        bitfieldTable.columnModel.getColumn(2).preferredWidth = JBUI.scale(85)
        bitfieldTable.columnModel.getColumn(3).preferredWidth = JBUI.scale(320)

        // 字体与颜色渲染器
        val fieldNameRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable?, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
            ): Component {
                val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                font = fieldFont
                if (!isSelected) {
                    foreground = JBColor(0x6A1B9A, 0xCE93D8)
                }
                return c
            }
        }
        bitfieldTable.columnModel.getColumn(0).cellRenderer = fieldNameRenderer

        val bitsRenderer = object : DefaultTableCellRenderer() {
            init {
                horizontalAlignment = SwingConstants.CENTER
            }
            override fun getTableCellRendererComponent(
                table: JTable?, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
            ): Component {
                val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                font = JBFont.h4().asPlain()
                if (!isSelected) {
                    foreground = JBColor.GRAY
                }
                return c
            }
        }
        bitfieldTable.columnModel.getColumn(1).cellRenderer = bitsRenderer

        val valueRenderer = object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                table: JTable?, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
            ): Component {
                val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                font = JBFont.h4().asBold()
                if (!isSelected) {
                    foreground = JBColor(0x007ACC, 0x4EC9B0)
                }
                return c
            }
        }
        bitfieldTable.columnModel.getColumn(2).cellRenderer = valueRenderer

        bitfieldTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) {
                    val register = selectedRegister ?: return
                    val row = bitfieldTable.rowAtPoint(e.point)
                    val field = register.fields.getOrNull(row) ?: return
                    promptEditField(register, field)
                }
            }
        })

        val bitfieldScroll = JBScrollPane(bitfieldTable).apply {
            border = BorderFactory.createEmptyBorder()
        }
        detailsPanel.add(bitfieldScroll, BorderLayout.CENTER)

        rightCardPanel.add(detailsPanel, "DETAILS")
        rightCardLayout.show(rightCardPanel, "EMPTY")

        splitter.secondComponent = rightCardPanel
        add(splitter, BorderLayout.CENTER)
    }

    private fun initListeners() {
        // 单击与复选框交互
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val path = tree.getPathForLocation(e.x, e.y) ?: return
                val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
                val rowBounds = tree.getPathBounds(path) ?: return

                if (node is PeripheralTreeNode) {
                    // 点击外设文本区域展开或折叠（句柄区域由树自身处理）
                    if (e.x >= rowBounds.x) {
                        if (tree.isExpanded(path)) {
                            tree.collapsePath(path)
                        } else {
                            tree.expandPath(path)
                        }
                    }
                    return
                }

                if (node is RegisterTreeNode) {
                    // 点击行首复选框区域（0 ~ 24px）切换单寄存器实时刷新
                    val relX = e.x - rowBounds.x
                    if (relX in 0..JBUI.scale(24)) {
                        toggleRegisterAutoRefresh(node.register)
                        tree.repaint(rowBounds)
                        return
                    }
                    // 选中寄存器更新位域表
                    updateBitfieldTableFor(node.register)
                }

                // 双击修改寄存器值
                if (e.clickCount == 2 && node is RegisterTreeNode) {
                    promptEditRegisterValue(node.register)
                }
            }

            override fun mousePressed(e: MouseEvent) {
                if (e.isPopupTrigger) handleContextMenu(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger) handleContextMenu(e)
            }
        })

        // 键盘交互
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val node = tree.lastSelectedPathComponent as? RegisterTreeNode ?: return
                if (e.keyCode == KeyEvent.VK_SPACE) {
                    toggleRegisterAutoRefresh(node.register)
                    tree.repaint()
                    e.consume()
                } else if (e.keyCode == KeyEvent.VK_F2 || e.keyCode == KeyEvent.VK_ENTER) {
                    promptEditRegisterValue(node.register)
                    e.consume()
                }
            }
        })

        // 树选中监听：更新位域表
        tree.addTreeSelectionListener {
            val node = tree.lastSelectedPathComponent as? RegisterTreeNode
            if (node != null) {
                updateBitfieldTableFor(node.register)
            }
        }

        // 监听底层引擎目标状态变化（halted 暂停时单次刷新，running 时恢复定时器）
        val listener: (String) -> Unit = { state ->
            UIUtil.invokeLaterIfNeeded {
                if (disposed || project.isDisposed) return@invokeLaterIfNeeded
                when (state) {
                    "halted" -> {
                        syncTimer()
                        if (isShowing) refreshVisible()
                        updateStatusLabel()
                    }
                    "running" -> {
                        syncTimer()
                        updateStatusLabel()
                    }
                    "disconnected" -> {
                        syncTimer()
                        updateStatusLabel()
                    }
                }
            }
        }
        agentService?.addStateListener(listener)
        stateListenerRemover = { agentService?.removeStateListener(listener) }
    }

    private fun updateStatusLabel() {
        UIUtil.invokeLaterIfNeeded {
            if (disposed || project.isDisposed) return@invokeLaterIfNeeded
            val engineState = agentService?.engineState ?: "disconnected"
            val hasAuto = autoRefreshAll || autoRefreshPaths.isNotEmpty()
            val failN = readFailCount.get()
            val failText = if (failN > 0) " · 连续读取失败 $failN 次" else ""
            when (engineState) {
                "running" -> if (hasAuto) {
                    val countText = if (autoRefreshAll) "展开项" else "${autoRefreshPaths.size} 项已勾选"
                    statusLabel.icon = if (failN > 0) AllIcons.General.Warning else AllIcons.RunConfigurations.TestPassed
                    statusLabel.text = "动态刷新中 ($countText @ ${autoRefreshFreq}Hz)$failText"
                    statusLabel.foreground = if (failN > 0) MonitorUiTokens.warningForeground else MonitorUiTokens.successForeground
                } else {
                    statusLabel.icon = AllIcons.RunConfigurations.TestPassed
                    statusLabel.text = "已连接 · 运行中（手动刷新）"
                    statusLabel.foreground = MonitorUiTokens.secondaryText
                }
                "halted" -> {
                    statusLabel.icon = AllIcons.Actions.Pause
                    statusLabel.text = "已连接 · 目标已暂停（已拍快照）"
                    statusLabel.foreground = MonitorUiTokens.warningForeground
                }
                "connecting" -> {
                    statusLabel.icon = AllIcons.Process.Step_1
                    statusLabel.text = "连接中…"
                    statusLabel.foreground = MonitorUiTokens.infoForeground
                }
                else -> {
                    statusLabel.icon = AllIcons.RunConfigurations.TestSkipped
                    statusLabel.text = "未连接（离线浏览 SVD）"
                    statusLabel.foreground = MonitorUiTokens.secondaryText
                }
            }
            statusLabel.toolTipText = statusLabel.text
        }
    }

    private fun handleContextMenu(e: MouseEvent) {
        val path = tree.getPathForLocation(e.x, e.y) ?: return
        tree.selectionPath = path
        val node = path.lastPathComponent as? RegisterTreeNode ?: return
        val reg = node.register

        val menu = JPopupMenu()
        val mayPoll = readPolicy.mayPoll(reg)
        val isAuto = mayPoll && isAutoRefresh(reg.path)

        menu.add(JMenuItem(if (isAuto) "关闭此寄存器实时刷新" else "开启此寄存器实时刷新").apply {
            icon = AllIcons.Actions.SyncPanels
            isEnabled = mayPoll
            addActionListener { toggleRegisterAutoRefresh(reg) }
        })
        menu.addSeparator()
        menu.add(JMenuItem("添加到实时变量监视", AllIcons.Debugger.Watch).apply {
            isEnabled = mayPoll
            addActionListener { addRegisterWatch(reg) }
        })
        menu.add(JMenuItem("添加到示波器", AllIcons.Toolwindows.ToolWindowPalette).apply {
            isEnabled = mayPoll
            addActionListener { addRegisterScope(reg) }
        })
        menu.addSeparator()
        menu.add(JMenuItem(if (readPolicy.requiresExplicitRead(reg)) "单次读取（可能有副作用）…" else "立即读取",
            AllIcons.Actions.Refresh).apply {
            isEnabled = reg.canRead
            addActionListener { refreshRegister(reg) }
        })
        menu.add(JMenuItem("写入寄存器…", AllIcons.Actions.Edit).apply {
            isEnabled = SvdRegisterWrite(reg).problem == null
            addActionListener { promptEditRegisterValue(reg) }
        })

        menu.addSeparator()

        menu.add(JMenuItem("复制物理地址 (0x%08X)".format(Locale.ROOT, reg.address), AllIcons.Actions.Copy).apply {
            addActionListener {
                val sel = StringSelection("0x%08X".format(Locale.ROOT, reg.address))
                Toolkit.getDefaultToolkit().systemClipboard.setContents(sel, sel)
            }
        })

        val currentVal = registerValues[reg.path]
        if (currentVal != null) {
            menu.add(JMenuItem("复制当前数值 (0x%08X)".format(Locale.ROOT, currentVal), AllIcons.Actions.Copy).apply {
                addActionListener {
                    val sel = StringSelection("0x%08X".format(Locale.ROOT, currentVal))
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(sel, sel)
                }
            })
        }

        menu.show(tree, e.x, e.y)
    }

    fun isAutoRefresh(path: String): Boolean {
        return autoRefreshAll || autoRefreshPaths.contains(path)
    }

    private fun toggleRegisterAutoRefresh(reg: SvdRegister) {
        if (!readPolicy.mayPoll(reg)) return
        val path = reg.path
        if (autoRefreshPaths.contains(path)) {
            autoRefreshPaths.remove(path)
        } else {
            autoRefreshPaths.add(path)
        }
        settings?.update { s -> s.registerAutoRefreshPaths = autoRefreshPaths.toMutableSet() }
        syncTimer()
        updateStatusLabel()
        tree.repaint()
    }

    private fun addRegisterWatch(reg: SvdRegister) {
        if (!readPolicy.mayPoll(reg)) return
        val expr = "0x%08X:u${reg.size * 8}".format(Locale.ROOT, reg.address)
        agentService?.addWatch(expr)?.whenComplete { _, error ->
            if (error != null) UIUtil.invokeLaterIfNeeded {
                Messages.showErrorDialog(project, error.cause?.message ?: error.message, "添加监视失败")
            }
        }
    }

    private fun addRegisterScope(reg: SvdRegister) {
        if (!readPolicy.mayPoll(reg)) return
        agentService?.addScopeVariable(reg.name, reg.address, reg.size, "unsigned", fixedAddress = true)
    }

    private fun refreshRegister(reg: SvdRegister) {
        if (!reg.canRead) return
        val device = svdDevice
        if (readPolicy.requiresExplicitRead(reg) && Messages.showYesNoDialog(
                project, "读取 ${reg.name} 可能改变硬件状态。执行一次读取？",
                "读取带副作用的寄存器", Messages.getWarningIcon(),
            ) != Messages.YES
        ) return
        if (!disposed && svdDevice === device) readRegisterBlocks(listOf(reg), explicit = true)
    }

    private fun promptEditRegisterValue(reg: SvdRegister) {
        val write = SvdRegisterWrite(reg)
        val problem = write.problem
        if (problem != null) {
            Messages.showInfoMessage(project, problem, "寄存器无法写入")
            return
        }
        val svc = agentService ?: return
        val device = svdDevice
        val epoch = svc.watchBindingEpoch
        val current = registerValues[reg.path]?.toULong()?.takeIf { readPolicy.mayPoll(reg) }
        val input = promptRegisterValue(
            "写入寄存器",
            buildString {
                append("${reg.name} @ 0x${reg.address.toString(16).uppercase(Locale.ROOT)}，请输入 ${reg.size * 8} 位总线写入值。")
                if (write.effects.isNotEmpty()) append("\n${write.effects.joinToString("、")}")
            },
            write.defaultWord(current),
            maxBits = (reg.size * 8).coerceIn(1, 64),
        ) ?: return
        val word = runCatching { write.validateWord(input) }.getOrElse {
            Messages.showErrorDialog(project, it.message, "寄存器写入值无效")
            return
        }
        if (write.effects.isNotEmpty() && Messages.showYesNoDialog(
                project, "向 ${reg.name} 写入 0x${word.toString(16)}？\n${write.effects.joinToString("、")}",
                "确认寄存器写入", Messages.getWarningIcon(),
            ) != Messages.YES
        ) return
        if (isCurrentAccess(device, svc, epoch)) {
            val mask = write.verificationMask(null, readPolicy.mayPoll(reg))
            completeRegisterWrite(reg, device, svc.writeMmio(reg.address, reg.size, mask, false, epoch,
                { isCurrentAccess(device, svc, epoch) }) { word })
        }
    }

    private fun promptEditField(reg: SvdRegister, field: SvdField) {
        val write = SvdRegisterWrite(reg)
        val canPoll = readPolicy.mayPoll(reg)
        write.fieldProblem(field, canPoll)?.let {
            Messages.showInfoMessage(project, it, "位域无法写入")
            return
        }
        val svc = agentService ?: return
        val device = svdDevice
        val epoch = svc.watchBindingEpoch
        val action = field.writeAction ?: reg.writeAction
        val currentField = if (canPoll && action == SvdWriteAction.MODIFY) {
            registerValues[reg.path]?.let(field::extractValue)?.toULong() ?: 0UL
        } else 0UL
        val hint = when {
            action == SvdWriteAction.MODIFY -> "请输入位域的新值。"
            action.unconditional -> "确认后，任意写入都会触发「${action.label}」。"
            else -> "${action.label}。掩码中的 1 表示要操作该位。"
        }
        val input = promptRegisterValue(
            "写入位域",
            "${reg.name}.${field.name} ${field.bitsText}\n$hint",
            currentField,
            maxBits = field.bitWidth.coerceIn(1, 64),
        ) ?: return
        if (!isCurrentAccess(device, svc, epoch)) return
        val mask = write.verificationMask(field, canPoll)
        val operation = svc.writeMmio(reg.address, reg.size, mask, write.needsCurrentForField(field), epoch,
            { isCurrentAccess(device, svc, epoch) }) { current -> write.wordForField(field, input, current, canPoll) }
        completeRegisterWrite(reg, device, operation)
    }

    private fun promptRegisterValue(title: String, message: String, initial: ULong, maxBits: Int): ULong? {
        val hexDigits = ((maxBits + 3) / 4).coerceIn(1, 16)
        val initialText = "0x${initial.toString(16).uppercase(Locale.ROOT)}"
        var parsedValue: ULong? = initial
        val dialog = object : DialogWrapper(project, true) {
            private val inputField = JBTextField(initialText, 24).apply {
                font = MonitorUiTokens.monoFont(java.awt.Font.PLAIN, 12f)
                emptyText.text = "支持十进制 (如 10)、0x 十六进制 (如 0x10)、0b 二进制 (如 0b1010)"
            }
            private val previewLabel = JBLabel().apply {
                font = MonitorUiTokens.monoFont(java.awt.Font.PLAIN, 11f)
            }

            init {
                this.title = title
                init()
                updatePreview()
                inputField.document.addDocumentListener(object : DocumentAdapter() {
                    override fun textChanged(e: javax.swing.event.DocumentEvent) = updatePreview()
                })
            }

            private fun updatePreview() {
                val parsed = MonitorUiTokens.parseUnsignedRegisterInput(inputField.text, maxBits)
                parsedValue = parsed
                if (parsed == null) {
                    previewLabel.foreground = MonitorUiTokens.errorForeground
                    previewLabel.text = "无效数值：请输入 $maxBits 位无符号数（十进制 / 0x 十六进制 / 0b 二进制）"
                    isOKActionEnabled = false
                } else {
                    val hexStr = "0x" + parsed.toString(16).uppercase(Locale.ROOT).padStart(hexDigits, '0')
                    val binStr = if (maxBits <= 16) "  |  Bin: 0b${parsed.toString(2).padStart(maxBits, '0')}" else ""
                    previewLabel.foreground = MonitorUiTokens.secondaryText
                    previewLabel.text = "解析预览 — Hex: $hexStr  |  Dec: $parsed$binStr"
                    isOKActionEnabled = true
                }
            }

            override fun getPreferredFocusedComponent(): javax.swing.JComponent = inputField

            override fun createCenterPanel(): javax.swing.JComponent {
                val root = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
                    border = JBUI.Borders.empty(4)
                }
                val msgArea = JBLabel("<html>${com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(message).replace("\n", "<br/>")}</html>")
                val hint = JBLabel("输入规则：默认十进制，0x 前缀表示十六进制，0b 前缀表示二进制（支持 _ 分隔）").apply {
                    font = JBFont.small()
                    foreground = MonitorUiTokens.secondaryText
                }
                val center = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                    add(inputField, BorderLayout.NORTH)
                    add(previewLabel, BorderLayout.CENTER)
                    add(hint, BorderLayout.SOUTH)
                }
                root.add(msgArea, BorderLayout.NORTH)
                root.add(center, BorderLayout.CENTER)
                return root
            }
        }
        return if (dialog.showAndGet()) parsedValue else null
    }

    private fun isCurrentAccess(device: SvdDevice?, svc: AgentService, epoch: Long): Boolean =
        !disposed && svdDevice === device && svc.watchBindingEpoch == epoch

    private fun completeRegisterWrite(reg: SvdRegister, device: SvdDevice?, operation: java.util.concurrent.CompletableFuture<TargetWriteVerification>) {
        operation.whenComplete { result, error ->
            UIUtil.invokeLaterIfNeeded {
                if (disposed || svdDevice !== device) return@invokeLaterIfNeeded
                if (error != null) {
                    Messages.showErrorDialog(project, error.cause?.message ?: error.message, "寄存器写入未确认")
                } else {
                    val value = result.bytes?.registerWord()?.toLong()
                    if (value == null) registerValues.remove(reg.path) else registerValues[reg.path] = value
                    updateBitfieldTable()
                    tree.repaint()
                    val level = if (result.state == VerificationState.MATCH) com.intellij.notification.NotificationType.INFORMATION
                        else com.intellij.notification.NotificationType.WARNING
                    agentService?.notify("${reg.path} · ${result.message()}", level)
                }
            }
        }
    }

    private fun updateBitfieldTableFor(reg: SvdRegister) {
        selectedRegister = reg
        val mayPoll = readPolicy.mayPoll(reg)
        val write = SvdRegisterWrite(reg)
        editRegButton.isEnabled = write.problem == null
        editRegButton.toolTipText = write.problem ?: "按寄存器宽度写入总线值"
        readRegButton.isEnabled = reg.canRead
        readRegButton.toolTipText = if (!reg.canRead) "SVD 不允许读取" else if (!mayPoll)
            "单次读取，可能改变目标状态" else "立即读取"
        addWatchButton.isEnabled = mayPoll
        addWatchButton.toolTipText = if (mayPoll) "添加到实时变量监视" else "此寄存器不参与周期读取"
        addScopeButton.isEnabled = mayPoll
        addScopeButton.toolTipText = if (mayPoll) "添加到示波器" else "此寄存器不参与周期读取"
        val curVal = registerValues[reg.path]
        val curHex = if (curVal != null) "0x%08X".format(Locale.ROOT, curVal) else "—"
        val resetHex = if (reg.resetValue != null) "0x%08X".format(Locale.ROOT, reg.resetValue) else "?"

        regNameLabel.text = "${reg.path.substringBefore("/")} / ${reg.name}"
        val metaText = "地址: 0x%08X  |  ${reg.size * 8} 位  |  访问: ${reg.access ?: "RW"}  |  复位: $resetHex  |  当前: $curHex".format(Locale.ROOT, reg.address)
        metaLabel.text = metaText
        metaLabel.toolTipText = metaText
        val readHint = when {
            !reg.canRead -> "不可读取"
            !mayPoll -> "仅读取一次 · 可能改变硬件状态"
            else -> null
        }
        descLabel.text = (listOfNotNull(readHint, reg.description) + write.effects).joinToString(" · ")
        descLabel.toolTipText = descLabel.text.takeIf(String::isNotBlank)
        descLabel.isVisible = descLabel.text.isNotBlank()

        bitfieldModel.rowCount = 0
        for (f in reg.fields) {
            val readable = curVal?.takeIf { reg.canReadField(f) }
            val fValStr = if (readable != null) "0x" + f.extractValue(readable).toULong().toString(16).uppercase(Locale.ROOT) else "—"
            val enumName = readable?.let(f::enumName)
            val action = f.writeAction ?: reg.writeAction
            val desc = listOfNotNull(enumName?.let { "[$it]" }, f.access,
                action.takeUnless { it == SvdWriteAction.MODIFY }?.label,
                f.readAction?.let { "读取有副作用" }, f.description).joinToString(" ")
            bitfieldModel.addRow(arrayOf(f.name, f.bitsText, fValStr, desc))
        }
        rightCardLayout.show(rightCardPanel, "DETAILS")
    }

    private fun updateBitfieldTable() {
        val node = tree.lastSelectedPathComponent as? RegisterTreeNode
        if (node != null) {
            updateBitfieldTableFor(node.register)
        } else {
            val reg = selectedRegister
            if (reg != null) {
                updateBitfieldTableFor(reg)
            }
        }
    }

    private fun openSvdFileChooser() {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
            .withFileFilter { f ->
                f.extension.equals("svd", ignoreCase = true) || f.extension.equals("xml", ignoreCase = true)
            }.apply {
                title = "选择 CMSIS-SVD 外设文件"
                description = "选择目标芯片的 CMSIS-SVD (.svd / .xml) 描述文件"
            }
        val chosen = FileChooser.chooseFile(descriptor, project, null) ?: return
        val file = File(chosen.path)
        settings?.update { s -> s.svdPath = file.absolutePath }
        loadSvdFile(file)
    }

    fun reloadSvd() {
        val path = settings?.svdPath ?: ""
        if (path.isNotBlank()) {
            val f = File(path)
            if (f.isFile) {
                loadSvdFile(f)
                return
            }
        }
        // 兜底全工程递归扫描是磁盘 IO，不能在 EDT 同步做（面板其余 IO 均已池化）
        ApplicationManager.getApplication().executeOnPooledThread {
            val autoFile = runCatching { SvdAutoLocator.locateSvdFile(project) }.getOrNull()
            UIUtil.invokeLaterIfNeeded {
                if (Disposer.isDisposed(this)) return@invokeLaterIfNeeded
                if (autoFile != null) {
                    loadSvdFile(autoFile)
                } else {
                    openSvdFileChooser()
                }
            }
        }
    }

    fun loadSvdFile(file: File) {
        val revision = ++svdLoadRevision
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val dev = SvdParser.parse(file)
                val policy = SvdRegisterReadPolicy(dev.peripherals.flatMap { it.registers })
                UIUtil.invokeLaterIfNeeded {
                    if (disposed || revision != svdLoadRevision) return@invokeLaterIfNeeded
                    svdDevice = dev
                    readPolicy = policy
                    registerValues.clear()
                    selectedRegister = null
                    rightCardLayout.show(rightCardPanel, "EMPTY")
                    deviceLabel.foreground = MonitorUiTokens.secondaryText
                    deviceLabel.text = "${dev.name} (${dev.peripherals.size} 外设)"
                    deviceLabel.toolTipText = "${file.absolutePath} - ${dev.description ?: ""}"
                    applyFilter(currentFilter)
                }
            } catch (e: Exception) {
                UIUtil.invokeLaterIfNeeded {
                    if (disposed || revision != svdLoadRevision) return@invokeLaterIfNeeded
                    deviceLabel.foreground = MonitorUiTokens.errorForeground
                    deviceLabel.text = "解析 SVD 失败: ${e.message}"
                    deviceLabel.toolTipText = e.message
                }
            }
        }
    }

    private fun applyFilter(filter: String) {
        currentFilter = filter.lowercase(Locale.ROOT)
        val dev = svdDevice ?: return

        treeRoot.removeAllChildren()
        for (p in dev.peripherals) {
            val pMatch = currentFilter.isEmpty() || p.name.lowercase(Locale.ROOT).contains(currentFilter)
            val pNode = PeripheralTreeNode(p)

            for (reg in p.registers) {
                val regMatch = pMatch || reg.name.lowercase(Locale.ROOT).contains(currentFilter)
                if (regMatch) {
                    pNode.add(RegisterTreeNode(reg))
                }
            }

            if (pNode.childCount > 0) {
                treeRoot.add(pNode)
            }
        }

        treeModel.reload()
        if (currentFilter.isNotEmpty()) {
            // 搜索过滤时倒序展开所有匹配父节点（正序展开会动态增加 rowCount，漏展开后半部分）
            for (i in tree.rowCount - 1 downTo 0) {
                tree.expandRow(i)
            }
        }
    }

    /** 收集树中当前可见（父级展开）的寄存器节点 */
    fun visibleRegisters(): List<SvdRegister> {
        val out = mutableListOf<SvdRegister>()
        val root = treeRoot
        for (i in 0 until root.childCount) {
            val pNode = root.getChildAt(i) as? PeripheralTreeNode ?: continue
            val pPath = TreePath(arrayOf(root, pNode))
            if (!tree.isExpanded(pPath)) continue

            for (j in 0 until pNode.childCount) {
                val rNode = pNode.getChildAt(j) as? RegisterTreeNode ?: continue
                out.add(rNode.register)
            }
        }
        return out
    }

    /** 单次立即刷新所有可见寄存器 */
    fun refreshVisible() {
        val visible = visibleRegisters()
        if (visible.isNotEmpty()) {
            readRegisterBlocks(visible)
        }
    }

    /** 自动动态刷新（满足条件的寄存器） */
    fun refreshAuto() {
        // 工具窗不可见时暂停轮询，不再空发 readMem
        if (!isShowing()) return
        if (!autoRefreshAll && autoRefreshPaths.isEmpty()) return
        val visible = visibleRegisters()
        val targets = if (autoRefreshAll) {
            visible
        } else {
            visible.filter { autoRefreshPaths.contains(it.path) }
        }
        if (targets.isNotEmpty()) {
            readRegisterBlocks(targets)
        }
    }

    /** 批量只读相邻、同宽且可安全轮询的寄存器。显式读取最多访问一个寄存器。 */
    private fun readRegisterBlocks(regs: List<SvdRegister>, explicit: Boolean = false) {
        val svc = agentService ?: return
        val blocks = readPolicy.plan(regs, explicit)
        if (blocks.isEmpty() || (!explicit && !bulkReadPending.compareAndSet(false, true))) return
        val device = svdDevice
        val epoch = svc.watchBindingEpoch
        val reads = blocks.map { block ->
            svc.readMmio(block.address, block.width, block.count).whenComplete { bytes, error ->
                UIUtil.invokeLaterIfNeeded {
                    if (!isCurrentAccess(device, svc, epoch)) return@invokeLaterIfNeeded
                    if (error != null) {
                        readFailCount.incrementAndGet()
                        statusLabel.toolTipText = error.cause?.message ?: error.message
                        if (explicit) Messages.showErrorDialog(project, statusLabel.toolTipText, "寄存器读取失败")
                    } else {
                        readFailCount.set(0)
                        statusLabel.toolTipText = null
                        for (reg in block.registers) {
                            registerValues[reg.path] = decodeRegister(bytes, (reg.address - block.address).toInt(), reg.size)
                        }
                        tree.repaint()
                        updateBitfieldTable()
                    }
                    updateStatusLabel()
                }
            }
        }
        if (!explicit) java.util.concurrent.CompletableFuture.allOf(*reads.toTypedArray()).whenComplete { _, _ ->
            bulkReadPending.set(false)
        }
    }

    private fun decodeRegister(bytes: ByteArray, offset: Int, width: Int): Long {
        var value = 0L
        for (i in 0 until width) value = value or ((bytes[offset + i].toLong() and 0xFF) shl (i * 8))
        return value
    }

    /** 同步/重启动态刷新定时器 */
    fun syncTimer() {
        refreshTimer?.stop()
        refreshTimer = null

        if (disposed || project.isDisposed) return
        val hasTargets = autoRefreshAll || autoRefreshPaths.isNotEmpty()
        if (!hasTargets) return
        // 仅在引擎处于运行态时启动定时 MMIO 轮询，断连或暂停态禁止空转轮询风暴
        if (agentService?.engineState != "running") return

        val interval = (1000 / autoRefreshFreq.coerceIn(1, 10)).coerceIn(100, 2000)
        refreshTimer = Timer(interval) {
            if (disposed || project.isDisposed) {
                refreshTimer?.stop()
                refreshTimer = null
                return@Timer
            }
            refreshAuto()
        }.apply {
            isRepeats = true
            start()
        }
    }

    override fun dispose() {
        disposed = true
        refreshTimer?.stop()
        refreshTimer = null
        stateListenerRemover?.invoke()
        stateListenerRemover = null
    }

    // ---------- 树节点与渲染器 ----------

    class PeripheralTreeNode(val peripheral: SvdPeripheral) : DefaultMutableTreeNode(peripheral)
    class RegisterTreeNode(val register: SvdRegister) : DefaultMutableTreeNode(register)

    private inner class RegisterTreeCellRenderer : TreeCellRenderer {
        private val regPanel = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            isOpaque = false
        }
        private val autoCheckBox = JBCheckBox().apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 2)
        }
        private val coloredComponent = SimpleColoredComponent().apply {
            isOpaque = false
            iconTextGap = JBUI.scale(4)
        }

        init {
            regPanel.add(autoCheckBox, BorderLayout.WEST)
            regPanel.add(coloredComponent, BorderLayout.CENTER)
        }

        override fun getTreeCellRendererComponent(
            tree: JTree, value: Any, selected: Boolean, expanded: Boolean,
            leaf: Boolean, row: Int, hasFocus: Boolean
        ): Component {
            val regularAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            val boldAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            val grayAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            val graySmallAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            val grayItalicAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)

            fun applySelectionColors() {
                if (selected) {
                    regPanel.isOpaque = true
                    regPanel.background = UIUtil.getTreeSelectionBackground(hasFocus)
                    coloredComponent.foreground = UIUtil.getTreeSelectionForeground(hasFocus)
                } else {
                    regPanel.isOpaque = false
                    coloredComponent.foreground = tree.foreground
                }
            }

            when (value) {
                is PeripheralTreeNode -> {
                    autoCheckBox.isVisible = false
                    coloredComponent.clear()
                    // 彻底移除文件夹图标，使用纯净的 IDE 折叠三角 Handles
                    coloredComponent.icon = null
                    val p = value.peripheral
                    coloredComponent.append(p.name, boldAttr)
                    coloredComponent.append("  0x%08X".format(Locale.ROOT, p.baseAddress), grayAttr)
                    coloredComponent.append(" (${p.registers.size})", graySmallAttr)
                    if (!p.description.isNullOrBlank()) {
                        coloredComponent.append(" - ${p.description}", grayItalicAttr)
                    }
                    applySelectionColors()
                    return regPanel
                }
                is RegisterTreeNode -> {
                    val reg = value.register
                    val mayPoll = readPolicy.mayPoll(reg)
                    val isChecked = mayPoll && isAutoRefresh(reg.path)
                    autoCheckBox.isVisible = true
                    autoCheckBox.isEnabled = mayPoll
                    autoCheckBox.isSelected = isChecked
                    autoCheckBox.toolTipText = when {
                        !mayPoll -> "此寄存器不参与周期读取"
                        isChecked -> "已开启动态自动刷新"
                        else -> "点击开启此寄存器动态自动刷新"
                    }

                    coloredComponent.clear()
                    // 移除冗余图标，对标独立软件：复选框 + 寄存器名 + 地址 + 实时值
                    coloredComponent.icon = null
                    coloredComponent.append(reg.name, regularAttr)
                    if (!mayPoll) coloredComponent.append(if (reg.canRead) " [手动读]" else " [不可读]", graySmallAttr)
                    coloredComponent.append("  0x%08X".format(Locale.ROOT, reg.address), grayAttr)

                    val curVal = registerValues[reg.path]
                    if (curVal != null) {
                        val valAttr = MonitorUiTokens.selectionAwareAttributes(
                            selected,
                            hasFocus,
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, MonitorUiTokens.registerValueForeground),
                        )
                        coloredComponent.append(" = 0x%08X".format(Locale.ROOT, curVal), valAttr)
                    } else {
                        coloredComponent.append(" = —", grayAttr)
                    }

                    if (!reg.description.isNullOrBlank()) {
                        coloredComponent.append("  (${reg.description})", grayItalicAttr)
                    }

                    applySelectionColors()
                    return regPanel
                }
                else -> {
                    autoCheckBox.isVisible = false
                    coloredComponent.clear()
                    coloredComponent.icon = null
                    coloredComponent.append(value.toString(), regularAttr)
                    applySelectionColors()
                    return regPanel
                }
            }
        }
    }
}
