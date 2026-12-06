package org.embedded.monitor.watch

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionToolbarPosition
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.SymbolNode
import org.embedded.monitor.agent.VerificationState
import org.embedded.monitor.cmake.ElfAutoResolver
import org.embedded.monitor.cmake.ElfMemoryDialog
import org.embedded.monitor.settings.EmbeddedMonitorSettings
import org.embedded.monitor.settings.PersistedTuningItem
import org.embedded.monitor.ui.MonitorUiTokens
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CompletableFuture
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTree
import javax.swing.Timer
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeCellRenderer
import javax.swing.tree.TreeNode
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel
import kotlin.math.roundToInt

class LiveWatchToolWindowFactory : ToolWindowFactory {
    override fun shouldBeAvailable(project: Project): Boolean = true

    override fun init(toolWindow: ToolWindow) {
        toolWindow.stripeTitle = "实时变量监视"
        toolWindow.title = "实时变量监视"
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.stripeTitle = "实时变量监视"
        toolWindow.title = "实时变量监视"
        val panel = LiveWatchPanel(project)
        val content = com.intellij.ui.content.ContentFactory.getInstance().createContent(panel, "实时变量监视", false)
        Disposer.register(content, panel)
        toolWindow.contentManager.addContent(content)
    }
}

/**
 * 监视列表行模型数据（保留以保证历史测试与数据兼容性）。
 */
data class WatchRow(
    val key: String,
    val entryId: String,
    val depth: Int,
    val node: SymbolNode,
    val isTop: Boolean,
    val hasChildren: Boolean,
    var expanded: Boolean,
    val entry: WatchItem,
    val fullPath: String = "",
)

/**
 * 树节点数据。
 */
data class WatchNodeData(
    val entryId: String,
    val expr: String,
    val node: SymbolNode,
    val fullPath: String,
    val isTop: Boolean,
    var autoRefresh: Boolean,
    val entry: WatchItem,
)

/**
 * 实时监视树节点：支持顶层变量及嵌套结构体/数组/指针子成员。
 */
class LiveWatchTreeNode(data: WatchNodeData) : DefaultMutableTreeNode(data) {
    val data: WatchNodeData get() = userObject as WatchNodeData
    val name: String get() = if (data.isTop) data.expr else data.node.name
    val typeName: String get() = data.node.typeName.ifEmpty { data.node.encoding }
    val address: Long get() = data.node.address
    val size: Int get() = data.node.size
    val encoding: String get() = data.node.encoding
    val isPointer: Boolean get() = data.node.isPointer || data.node.encoding.equals("pointer", ignoreCase = true)
    val isComposite: Boolean get() = (data.node.encoding.equals("composite", ignoreCase = true) || data.node.members.isNotEmpty()) && !isPointer

    var cachedBytes: ByteArray? = null
    var isNullPtr: Boolean = false
    var pointerAddress: Long? = null
    var physicalAddress: Long = 0L

    internal fun clearSample() {
        cachedBytes = null
        pointerAddress = null
        physicalAddress = 0
        isNullPtr = false
    }

    // CLion 求值子树专用（entry.evalOnly 为真时）：子节点的平台 XValue（嵌套展开）
    // 与呈现文本由懒展开填充；顶层节点的值文本在 entry.evalValue
    var evalXValue: Any? = null
    var evalValueText: String? = null
    var evalTypeText: String? = null
    var evalHasChildren: Boolean = true
    /** 懒展开在飞标志（仅 EDT 读写）：childCount>0 守卫在异步插入落地前无效，
     *  快速 折叠→再展开 会并发发起两次 computeChildren 并重复插入同一批子项 */
    var evalExpandInFlight: Boolean = false

    /**
     * 展开手柄可见性由本方法决定（DefaultTreeModel 默认 asksAllowsChildren=false
     * 直接查询 node.isLeaf）：ELF 节点维持原语义（无成员即叶子）；求值节点在
     * 可能含子项时必须报告"非叶子"，否则 childCount==0 会被判为叶子、展开手柄
     * 根本不出现（真机实测 2026-09-29：类型能显示但无法展开的根因）。
     */
    private val isPlatformEvalChild: Boolean
        get() = evalXValue != null || evalValueText != null || evalTypeText != null

    override fun isLeaf(): Boolean = when {
        // 求值型顶层：有求值结果且可能含子项 → 可展开
        data.entry.evalOnly && data.isTop -> data.entry.evalValue == null || !evalHasChildren
        // 平台求值子节点（computeChildren 懒展开产物，无内存地址，携带平台 XValue）
        data.entry.evalOnly && isPlatformEvalChild -> !evalHasChildren
        // 混合升级的 ELF 成员节点（真实地址，走标准字节渲染）：标准语义
        else -> data.node.members.isEmpty()
    }
}

/**
 * 实时变量树数据切片与动态指针解引用处理器。
 * 抽离为纯对象以支持独立单元测试与深层指针多层切片解引用。
 */
object LiveWatchTreeUpdater {
    @JvmOverloads
    fun updateChildBytesRecursively(
        node: LiveWatchTreeNode,
        currentBytes: ByteArray?,
        baseAddress: Long,
        isNullPtr: Boolean,
        parentPtrAddress: Long?,
        dynamicTargets: MutableList<AgentService.DynamicWatchTarget>,
        isExpanded: (LiveWatchTreeNode) -> Boolean,
        watchValueProvider: (String) -> ByteArray?,
        onNodeChanged: ((LiveWatchTreeNode) -> Unit)? = null,
    ) {
        val oldBytes = node.cachedBytes
        val oldIsNull = node.isNullPtr
        val oldPtrAddr = node.pointerAddress
        val oldPhysAddr = node.physicalAddress

        fun checkNotifyChanged() {
            val changed = (oldIsNull != node.isNullPtr) ||
                (oldPtrAddr != node.pointerAddress) ||
                (oldPhysAddr != node.physicalAddress) ||
                !oldBytes.contentEquals(node.cachedBytes)
            if (changed) {
                onNodeChanged?.invoke(node)
            }
        }

        node.isNullPtr = isNullPtr
        if (isNullPtr) {
            node.cachedBytes = null
            node.pointerAddress = null
            node.physicalAddress = 0L
            checkNotifyChanged()
            for (j in 0 until node.childCount) {
                val sub = node.getChildAt(j) as? LiveWatchTreeNode ?: continue
                updateChildBytesRecursively(sub, null, 0L, isNullPtr = true, parentPtrAddress = null, dynamicTargets = dynamicTargets, isExpanded = isExpanded, watchValueProvider = watchValueProvider, onNodeChanged = onNodeChanged)
            }
            return
        }

        // 计算当前节点的物理内存地址（用于示波器、写内存及查看数组）
        node.physicalAddress = if (node.data.isTop) {
            node.data.entry.address
        } else if (parentPtrAddress != null && parentPtrAddress >= 0x1000L) {
            parentPtrAddress + node.address
        } else {
            node.address
        }

        // 1. 获取本节点自身切片 cachedBytes（若传入数据为空，保留现有有效缓存避免闪烁）
        if (currentBytes != null && currentBytes.isNotEmpty()) {
            if (node.data.isTop) {
                node.cachedBytes = currentBytes
            } else {
                val offset = (node.address - baseAddress).toInt()
                val size = node.size
                if (offset >= 0 && size > 0 && offset + size <= currentBytes.size) {
                    node.cachedBytes = currentBytes.copyOfRange(offset, offset + size)
                } else {
                    node.cachedBytes = null
                }
            }
        }

        // 2. 指针节点处理
        if (node.isPointer) {
            val chunk = node.cachedBytes
            if (chunk != null && chunk.size >= 4) {
                val ptrAddr = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                val ptrAddrChanged = (node.pointerAddress != null && node.pointerAddress != ptrAddr)
                node.pointerAddress = ptrAddr
                if (ptrAddr == 0L || ptrAddr < 0x1000L) {
                    // 空指针或非法低地址：子成员标记为 isNullPtr，不注册采样，防御非法低地址
                    checkNotifyChanged()
                    for (j in 0 until node.childCount) {
                        val sub = node.getChildAt(j) as? LiveWatchTreeNode ?: continue
                        updateChildBytesRecursively(sub, null, 0L, isNullPtr = true, parentPtrAddress = null, dynamicTargets = dynamicTargets, isExpanded = isExpanded, watchValueProvider = watchValueProvider, onNodeChanged = onNodeChanged)
                    }
                    return
                }

                checkNotifyChanged()

                // ptrAddr >= 0x1000L：检查树节点是否处于展开状态
                if (isExpanded(node)) {
                    val pointeeSize = if (node.data.node.pointeeSize > 0) {
                        node.data.node.pointeeSize
                    } else {
                        val maxMember = node.data.node.members.maxOfOrNull { (it.address + it.size).toInt() } ?: 0
                        maxMember.coerceAtLeast(4)
                    }.coerceIn(1, 4096)

                    val targetId = "ptr_0x%08X".format(Locale.ROOT, ptrAddr)
                    dynamicTargets.add(
                        AgentService.DynamicWatchTarget(
                            id = targetId,
                            address = ptrAddr,
                            size = pointeeSize,
                            autoRefresh = node.data.entry.autoRefresh,
                        )
                    )

                    val pointedBytes = watchValueProvider(targetId)
                    for (j in 0 until node.childCount) {
                        val sub = node.getChildAt(j) as? LiveWatchTreeNode ?: continue
                        // 若指针指向地址改变，子成员及深层后代旧数据必须失效清空；若未变且 pointedBytes 为空，则保持子节点缓存防闪烁
                        if (ptrAddrChanged) {
                            sub.cachedBytes = null
                            clearDescendantsCachedBytes(sub)
                        }
                        updateChildBytesRecursively(
                            node = sub,
                            currentBytes = pointedBytes,
                            baseAddress = 0L, // 指针子成员以 0L 为基准相对偏移切片
                            isNullPtr = false,
                            parentPtrAddress = ptrAddr,
                            dynamicTargets = dynamicTargets,
                            isExpanded = isExpanded,
                            watchValueProvider = watchValueProvider,
                            onNodeChanged = onNodeChanged,
                        )
                    }
                } else {
                    // 指针未展开：不发起深层采样以节省带宽，子成员清空缓存
                    for (j in 0 until node.childCount) {
                        val sub = node.getChildAt(j) as? LiveWatchTreeNode ?: continue
                        sub.cachedBytes = null
                        clearDescendantsCachedBytes(sub)
                        updateChildBytesRecursively(sub, null, 0L, isNullPtr = false, parentPtrAddress = ptrAddr, dynamicTargets = dynamicTargets, isExpanded = isExpanded, watchValueProvider = watchValueProvider, onNodeChanged = onNodeChanged)
                    }
                }
            } else {
                node.pointerAddress = null
                checkNotifyChanged()
                for (j in 0 until node.childCount) {
                    val sub = node.getChildAt(j) as? LiveWatchTreeNode ?: continue
                    sub.cachedBytes = null
                    clearDescendantsCachedBytes(sub)
                    updateChildBytesRecursively(sub, null, 0L, isNullPtr = false, parentPtrAddress = null, dynamicTargets = dynamicTargets, isExpanded = isExpanded, watchValueProvider = watchValueProvider, onNodeChanged = onNodeChanged)
                }
            }
            return
        }

        checkNotifyChanged()

        // 3. 非指针结构体/复合节点：子成员继续从当前 currentBytes 切片，基准地址仍为 baseAddress
        for (j in 0 until node.childCount) {
            val sub = node.getChildAt(j) as? LiveWatchTreeNode ?: continue
            updateChildBytesRecursively(sub, currentBytes, baseAddress, isNullPtr = false, parentPtrAddress = parentPtrAddress, dynamicTargets = dynamicTargets, isExpanded = isExpanded, watchValueProvider = watchValueProvider, onNodeChanged = onNodeChanged)
        }
    }

    private fun clearDescendantsCachedBytes(parent: LiveWatchTreeNode) {
        for (j in 0 until parent.childCount) {
            val child = parent.getChildAt(j) as? LiveWatchTreeNode ?: continue
            child.cachedBytes = null
            clearDescendantsCachedBytes(child)
        }
    }
}

/**
 * CLion 原生样式的树形渲染器：`[Checkbox] [Icon] name = {Type} value`。
 * 在每个变量的前面展示精致复选框，方便随时勾选/取消勾选，且与 UI 完美融合。
 */
class LiveWatchTreeCellRenderer @JvmOverloads constructor(
    private val service: AgentService? = null,
    private val freqProvider: () -> Int = { 5 },
) : TreeCellRenderer {
    private val panel = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.empty(1, 2, 1, 2)
    }
    private val checkBox = JBCheckBox().apply {
        isOpaque = false
        margin = JBUI.insets(0, 0, 0, 0)
    }
    private val colored = object : SimpleColoredComponent() {
        init {
            isOpaque = false
            iconTextGap = JBUI.scale(4)
            setPaintFocusBorder(false)
        }
    }

    init {
        panel.add(checkBox, BorderLayout.WEST)
        panel.add(colored, BorderLayout.CENTER)
    }

    override fun getTreeCellRendererComponent(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean,
    ): Component {
        val treeNode = value as? LiveWatchTreeNode ?: return panel
        val data = treeNode.data
        val node = data.node
        val suspended = service?.watchBindingsSuspended == true

        val freq = freqProvider()
        // 1. 复选框状态：仅顶层变量展示复选框，子成员隐藏（保持左侧干净自然缩进）
        if (data.isTop) {
            checkBox.isVisible = true
            checkBox.isSelected = data.autoRefresh
            checkBox.toolTipText = if (data.autoRefresh) "运行时自动刷新 (${freq}Hz) - 单击禁用" else "仅暂停时刷新 - 单击启用 ${freq}Hz 自动刷新"
        } else {
            checkBox.isVisible = false
        }

        // 2. 节点图标与彩色文本
        colored.clear()
        val regularAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        val grayAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.GRAY_ATTRIBUTES)
        val grayedAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        val errorAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.ERROR_ATTRIBUTES)

        // CLion 求值型监视子树：无内存地址，展示 IDE 调试器求值结果。
        // 顶层显示表达式与求值文本；懒展开的子节点显示成员名与各自呈现文本
        // 平台求值子节点 = 懒展开产物（携带平台 XValue）；混合升级的 ELF 成员
        // 节点有真实地址与字节，必须走标准渲染（按内存偏移显示实时值）
        val isPlatformEvalChild = data.entry.evalOnly && !data.isTop && treeNode.evalXValue != null
        if ((data.isTop || isPlatformEvalChild) && data.entry.evalOnly) {
            colored.icon = AllIcons.Debugger.EvaluateExpression
            colored.append(treeNode.name, regularAttr)
            if (data.isTop) {
                colored.append("  [CLion 求值]", grayAttr)
            }
            val v = if (suspended) null else if (data.isTop) data.entry.evalValue else treeNode.evalValueText
            if (!data.isTop) {
                treeNode.evalTypeText?.let {
                    colored.append(" {$it}", grayAttr)
                }
            }
            colored.append(" = ", regularAttr)
            when {
                suspended -> colored.append("…", grayedAttr)
                v == null -> colored.append(
                    if (service?.engineState == "halted") "…" else "待断点求值",
                    grayedAttr,
                )
                v.startsWith("<") -> colored.append(v, errorAttr)
                else -> colored.append(v, regularAttr)
            }
            // 混合升级：指针结果已固定地址实时监视（运行时按地址持续读取）
            if (!suspended && data.isTop && data.entry.address >= 0x1000L) {
                val liveBytes = treeNode.cachedBytes
                val isComposite = data.node.members.isNotEmpty()
                if (!isComposite && liveBytes != null && liveBytes.isNotEmpty()) {
                    val live = WatchValueFormatter.formatNativeValue(data.node, liveBytes)
                    if (live.isNotEmpty()) {
                        colored.append("  [实时 $live]", regularAttr)
                    }
                }
                colored.append(
                    "  [实时 @ 0x%08X]".format(java.util.Locale.ROOT, data.entry.address),
                    grayedAttr,
                )
            }
            panel.toolTipText = if (suspended) {
                "${data.fullPath} · 等待固件符号同步"
            } else if (data.isTop) {
                "${data.expr} · 由 CLion 原生调试器求值（复用 IDE 的 GDB）；" +
                    if (data.entry.address >= 0x1000L) "已升级为固定地址实时监视，运行时持续读取 0x%08X，下次断点自动重求值地址"
                        .format(java.util.Locale.ROOT, data.entry.address)
                    else "仅断点暂停时刷新；结构体/指针类结果可展开"
            } else {
                "${treeNode.name} · ${treeNode.evalTypeText ?: ""} · 由 CLion 原生调试器求值"
            }
            if (selected) {
                panel.isOpaque = true
                panel.background = UIUtil.getTreeSelectionBackground(hasFocus)
                colored.foreground = UIUtil.getTreeSelectionForeground(hasFocus)
            } else {
                panel.isOpaque = false
                colored.foreground = tree.foreground
            }
            return panel
        }
        colored.icon = when {
            treeNode.isPointer -> AllIcons.Nodes.Annotationtype
            treeNode.isComposite -> AllIcons.Nodes.Class
            data.isTop -> AllIcons.Debugger.Watch
            else -> AllIcons.Debugger.Db_primitive
        }

        colored.append(treeNode.name, regularAttr)
        colored.append(" = ", regularAttr)

        val fmtOverride = service?.watchFormatOverride(data.fullPath)
        val typeDisplay = WatchValueFormatter.overrideDisplayType(treeNode.typeName, fmtOverride)
        colored.append("{$typeDisplay}", grayAttr)

        // 指针节点显示当前指向:g_chassis_ptr._ctx.* 与 g_chassis_ctx_ptr.* 这类同名成员子树一眼可辨
        if (!suspended && treeNode.isPointer && (treeNode.pointerAddress ?: 0L) >= 0x1000L) {
            colored.append("  → 0x%08X".format(Locale.ROOT, treeNode.pointerAddress), grayedAttr)
        }

        if (!suspended && treeNode.isNullPtr) {
            colored.append(" <nullptr>", grayAttr)
        } else if (!treeNode.isComposite || treeNode.isPointer || treeNode.childCount == 0) {
            val bytes = treeNode.cachedBytes.takeUnless { suspended }
            val valText = if (bytes != null && bytes.isNotEmpty()) {
                WatchValueFormatter.formatNativeValue(node, bytes, fmtOverride)
            } else {
                when (service?.engineState) {
                    "running", "halted" -> "…"
                    else -> ""
                }
            }
            if (valText.isNotEmpty()) {
                colored.append(" $valText", regularAttr)
            }
        }

        // 3. 选中背景与前景色无缝融合
        if (selected) {
            panel.isOpaque = true
            panel.background = UIUtil.getTreeSelectionBackground(hasFocus)
            colored.foreground = UIUtil.getTreeSelectionForeground(hasFocus)
        } else {
            panel.isOpaque = false
            colored.foreground = tree.foreground
        }

        val autoRefreshNote = if (data.autoRefresh) "运行时自动刷新 (${freq}Hz)" else "仅暂停时刷新"
        val effectiveAddr = if (treeNode.physicalAddress >= 0x1000L) treeNode.physicalAddress else treeNode.address
        panel.toolTipText = if (suspended) "${data.fullPath} · 等待固件符号同步"
            else data.entry.bindingIssue
                ?: "${data.fullPath}: ${treeNode.typeName} @ 0x%08X (${treeNode.size} B) · $autoRefreshNote"
                .format(Locale.ROOT, effectiveAddr)

        return panel
    }
}

/**
 * 实时变量监视面板：对标 CLion 原生 Watches 调试界面。
 * 包含：顶部内联求值输入栏 + 左侧垂直原生工具条 + 原生树形监视视窗 + 底部紧凑状态条。
 */
class LiveWatchPanel(
    private val project: Project,
    private val rememberedExpansions: MutableSet<String>? = null,
) : JBPanel<LiveWatchPanel>(BorderLayout()), Disposable {

    private val service = AgentService.getInstance(project)
    private val settings get() = EmbeddedMonitorSettings.getInstance(project)
    private val dynamicTargetOwner = Any()

    var watchRefreshFreq: Int = runCatching {
        EmbeddedMonitorSettings.snapWatchFreq(EmbeddedMonitorSettings.getInstance(project).watchRefreshFreq)
    }.getOrDefault(5)
        private set

    val freqCombo = JComboBox(EmbeddedMonitorSettings.VALID_WATCH_FREQS.map { "$it Hz" }.toTypedArray())

    /** 数据来源被动指示（V1.2.90 移除切换下拉）：源切换统一在示波器面板
     *  操作——监视值仅来自 SWD（调试态）/RTT 插帧，UART 源下监视列表
     *  不刷新，此处只做**状态可见**（解释"为何监视不刷新"），不提供交互。 */
    private val sourceIndicator = JBLabel("数据源: SWD").apply {
        font = MonitorUiTokens.labelFont(java.awt.Font.PLAIN, 10.5f)
        foreground = MonitorUiTokens.secondaryText
        toolTipText = "当前监视数据来源（在示波器面板切换）：SWD 轮询（含 RTT 源下的" +
                "帧流插帧推送——同属调试通路）。UART 源仅承载示波/日志，监视列表" +
                "不刷新——需要监视请切换到 SWD 源并启动调试。"
    }

    private fun sourceDisplayName(kind: String): String = when (kind) {
        "rtt" -> "RTT (调试通路)"
        "uart" -> "UART (示波/日志)"
        else -> "SWD"
    }

    private val rootNode = DefaultMutableTreeNode("Root")
    private val treeModel = DefaultTreeModel(rootNode)
    private val tree = Tree(treeModel)
    private var pendingExpansions = rememberedExpansions?.toSet()

    private val evaluateField = JBTextField()
    // ---- DWT 数据观察点控件（后端 DWT 比较器，读/写访问即停）----
    // **必须声明在 init 块之前**：buildBottomStatus() 在 init 中被调用，
    // Kotlin 属性按源码顺序初始化，放后面会在构造时 NPE（V1.2.49 实测整窗空白）
    private val dwtCountLabel = JBLabel("观察点 0").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
        toolTipText = "当前武装的 DWT 数据观察点数量（右键变量可添加，最多 8 个，以芯片 DWT 比较器数量为准）"
    }
    private val dwtClearButton = JButton("清除观察点").apply {
        font = JBFont.small()
        toolTipText = "清除全部 DWT 数据观察点（恢复自由运行）"
        isVisible = false
        addActionListener {
            val count = service.dwtWatchpoints.size
            if (count == 0) return@addActionListener
            if (Messages.showYesNoDialog(
                    project,
                    "确认清除全部 $count 个 DWT 数据观察点并恢复目标运行？",
                    "清除 DWT 数据观察点",
                    Messages.getQuestionIcon(),
                ) != Messages.YES
            ) return@addActionListener
            service.clearAllDwtWatchpointsAsync().whenComplete { ok, _ ->
                if (ok == true) {
                    service.resumeTargetAsync()
                    service.notify("已清除全部 DWT 数据观察点，目标机恢复运行", com.intellij.notification.NotificationType.INFORMATION)
                }
                UIUtil.invokeLaterIfNeeded {
                    if (!project.isDisposed && !Disposer.isDisposed(this@LiveWatchPanel)) {
                        updateDwtControls()
                    }
                }
            }
        }
    }
    private val dwtResumeButton = JButton("继续运行").apply {
        font = JBFont.small()
        toolTipText = "恢复目标机运行（观察点命中后）"
        isVisible = false
        addActionListener { service.resumeTargetAsync() }
    }
    private val statusLabel = JBLabel("就绪")

    init {
        sourceIndicator.text = "数据源: ${sourceDisplayName(settings.scopeSource)}"
        // 被动跟随：示波器面板切换源时更新指示文本（无交互、不回写设置）
        service.addScopeSourceListener(this) { kind ->
            sourceIndicator.text = "数据源: ${sourceDisplayName(kind)}"
        }
    }

    private val uiTimer = Timer((1000.0 / watchRefreshFreq).roundToInt()) { tick() }
    private var elfCheckCounter = 0

    private var cachedItemIds: List<String> = emptyList()
    private var cachedStructureRevision: Long = -1
    private var cachedWatchBindingEpoch: Long = -1

    private val watchDataListener: () -> Unit = {
        ApplicationManager.getApplication().invokeLater {
            // 面板不可见时跳过树遍历/重绘（数据仍在 service 缓冲，显示后由
            // tick 自然刷新）——这是最高频的 EDT 刷新路径，与 Scope/Register
            // 面板的 isShowing 守卫保持一致
            if (!Disposer.isDisposed(this) && isShowing()) {
                refreshWatchTree()
                updateStatusLabel(service.engineState)
            }
        }
    }

    init {
        border = JBUI.Borders.empty(2)

        runCatching {
            watchRefreshFreq = EmbeddedMonitorSettings.snapWatchFreq(settings.watchRefreshFreq)
        }

        freqCombo.apply {
            selectedItem = "$watchRefreshFreq Hz"
            toolTipText = "实时变量刷新频率（2Hz / 5Hz / 10Hz / 15Hz）"
            isFocusable = false
            addActionListener {
                val selected = selectedItem?.toString()?.substringBefore(" ")?.toIntOrNull() ?: 5
                val snapped = EmbeddedMonitorSettings.snapWatchFreq(selected)
                if (snapped != watchRefreshFreq) {
                    setWatchRefreshFreq(snapped)
                }
            }
        }

        val initialInterval = (1000.0 / watchRefreshFreq).roundToInt().coerceIn(66, 500)
        uiTimer.delay = initialInterval
        uiTimer.initialDelay = initialInterval

        add(buildCenter(), BorderLayout.CENTER)
        add(buildBottomStatus(), BorderLayout.SOUTH)

        setupTreeInteraction()

        service.addWatchDataListener(watchDataListener)
        uiTimer.start()
        addHierarchyListener { event ->
            if (event.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && !isShowing) {
                service.releaseDynamicWatchTargets(dynamicTargetOwner)
            }
        }
        // 首次打开：自动探测 ELF 并拉起 agent
        ApplicationManager.getApplication().executeOnPooledThread {
            service.autoDetectElf()
        }
    }

    /** 动态调节监视刷新频率（仅支持 2Hz / 5Hz / 10Hz / 15Hz），同步更新后端采样与 UI 刷新定时器。 */
    fun setWatchRefreshFreq(freq: Int) {
        val snapped = EmbeddedMonitorSettings.snapWatchFreq(freq)
        watchRefreshFreq = snapped
        if (freqCombo.selectedItem != "$snapped Hz") {
            freqCombo.selectedItem = "$snapped Hz"
        }
        settings.update { s -> s.watchRefreshFreq = snapped }
        service.setWatchFreq(snapped.toDouble())
        val intervalMs = (1000.0 / snapped).roundToInt().coerceIn(66, 500)
        uiTimer.delay = intervalMs
        uiTimer.initialDelay = intervalMs
        uiTimer.restart()
        updateStatusLabel(service.engineState)
        tree.repaint()
    }

    /**
     * 顶部内联求值输入栏：支持「对表达式求值(Enter)或添加监视(Ctrl+Shift+Enter)」。
     */
    private fun buildEvaluateBar(): JComponent {
        // 窄右侧栏防挤压：第一行放数据源与刷新率元信息，第二行给求值输入框全宽空间
        val container = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            border = JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0)
            background = UIUtil.getTreeBackground()
        }

        val metaRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(3, 6, 2, 6)
            add(sourceIndicator, BorderLayout.WEST)
            val freqBox = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                isOpaque = false
                add(JBLabel("刷新").apply {
                    font = MonitorUiTokens.labelFont(java.awt.Font.PLAIN, 10.5f)
                    foreground = MonitorUiTokens.secondaryText
                })
                add(freqCombo)
            }
            add(freqBox, BorderLayout.EAST)
        }

        val inputRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0)
        }

        evaluateField.apply {
            emptyText.text = "输入变量/表达式并按 Enter 添加监视 (Esc 清空)"
            font = JBFont.regular()
            border = JBUI.Borders.empty(4, 8)
            background = UIUtil.getTreeBackground()
            addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    when (e.keyCode) {
                        KeyEvent.VK_ENTER -> {
                            val text = evaluateField.text.trim()
                            if (text.isNotEmpty()) {
                                evaluateField.text = ""
                                addExpression(text)
                                e.consume()
                            }
                        }
                        KeyEvent.VK_ESCAPE -> {
                            evaluateField.text = ""
                            tree.requestFocusInWindow()
                            e.consume()
                        }
                    }
                }
            })
        }

        val evalActionBtn = JButton(AllIcons.Debugger.EvaluateExpression).apply {
            toolTipText = "添加表达式到监视列表 (Enter)"
            isBorderPainted = false
            isContentAreaFilled = false
            isFocusPainted = false
            preferredSize = Dimension(JBUI.scale(28), JBUI.scale(26))
            addActionListener {
                val text = evaluateField.text.trim()
                if (text.isNotEmpty()) {
                    evaluateField.text = ""
                    addExpression(text)
                } else {
                    promptAddExpression()
                }
            }
        }
        inputRow.add(evaluateField, BorderLayout.CENTER)
        inputRow.add(evalActionBtn, BorderLayout.EAST)

        container.add(metaRow)
        container.add(inputRow)
        return container
    }

    /**
     * 构建核心视图：包含顶部求值栏、左侧原生垂直工具栏、中间树形视窗。
     */
    private fun buildCenter(): JComponent {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.rowHeight = JBUI.scale(22)
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.cellRenderer = LiveWatchTreeCellRenderer(service) { watchRefreshFreq }

        // CLion 求值型节点懒展开：展开时经平台 computeChildren 拉取子项
        // （结构体/指针类求值结果可逐层下钻），插入后通知模型刷新
        tree.addTreeWillExpandListener(object : javax.swing.event.TreeWillExpandListener {
            override fun treeWillExpand(e: javax.swing.event.TreeExpansionEvent) {
                val node = e.path.lastPathComponent as? LiveWatchTreeNode ?: return
                val binding = node.data
                if (!binding.entry.evalOnly || !hasCurrentBinding(node, binding)) return
                if (node.childCount > 0 || node.evalExpandInFlight) return
                // 顶层可回退到条目的 XValue；子节点必须有自身的 XValue——
                // 否则展开标量成员会把整个结构体的子项再挂一遍（真机实测：
                // seq 下又出现 _ctx/seq，表现为"解析成了 pyro::wl_chassis_t *"）
                val xv = if (node.data.isTop) {
                    node.evalXValue ?: node.data.entry.evalXValue
                } else {
                    node.evalXValue
                } ?: return
                node.evalExpandInFlight = true
                ApplicationManager.getApplication().executeOnPooledThread {
                    var built: List<LiveWatchTreeNode> = emptyList()
                    try {
                        if (com.intellij.openapi.util.Disposer.isDisposed(this@LiveWatchPanel)) return@executeOnPooledThread
                        val kids = service.computeEvalChildren(xv).orEmpty()
                        built = kids.mapNotNull { (name, childX) ->
                            val pres = org.embedded.monitor.agent.ClionEvalBridge.capturePresentation(
                                childX as com.intellij.xdebugger.frame.XValue,
                            )
                            if (pres == null) return@mapNotNull null
                            LiveWatchTreeNode(
                                WatchNodeData(
                                    entryId = binding.entryId,
                                    expr = name,
                                    node = org.embedded.monitor.agent.SymbolNode(
                                        name = name,
                                        typeName = pres.typeText ?: "",
                                        address = 0,
                                        size = 0,
                                        encoding = "eval",
                                    ),
                                    fullPath = "${binding.fullPath}.$name",
                                    isTop = false,
                                    autoRefresh = false,
                                    entry = binding.entry,
                                )
                            ).apply {
                                evalXValue = childX
                                evalValueText = pres.valueText
                                evalTypeText = pres.typeText
                                evalHasChildren = pres.hasChildren
                            }
                        }
                    } finally {
                        com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                            if (node.data.entry === binding.entry) node.evalExpandInFlight = false
                            if (Disposer.isDisposed(this@LiveWatchPanel) || !hasCurrentBinding(node, binding)) {
                                return@invokeLaterIfNeeded
                            }
                            if (node.evalXValue !== xv && !(node.data.isTop && binding.entry.evalXValue === xv)) {
                                return@invokeLaterIfNeeded
                            }
                            built.forEach { treeModel.insertNodeInto(it, node, node.childCount) }
                        }
                    }
                }
            }

            override fun treeWillCollapse(e: javax.swing.event.TreeExpansionEvent) {}
        })

        tree.emptyText.text = "尚未添加变量监视"
        tree.emptyText.appendSecondaryText(
            "在上方输入表达式并按 Enter，或在代码中右键变量 → 添加到实时变量监视",
            SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES,
            null,
        )

        val decorator = ToolbarDecorator.createDecorator(tree)
            .setToolbarPosition(ActionToolbarPosition.LEFT)
            .setAddAction {
                evaluateField.requestFocusInWindow()
            }
            .setRemoveAction {
                removeSelectedNode()
            }
            .addExtraAction(object : DumbAwareAction("启动监视", null, AllIcons.Actions.Execute) {
                override fun actionPerformed(e: AnActionEvent) = startMonitoring()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
                override fun update(e: AnActionEvent) {
                    val s = service.engineState
                    e.presentation.isEnabled = s != "running" && s != "connecting" && s != "halted"
                }
            })
            .addExtraAction(object : DumbAwareAction("停止监视", null, AllIcons.Actions.Suspend) {
                override fun actionPerformed(e: AnActionEvent) = service.disconnectEngine()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
                override fun update(e: AnActionEvent) {
                    val s = service.engineState
                    e.presentation.isEnabled = s == "running" || s == "halted" || s == "connecting"
                }
            })
            .addExtraAction(object : DumbAwareAction("从符号树添加…", null, AllIcons.Actions.ListFiles) {
                override fun actionPerformed(e: AnActionEvent) = promptPickSymbols()
            })
            .addExtraAction(object : DumbAwareAction("ELF 符号表管理…", null, AllIcons.Nodes.Artifact) {
                override fun actionPerformed(e: AnActionEvent) = showElfManagementPopup(e.inputEvent?.component ?: this@LiveWatchPanel)
            })
            .addExtraAction(object : DumbAwareAction("全部清空", null, AllIcons.Actions.Cancel) {
                override fun actionPerformed(e: AnActionEvent) = confirmAndClearWatches()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = service.visibleWatchItems().isNotEmpty()
                }
            })

        val treeDecoratedPanel = decorator.createPanel()

        val mainPanel = JPanel(BorderLayout()).apply {
            add(buildEvaluateBar(), BorderLayout.NORTH)
            add(treeDecoratedPanel, BorderLayout.CENTER)
        }

        return mainPanel
    }

    private fun buildBottomStatus(): JComponent {
        val panel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(3, 8)
        }
        statusLabel.font = JBFont.small()
        panel.add(statusLabel, BorderLayout.WEST)
        val dwtBar = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
            isOpaque = false
        }
        dwtBar.add(dwtCountLabel)
        dwtBar.add(dwtClearButton)
        dwtBar.add(dwtResumeButton)
        panel.add(dwtBar, BorderLayout.EAST)
        return panel
    }

    private fun updateDwtControls() {
        val n = service.dwtWatchpoints.size
        dwtCountLabel.text = "观察点 $n"
        dwtCountLabel.foreground = if (n > 0) MonitorUiTokens.warningForeground else MonitorUiTokens.secondaryText
        dwtClearButton.isVisible = n > 0
        dwtClearButton.isEnabled = n > 0
        dwtResumeButton.isVisible = n > 0 && service.engineState == "halted"
    }

    private fun confirmAndClearWatches() {
        val count = service.visibleWatchItems().size
        if (count == 0) return
        if (count > 1 && Messages.showYesNoDialog(
                project,
                "确认清空当前全部 $count 项实时监视变量？",
                "清空实时监视列表",
                Messages.getQuestionIcon(),
            ) != Messages.YES
        ) return
        service.clearWatches()
    }

    private fun setupTreeInteraction() {
        tree.addMouseListener(object : MouseAdapter() {
            private fun maybeShowContextMenu(e: MouseEvent): Boolean {
                if (!e.isPopupTrigger) return false
                val path = tree.getPathForLocation(e.x, e.y) ?: return true
                val node = path.lastPathComponent as? LiveWatchTreeNode ?: return true
                tree.selectionPath = path
                buildContextMenu(node).show(tree, e.x, e.y)
                return true
            }

            override fun mousePressed(e: MouseEvent) {
                if (maybeShowContextMenu(e)) return
                val path = tree.getPathForLocation(e.x, e.y) ?: return
                val bounds = tree.getPathBounds(path) ?: return
                val node = path.lastPathComponent as? LiveWatchTreeNode ?: return

                if (e.button == MouseEvent.BUTTON1) {
                    // 点击行首复选框判定：仅顶层变量展示复选框，有效点击区域从 bounds.x 开始的前 22 像素
                    if (node.data.isTop) {
                        val clickXInRow = e.x - bounds.x
                        if (clickXInRow in 0..JBUI.scale(22)) {
                            val newVal = !node.data.autoRefresh
                            node.data.autoRefresh = newVal
                            service.setWatchAutoRefresh(node.data.entryId, newVal)
                            tree.selectionPath = path
                            tree.repaint()
                            e.consume()
                            return
                        }
                    }
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                maybeShowContextMenu(e)
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 2) {
                    val path = tree.getPathForLocation(e.x, e.y) ?: return
                    val bounds = tree.getPathBounds(path) ?: return
                    val node = path.lastPathComponent as? LiveWatchTreeNode ?: return
                    // 保护：双击行首复选框区域严禁触发修改值或展开/折叠
                    if (node.data.isTop && (e.x - bounds.x) in 0..JBUI.scale(22)) return
                    val hasChildren = node.childCount > 0 || node.data.node.members.isNotEmpty()
                    if (node.isComposite || hasChildren) {
                        if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
                    } else {
                        promptEditValue(node)
                    }
                }
            }
        })

        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val path = tree.selectionPath ?: return
                val node = path.lastPathComponent as? LiveWatchTreeNode ?: return
                when (e.keyCode) {
                    KeyEvent.VK_DELETE, KeyEvent.VK_BACK_SPACE -> {
                        service.removeWatch(node.data.entryId)
                        e.consume()
                    }
                    KeyEvent.VK_SPACE -> {
                        val newVal = !node.data.autoRefresh
                        node.data.autoRefresh = newVal
                        service.setWatchAutoRefresh(node.data.entryId, newVal)
                        tree.repaint()
                        e.consume()
                    }
                    KeyEvent.VK_ENTER, KeyEvent.VK_F2 -> {
                        val hasChildren = node.childCount > 0 || node.data.node.members.isNotEmpty()
                        if (node.isComposite || hasChildren) {
                            if (tree.isExpanded(path)) tree.collapsePath(path) else tree.expandPath(path)
                        } else {
                            promptEditValue(node)
                        }
                        e.consume()
                    }
                }
            }
        })

        tree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            override fun treeExpanded(event: javax.swing.event.TreeExpansionEvent) {
                rememberExpansions()
                updateNodeBytes(rootNode)
                tree.repaint()
            }
            override fun treeCollapsed(event: javax.swing.event.TreeExpansionEvent) {
                rememberExpansions()
                updateNodeBytes(rootNode)
                tree.repaint()
            }
        })
    }

    /**
     * 周期调度：状态同步、ELF 变动检查与数据刷新。
     */
    private fun tick() {
        // 工具窗隐藏时跳过整轮刷新（树遍历 + repaint 是 EDT 重活，ELF 检查
        // 与设置同步推迟到再次可见的首拍，与 Scope/Register 面板守卫一致）
        if (!isShowing()) return
        val settingFreq = EmbeddedMonitorSettings.snapWatchFreq(settings.watchRefreshFreq)
        if (settingFreq != watchRefreshFreq) {
            setWatchRefreshFreq(settingFreq)
        }
        service.syncDebugAndEngineState()
        val state = service.engineState
        updateStatusLabel(state)

        refreshWatchTree()

        if (++elfCheckCounter % 10 == 0) service.checkElfRefresh()
    }

    private fun updateStatusLabel(state: String) {
        updateDwtControls()
        val elfName = when {
            service.isElfBindingPending -> "正在同步固件符号…"
            else -> service.elfPath?.let { File(it).name } ?: "ELF 未加载"
        }
        val elfInfo = if (service.elfLoaded) "$elfName (${service.elfVariableCount()} 变量)" else elfName
        val actualRateText = if (service.actualWatchRateHz > 0.0 && state == "running") {
            " (实测 ${"%.1f".format(Locale.ROOT, service.actualWatchRateHz)}Hz)"
        } else ""
        val statusText = when (state) {
            "running" -> "监视中 · ${service.engineDescription} @ ${watchRefreshFreq}Hz$actualRateText · $elfInfo" +
                (service.lastEngineError?.let { " · 错误: ${it.take(80)}" } ?: "")
            "halted" -> "目标已暂停（单步/断点请用 CLion 原生调试器） · $elfInfo"
            "connecting" -> "连接中… · $elfInfo"
            else -> "未连接 · $elfInfo" +
                (service.lastEngineError?.let { " · 错误: ${it.take(80)}" } ?: "")
        }
        statusLabel.text = statusText
        statusLabel.toolTipText = buildString {
            append(statusText)
            service.lastEngineError?.let { append(" | 完整错误: ").append(it) }
        }
        statusLabel.icon = when (state) {
            "running" -> AllIcons.RunConfigurations.TestPassed
            "halted" -> AllIcons.Actions.Pause
            "connecting" -> AllIcons.Process.Step_1
            else -> AllIcons.RunConfigurations.TestSkipped
        }
        statusLabel.foreground = when (state) {
            "running" -> MonitorUiTokens.successForeground
            "halted" -> MonitorUiTokens.warningForeground
            "connecting" -> MonitorUiTokens.infoForeground
            else -> MonitorUiTokens.secondaryText
        }
    }

    private fun refreshWatchTree() {
        val revision = service.watchStructureRevision
        val items = service.visibleWatchItems()
        if (revision != cachedStructureRevision || items.size != cachedItemIds.size ||
            items.indices.any { items[it].id != cachedItemIds[it] }
        ) {
            reconcileWatchTree(tree, items)
            cachedStructureRevision = revision
            cachedItemIds = items.map { it.id }
            if (service.elfLoaded) {
                pendingExpansions?.let { paths ->
                    pendingExpansions = null
                    restoreWatchExpansions(tree, paths)
                }
                rememberExpansions()
            }
        }
        if (!service.watchBindingsSuspended) {
            for (i in 0 until rootNode.childCount) {
                val node = rootNode.getChildAt(i) as LiveWatchTreeNode
                val item = node.data.entry
                if (item.evalOnly && node.evalXValue !== item.evalXValue) {
                    node.evalXValue = item.evalXValue
                    node.evalHasChildren = item.evalHasChildren
                    node.evalExpandInFlight = false
                    // 新断点刷新了求值句柄：清除旧的 GDB 懒展开子项，确保再次展开时拉取最新成员值
                    if (node.data.node.members.isEmpty() && node.childCount > 0 &&
                        (node.getChildAt(0) as? LiveWatchTreeNode)?.evalXValue != null
                    ) {
                        while (node.childCount > 0) {
                            treeModel.removeNodeFromParent(node.getChildAt(node.childCount - 1) as javax.swing.tree.MutableTreeNode)
                        }
                    }
                    treeModel.nodeChanged(node)
                }
            }
        }
        updateNodeBytes(rootNode)
        tree.repaint()
    }

    private fun rememberExpansions() {
        val remembered = rememberedExpansions ?: return
        if (pendingExpansions != null || service.watchBindingsSuspended) return
        val expanded = expandedWatchPaths(tree)
        remembered.clear()
        remembered.addAll(expanded)
    }

    private fun hasCurrentBinding(node: LiveWatchTreeNode, binding: WatchNodeData): Boolean =
        node.data === binding && node.root === rootNode && service.hasCurrentWatchItem(binding.entry)

    private fun updateNodeBytes(parent: TreeNode) {
        val epoch = service.watchBindingEpoch
        if (epoch != cachedWatchBindingEpoch) {
            rootNode.depthFirstEnumeration().asSequence().filterIsInstance<LiveWatchTreeNode>()
                .forEach(LiveWatchTreeNode::clearSample)
            cachedWatchBindingEpoch = epoch
        }
        if (service.watchBindingsSuspended) return
        val dynamicTargets = mutableListOf<AgentService.DynamicWatchTarget>()
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i) as? LiveWatchTreeNode ?: continue
            if (!service.hasCurrentWatchItem(child.data.entry)) continue
            val topBytes = service.watchValue(child.data.entryId)
            LiveWatchTreeUpdater.updateChildBytesRecursively(
                node = child,
                currentBytes = topBytes,
                baseAddress = child.data.entry.address,
                isNullPtr = false,
                parentPtrAddress = null,
                dynamicTargets = dynamicTargets,
                isExpanded = { tree.isExpanded(TreePath(it.path)) },
                watchValueProvider = { id -> service.watchValue("$epoch:$id") },
                onNodeChanged = { treeModel.nodeChanged(it) },
            )
        }
        if (isShowing) {
            service.updateDynamicWatchTargets(dynamicTargetOwner, dynamicTargets.map { it.copy(id = "$epoch:${it.id}") }, epoch)
        }
    }

    private fun startMonitoring() {
        val prepare = if (service.elfPath == null) service.autoDetectElf().handle { _, _ -> Unit }
            else CompletableFuture.completedFuture(Unit)
        prepare.thenCompose { service.connectEngine() }.whenComplete { _, err ->
            if (err != null && !service.isHaltedByDebug && service.engineState != "halted") {
                val msg = AgentService.extractError(err) ?: err.cause?.message ?: err.message ?: "未知错误"
                service.notify("启动监视失败: $msg")
            }
        }
    }

    private fun promptAddExpression() {
        val expr = Messages.showInputDialog(
            project,
            "支持：符号名 / a.b.c 成员链 / float @ 0x20000000 / 0x20000000:u32\n" +
                "复杂 C 表达式（强转/函数调用）：调试会话中自动由 CLion 原生调试器在断点暂停时求值",
            "添加实时变量监视",
            null,
        )?.trim() ?: return
        if (expr.isEmpty()) return
        addExpression(expr)
    }

    fun addExpression(expr: String) {
        val trimmed = expr.trim()
        val existing = service.visibleWatchItems().firstOrNull { it.expr == trimmed }
        if (existing != null) {
            service.notify("变量「$trimmed」已在实时变量监视列表中", com.intellij.notification.NotificationType.INFORMATION)
            selectTopNode(existing.id)
            return
        }
        service.addWatch(trimmed).whenComplete { item, err ->
            if (err != null) {
                service.notify("添加监视失败: ${err.message ?: "未知错误"}")
            } else if (item != null) {
                ApplicationManager.getApplication().invokeLater {
                    refreshWatchTree()
                    selectTopNode(item.id)
                }
            }
        }
    }

    private fun selectTopNode(entryId: String) {
        for (i in 0 until rootNode.childCount) {
            val child = rootNode.getChildAt(i) as? LiveWatchTreeNode ?: continue
            if (child.data.entryId == entryId) {
                val path = TreePath(arrayOf(rootNode, child))
                tree.selectionPath = path
                tree.scrollPathToVisible(path)
                break
            }
        }
    }

    private fun removeSelectedNode() {
        val path = tree.selectionPath ?: return
        val node = path.lastPathComponent as? LiveWatchTreeNode ?: return
        service.removeWatch(node.data.entryId)
    }

    private fun promptPickSymbols() {
        if (!service.elfLoaded) {
            Messages.showInfoMessage(project, "ELF 尚未加载，请先确认构建路径。", "符号树")
            return
        }
        val dialog = SymbolPickDialog(project, service)
        dialog.show()
    }

    private fun showElfManagementPopup(invoker: Component) {
        val popup = JPopupMenu("ELF 符号表管理")
        val currentElf = service.elfPath
        val currentName = if (currentElf != null) File(currentElf).name else "未加载"

        val statusItem = JMenuItem("当前: $currentName (${service.elfVariableCount()} 变量)").apply {
            isEnabled = false
            icon = AllIcons.Nodes.Artifact
        }
        popup.add(statusItem)
        popup.add(JMenuItem("构建产物 Flash / RAM 对比…").apply {
            addActionListener { ElfMemoryDialog(project).show() }
        })
        popup.add(JMenuItem("调参列表…").apply {
            addActionListener { TuningDialog(project, service, EmbeddedMonitorSettings.getInstance(project).tuningItems).show() }
        })
        popup.addSeparator()

        popup.add(JMenuItem("重载当前 ELF 符号表").apply {
            icon = AllIcons.Actions.Refresh
            addActionListener { reloadElf() }
        })
        popup.add(JMenuItem("自动探测工程 ELF").apply {
            icon = AllIcons.Actions.Find
            addActionListener {
                ApplicationManager.getApplication().executeOnPooledThread {
                    service.autoDetectElf()
                }
            }
        })

        // 候选扫描（递归目录 + CMake File API JSON 解析）是磁盘 IO，不能在
        // EDT 同步做：pooled 扫描完成后回到 EDT 构建菜单再弹出（EDT 不阻塞，
        // 弹窗出现的延迟等于扫描耗时，与原实现观感一致）
        popup.addSeparator()
        ApplicationManager.getApplication().executeOnPooledThread {
            val candidates = runCatching { service.listElfCandidates() }.getOrElse { emptyList() }
            // 预计算标签与选中态（canonicalPath 也是磁盘 IO）
            val entries: List<Triple<String, Boolean, ElfAutoResolver.Candidate>> = candidates.map { cand ->
                val isSelected = runCatching { cand.file.canonicalPath == currentElf }.getOrDefault(false)
                Triple("${cand.file.name} (${cand.file.parentFile.name})", isSelected, cand)
            }
            com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                if (!isShowing()) return@invokeLaterIfNeeded
                if (entries.isNotEmpty()) {
                    for ((label, isSelected, cand) in entries) {
                        popup.add(javax.swing.JRadioButtonMenuItem(label, isSelected).apply {
                            icon = AllIcons.FileTypes.Archive
                            addActionListener {
                                service.loadElf(cand.file, "手动切换")
                            }
                        })
                    }
                } else {
                    popup.add(JMenuItem("未探测到候选 ELF").apply { isEnabled = false })
                }
                popup.show(invoker, 0, invoker.height)
            }
        }
    }

    private fun reloadElf() {
        val path = service.elfPath
        if (path != null) {
            service.loadElf(File(path), "手动重载")
        } else {
            ApplicationManager.getApplication().executeOnPooledThread {
                service.autoDetectElf()
            }
        }
    }

    private fun promptEditValue(treeNode: LiveWatchTreeNode) {
        val binding = treeNode.data
        if (treeNode.isComposite || !hasCurrentBinding(treeNode, binding)) return
        if (service.engineState != "running" && service.engineState != "halted") {
            Messages.showInfoMessage(project, "监视未连接，请先启动监视后再写内存。", "修改值")
            return
        }
        val fullPath = treeNode.data.fullPath
        val epoch = service.watchBindingEpoch
        val fmtOverride = service.watchFormatOverride(fullPath)
        val currentBytes = treeNode.cachedBytes
        val currentVal = if (currentBytes != null) WatchValueFormatter.formatEditableValue(treeNode.data.node, currentBytes, fmtOverride) else ""

        val input = Messages.showInputDialog(
            project,
            "请输入新值（支持十进制或 0x 前缀十六进制）：",
            "修改变量值 - $fullPath",
            null,
            currentVal,
            null,
        )?.trim() ?: return

        if (!hasCurrentBinding(treeNode, binding)) return
        val effectiveEncoding = WatchValueFormatter.effectiveEncoding(binding.node, fmtOverride)
        val encoded = WatchValueFormatter.encodeValue(input, effectiveEncoding, treeNode.size)
        if (encoded == null) {
            val dispType = WatchValueFormatter.overrideDisplayType(treeNode.typeName, fmtOverride)
            Messages.showErrorDialog(project, "无法解析输入值「$input」为 $dispType 类型", "写入失败")
            return
        }
        val targetAddr = if (treeNode.physicalAddress >= 0x1000L) treeNode.physicalAddress else treeNode.address
        if (targetAddr < 0x1000L) {
            Messages.showErrorDialog(project, "无效的内存地址 (0x%08X)，无法写入".format(Locale.ROOT, targetAddr), "写入失败")
            return
        }
        val verify = !binding.entry.evalOnly && service.staticTuningSymbol(fullPath, binding.entry.declarationFile)?.let {
            it.address == targetAddr && it.size == encoded.size
        } == true
        service.writeMem(targetAddr, encoded, epoch, verify) { service.hasCurrentWatchItem(binding.entry) }.whenComplete { result, err ->
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (err != null) {
                    service.notify("$fullPath · 写入未确认（${err.cause?.message ?: err.message ?: "未知错误"}）")
                } else {
                    val kind = if (result.state == VerificationState.MATCH) com.intellij.notification.NotificationType.INFORMATION
                        else com.intellij.notification.NotificationType.WARNING
                    service.notify("$fullPath = $input · ${result.message()}", kind)
                }
            }
        }
    }

    private fun pinForTuning(binding: WatchNodeData) {
        val node = service.staticTuningSymbol(binding.fullPath, binding.entry.declarationFile)
        if (node == null) {
            Messages.showInfoMessage(project, "仅可固定当前 ELF 中地址明确的数值或布尔标量。", "调参列表")
            return
        }
        val list = EmbeddedMonitorSettings.getInstance(project).tuningItems
        val item = PersistedTuningItem(binding.fullPath, node.declFile.orEmpty(), node.typeName, node.encoding, node.size)
        list.removeIf { it.expression == item.expression && it.declarationFile == item.declarationFile }
        list.add(item)
        TuningDialog(project, service, list).show()
    }

    private fun promptViewPointerAsArray(treeNode: LiveWatchTreeNode) {
        val binding = treeNode.data
        if (!hasCurrentBinding(treeNode, binding)) return
        if (!treeNode.isPointer) {
            Messages.showInfoMessage(project, "该变量不是指针类型。", "以数组查看指针")
            return
        }
        if (service.engineState != "running" && service.engineState != "halted") {
            Messages.showInfoMessage(project, "监视未连接，请先启动监视以便读取指针值。", "以数组查看指针")
            return
        }
        val countStr = Messages.showInputDialog(
            project,
            "请输入数组元素个数 (1-10000):",
            "以数组查看指针",
            null,
            "16",
            null,
        )?.trim() ?: return
        if (!hasCurrentBinding(treeNode, binding)) return
        val count = countStr.toIntOrNull()
        if (count == null || count <= 0 || count > 10000) {
            Messages.showErrorDialog(project, "元素个数必须在 1..10000 之间", "以数组查看指针")
            return
        }
        val cachedTarget = if (treeNode.pointerAddress != null && treeNode.pointerAddress!! >= 0x1000L) {
            treeNode.pointerAddress!!
        } else if (treeNode.cachedBytes != null && treeNode.cachedBytes!!.size >= 4) {
            ByteBuffer.wrap(treeNode.cachedBytes!!).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        } else {
            null
        }

        val onTargetResolved: (Long) -> Unit = { targetAddr ->
            if (targetAddr == 0L || targetAddr < 0x1000L) {
                ApplicationManager.getApplication().invokeLater {
                    service.notify("指针指向无效地址 (0x%08X)".format(Locale.ROOT, targetAddr))
                }
            } else {
                val elemSize = if (treeNode.data.node.pointeeSize > 0) treeNode.data.node.pointeeSize else 1
                val elemType = treeNode.data.node.pointeeType.ifEmpty { "uint8_t" }
                val elemEncoding = when {
                    treeNode.data.node.pointeeEncoding.isNotBlank() -> treeNode.data.node.pointeeEncoding
                    Regex("""(float|double|f32|f64)""", RegexOption.IGNORE_CASE).containsMatchIn(elemType) -> "float"
                    Regex("""^(u(8|16|32|64)|unsigned)""", RegexOption.IGNORE_CASE).containsMatchIn(elemType) -> "unsigned"
                    else -> "signed"
                }
                val maxN = minOf(count, maxOf(1, 4096 / elemSize))
                val members = ArrayList<SymbolNode>(maxN)
                for (i in 0 until maxN) {
                    members.add(
                        SymbolNode(
                            name = "[$i]",
                            typeName = elemType,
                            address = targetAddr + i.toLong() * elemSize,
                            size = elemSize,
                            encoding = elemEncoding,
                        )
                    )
                }
                val label = "*${treeNode.data.fullPath}[$maxN]"
                val arrayNode = SymbolNode(
                    name = label,
                    typeName = "$elemType[$maxN]",
                    address = targetAddr,
                    size = minOf(maxN * elemSize, 4096),
                    encoding = "composite",
                    members = members,
                )
                val newItem = WatchItem(
                    id = WatchValueFormatter.nextWatchId(),
                    expr = label,
                    address = targetAddr,
                    size = arrayNode.size,
                    encoding = "composite",
                    typeName = "$elemType[$maxN]",
                    autoRefresh = treeNode.data.autoRefresh,
                    node = arrayNode,
                )
                ApplicationManager.getApplication().invokeLater {
                    if (!hasCurrentBinding(treeNode, binding) ||
                        !service.addWatchItemDirectly(newItem, binding.entry)
                    ) return@invokeLater
                    refreshWatchTree()
                    service.notify("已添加指针数组视图 $label @ 0x%08X".format(Locale.ROOT, targetAddr), com.intellij.notification.NotificationType.INFORMATION)
                }
            }
        }

        if (cachedTarget != null) {
            onTargetResolved(cachedTarget)
            return
        }

        val ptrAddr = if (treeNode.physicalAddress >= 0x1000L) treeNode.physicalAddress else treeNode.address
        if (ptrAddr < 0x1000L) {
            Messages.showErrorDialog(project, "无效的指针变量地址 (0x%08X)".format(Locale.ROOT, ptrAddr), "以数组查看指针")
            return
        }
        val ptrSize = if (treeNode.size in 4..8) treeNode.size else 4
        service.readMem(ptrAddr, ptrSize).whenComplete { bytes, err ->
            if (err != null || bytes.size < 4) {
                ApplicationManager.getApplication().invokeLater {
                    service.notify("读取指针内存失败: ${err?.message ?: "字节数不足"}")
                }
                return@whenComplete
            }
            val targetAddr = if (ptrSize == 8 && bytes.size >= 8) {
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).long
            } else {
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            }
            onTargetResolved(targetAddr)
        }
    }

    private fun buildContextMenu(treeNode: LiveWatchTreeNode): JPopupMenu {
        val menu = JPopupMenu()
        val binding = treeNode.data

        // 1. 添加到示波器（叶子标量变量支持，必须拥有合法的物理内存地址）
        val physicalAddr = if (treeNode.physicalAddress >= 0x1000L) treeNode.physicalAddress else treeNode.address
        if (!treeNode.isComposite && !treeNode.isPointer) {
            menu.add(JMenuItem("添加到示波器").apply {
                icon = AllIcons.Toolwindows.ToolWindowPalette
                if (physicalAddr < 0x1000L) {
                    isEnabled = false
                    toolTipText = "指针尚未有效解引用或地址无效（0x%08X），无法添加到示波器".format(Locale.ROOT, physicalAddr)
                }
                addActionListener {
                    if (!hasCurrentBinding(treeNode, binding)) return@addActionListener
                    if (physicalAddr < 0x1000L) {
                        service.notify(
                            "无法添加到示波器：变量「${treeNode.data.fullPath}」地址无效或指针尚未有效解引用（当前地址 0x%08X），请等待目标机连接并展开后重试".format(Locale.ROOT, physicalAddr),
                            com.intellij.notification.NotificationType.WARNING,
                        )
                        return@addActionListener
                    }
                    val label = treeNode.data.fullPath
                    val formatOverride = service.watchFormatOverride(label)
                    val effectiveEnc = WatchValueFormatter.effectiveEncoding(treeNode.data.node, formatOverride)
                    // 指针数组视图（*ptr[N][i]）或 CLion 求值升级项无法静态走符号链解析，必须以当前解析出的物理地址绑定
                    val useFixedAddress = binding.entry.evalOnly ||
                        (binding.entry.expr.startsWith("*") && binding.entry.expr.endsWith("]"))
                    val added = service.addScopeVariable(
                        label, physicalAddr, treeNode.size, effectiveEnc,
                        fixedAddress = useFixedAddress,
                        formatOverride = formatOverride != null,
                        declarationFile = binding.entry.declarationFile,
                    )
                    if (added != null) {
                        // 通知必须携带解析出的绝对地址：g_chassis_ptr._ctx.seq 与
                        // g_chassis_ctx_ptr.seq 这类同名子树的通道只有靠地址才能一眼区分
                        service.notify(
                            "已添加「$label」@ 0x%08X 到示波器".format(Locale.ROOT, physicalAddr),
                            com.intellij.notification.NotificationType.INFORMATION,
                        )
                    }
                }
            })
            menu.addSeparator()
        }

        // 1.5 DWT 数据观察点（叶子标量、地址有效；命中即停机并通知）
        if (!treeNode.isComposite && physicalAddr >= 0x1000L) {
            val armed = physicalAddr in service.dwtWatchpoints
            if (armed) {
                menu.add(JMenuItem("清除此数据观察点").apply {
                    icon = AllIcons.Actions.GC
                    addActionListener {
                        if (!hasCurrentBinding(treeNode, binding)) return@addActionListener
                        val fullPath = treeNode.data.fullPath
                        service.removeDwtWatchpointAsync(physicalAddr).whenComplete { ok, _ ->
                            if (ok == true) {
                                service.notify("已清除「$fullPath」的 DWT 数据观察点", com.intellij.notification.NotificationType.INFORMATION)
                            }
                            UIUtil.invokeLaterIfNeeded {
                                if (!project.isDisposed && !Disposer.isDisposed(this@LiveWatchPanel)) {
                                    updateDwtControls()
                                }
                            }
                        }
                    }
                })
            } else {
                menu.add(JMenuItem("添加数据观察点（DWT，读写访问即停）").apply {
                    icon = AllIcons.General.Locate
                    if (service.dwtWatchpoints.size >= 8) {
                        isEnabled = false
                        toolTipText = "DWT 比较器最多 8 个（以芯片 DWT 比较器数量为准），请先清除部分观察点"
                    }
                    addActionListener {
                        if (!hasCurrentBinding(treeNode, binding)) return@addActionListener
                        val fullPath = treeNode.data.fullPath
                        service.armDwtWatchpointAsync(physicalAddr, fullPath).whenComplete { ok, _ ->
                            if (ok == true) {
                                service.notify(
                                    "已武装 DWT 数据观察点「$fullPath」@ 0x%08X（读写访问即停机）".format(Locale.ROOT, physicalAddr),
                                    com.intellij.notification.NotificationType.INFORMATION,
                                )
                            } else {
                                service.notify("DWT 观察点武装失败（引擎未连接或超出芯片比较器上限）", com.intellij.notification.NotificationType.WARNING)
                            }
                            UIUtil.invokeLaterIfNeeded {
                                if (!project.isDisposed && !Disposer.isDisposed(this@LiveWatchPanel)) {
                                    updateDwtControls()
                                }
                            }
                        }
                    }
                })
            }
        }

        // 2. 修改值（写内存）
        if (!treeNode.isComposite && physicalAddr >= 0x1000L) {
            menu.add(JMenuItem("修改值（写内存）…").apply {
                icon = AllIcons.Actions.Edit
                addActionListener { if (hasCurrentBinding(treeNode, binding)) promptEditValue(treeNode) }
            })
            if (!binding.entry.evalOnly && !treeNode.isPointer &&
                service.staticTuningSymbol(binding.fullPath, binding.entry.declarationFile)?.address == physicalAddr) {
                menu.add(JMenuItem("固定到调参列表…").apply {
                    addActionListener { if (hasCurrentBinding(treeNode, binding)) pinForTuning(binding) }
                })
            }
        }

        // 2.5 显示格式切换（解决无 DWARF 的 .symtab 符号默认 uint32_t 或按十六进制/浮点查看）
        if (!treeNode.isComposite && !treeNode.isPointer && treeNode.size in listOf(1, 2, 4, 8)) {
            val fullPath = treeNode.data.fullPath
            val currentOverride = service.watchFormatOverride(fullPath)
            val formatMenu = javax.swing.JMenu("显示格式").apply {
                icon = AllIcons.Actions.Edit
            }
            formatMenu.add(javax.swing.JRadioButtonMenuItem("自动 (${treeNode.typeName})", currentOverride == null).apply {
                addActionListener {
                    service.setWatchFormatOverride(fullPath, null)
                    tree.repaint()
                }
            })
            formatMenu.addSeparator()
            for ((fmtKey, fmtLabel) in WatchValueFormatter.supportedFormatOverrides(treeNode.size)) {
                formatMenu.add(javax.swing.JRadioButtonMenuItem(fmtLabel, currentOverride.equals(fmtKey, ignoreCase = true)).apply {
                    addActionListener {
                        service.setWatchFormatOverride(fullPath, fmtKey)
                        tree.repaint()
                    }
                })
            }
            menu.add(formatMenu)
        }

        // 3. 以数组查看指针
        if (treeNode.isPointer) {
            menu.add(JMenuItem("以数组查看指针…").apply {
                icon = AllIcons.Actions.ListFiles
                addActionListener { if (hasCurrentBinding(treeNode, binding)) promptViewPointerAsArray(treeNode) }
            })
        }

        menu.addSeparator()

        // 4. 复制系列
        menu.add(JMenuItem("复制表达式").apply {
            icon = AllIcons.Actions.Copy
            addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(treeNode.data.fullPath), null)
            }
        })
        menu.add(JMenuItem("复制变量名").apply {
            icon = AllIcons.Actions.Copy
            addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(treeNode.name), null)
            }
        })
        menu.add(JMenuItem("复制值").apply {
            icon = AllIcons.Actions.Copy
            addActionListener {
                if (!hasCurrentBinding(treeNode, binding)) return@addActionListener
                val bytes = treeNode.cachedBytes
                val fmtOverride = service.watchFormatOverride(treeNode.data.fullPath)
                val valStr = if (bytes != null) WatchValueFormatter.formatNativeValue(treeNode.data.node, bytes, fmtOverride) else ""
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(valStr), null)
            }
        })
        menu.add(JMenuItem("复制地址").apply {
            icon = AllIcons.Actions.Copy
            addActionListener {
                if (!hasCurrentBinding(treeNode, binding)) return@addActionListener
                val effectiveAddr = if (treeNode.physicalAddress >= 0x1000L) treeNode.physicalAddress else treeNode.address
                val s = String.format(Locale.ROOT, "0x%08X", effectiveAddr)
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s), null)
            }
        })

        menu.addSeparator()

        // 5. 自动刷新复选
        val refreshItem = javax.swing.JCheckBoxMenuItem("运行时自动刷新 (${watchRefreshFreq}Hz)", treeNode.data.autoRefresh).apply {
            addActionListener {
                val newVal = isSelected
                treeNode.data.autoRefresh = newVal
                service.setWatchAutoRefresh(treeNode.data.entryId, newVal)
                tree.repaint()
            }
        }
        menu.add(refreshItem)

        menu.addSeparator()

        // 6. 移除与清空
        menu.add(JMenuItem("从监视移除").apply {
            icon = AllIcons.General.Remove
            addActionListener { service.removeWatch(treeNode.data.entryId) }
        })
        menu.add(JMenuItem("全部清空").apply {
            icon = AllIcons.Actions.Cancel
            addActionListener { confirmAndClearWatches() }
        })

        return menu
    }

    override fun dispose() {
        service.removeWatchDataListener(watchDataListener)
        uiTimer.stop()
        service.releaseDynamicWatchTargets(dynamicTargetOwner)
    }
}
