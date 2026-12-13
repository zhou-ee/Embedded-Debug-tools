package org.embedded.monitor.watch

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.SymbolNode
import org.embedded.monitor.agent.SymtabSourceTypeResolver
import org.embedded.monitor.ui.MonitorUiTokens
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** 静态成员不占实例空间。仅在选择器按类分组，实际绑定仍使用完整 ELF 名称和独立地址。 */
internal object SymbolPickerLayout {
    data class Group(val owner: String?, val symbols: List<SymbolNode>)

    fun symbols(variables: List<SymbolNode>): List<SymbolNode> {
        val statics = variables.filter { it.staticOwner != null }.groupBy { it.address }
        return variables.filterNot { v ->
            v.staticOwner == null && statics[v.address].orEmpty().any {
                it.displayName == v.name && it.size == v.size && it.typeName == v.typeName &&
                    it.declFile == v.declFile && it.declLine == v.declLine
            }
        }
    }

    fun groups(symbols: List<SymbolNode>): List<Group> {
        val owners = symbols.filter { it.staticOwner != null }.groupBy { it.staticOwner }.toMutableMap()
        return symbols.mapNotNull { v ->
            if (v.staticOwner == null) Group(null, listOf(v))
            else owners.remove(v.staticOwner)?.let { Group(v.staticOwner, it) }
        }
    }
}

/** 只过滤符号选择器中的顶层项，保留源码声明、已恢复类型及未知的用户符号。 */
internal object SystemSymbols {
    private val names = setOf(
        // newlib 内存、重入状态与标准 I/O
        "__malloc_free_list", "__malloc_sbrk_start", "__lock___malloc_recursive_mutex",
        "__lock___sfp_recursive_mutex", "__sf", "__sglue", "__stdio_exit_handler",
        "_impure_data", "_impure_ptr", "_global_impure_ptr", "errno",
        // libm 查表数据
        "__exp_data", "__inv_pio4", "__sincosf_table", "atanhi", "atanlo",
        "init_jk", "npio2_hw", "PIo2", "two_over_pi",
        // 启动文件与链接脚本
        "g_pfnVectors", "__Vectors", "__Vectors_End", "__Vectors_Size",
        "__bss_start__", "__bss_end__", "_sdata", "_edata", "_sbss", "_ebss", "_estack",
    )
    private val switchTable = Regex("""CSWTCH\.\d+""")

    fun isSystemSymbol(node: SymbolNode): Boolean =
        node.declFile.isNullOrBlank() && node.declLine == null &&
            SymtabSourceTypeResolver.isSymtabFallback(node) &&
            (node.name in names || switchTable.matches(node.name))

    // 按完整搜索结果的原始位置插回系统行，保留其他变量的多选和展开状态。
    fun setVisible(tree: JTree, rows: List<IndexedValue<DefaultMutableTreeNode>>, show: Boolean) {
        if (rows.isEmpty()) return
        val model = tree.model as DefaultTreeModel
        val root = model.root as DefaultMutableTreeNode
        if (show) {
            for ((index, node) in rows) model.insertNodeInto(node, root, index)
            tree.expandPath(TreePath(root.path))
        } else {
            for ((_, node) in rows.asReversed()) model.removeNodeFromParent(node)
        }
    }
}

/**
 * ELF 符号树选择对话框：全局变量（含结构体成员展开）→ 添加到实时变量监视/示波器。
 * 界面直观标记已添加到实时变量监视中的变量，并阻止重复添加。
 */
class SymbolPickDialog(
    private val project: Project,
    private val service: AgentService,
) : DialogWrapper(project, true) {

    private val filter = SearchTextField(false).apply {
        textEditor.emptyText.text = "按符号名或类型过滤…"
        textEditor.toolTipText = "支持多选，双击叶子直接添加"
    }
    private val properties = PropertiesComponent.getInstance(project)
    private val showSystemSymbols = JBCheckBox("显示系统符号", properties.getBoolean(SHOW_SYSTEM_SYMBOLS)).apply {
        toolTipText = "显示运行库、编译器和启动文件等系统符号。隐藏后仍可手动输入符号名监视。"
    }
    private val systemRows = mutableListOf<IndexedValue<DefaultMutableTreeNode>>()
    private val tree: Tree
    private val root = DefaultMutableTreeNode("全局变量")
    private val summaryLabel = JBLabel("").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private var totalRootCount = 0
    private var matchedCount = 0
    private val debounceTimer = Timer(150) { rebuild(filter.text) }.apply { isRepeats = false }

    init {
        title = "从符号树添加变量监视"
        setOKButtonText("添加")
        tree = Tree(DefaultTreeModel(root))
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(
                tree: JTree,
                value: Any?,
                selected: Boolean,
                expanded: Boolean,
                leaf: Boolean,
                row: Int,
                hasFocus: Boolean,
            ) {
                val treeNode = value as? DefaultMutableTreeNode ?: return
                val wrapper = treeNode.userObject as? SymbolNodeWrapper
                if (wrapper == null) {
                    append(value.toString())
                    icon = AllIcons.Nodes.Class
                    return
                }
                val regAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                val grayAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                val italicAttr = MonitorUiTokens.selectionAwareAttributes(selected, hasFocus, SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES)
                val addedAttr = MonitorUiTokens.selectionAwareAttributes(
                    selected,
                    hasFocus,
                    SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, MonitorUiTokens.successForeground),
                )
                append(wrapper.node.displayName, regAttr)
                append(" : ", grayAttr)
                append(wrapper.node.typeName.ifEmpty { wrapper.node.encoding }, regAttr)
                if (wrapper.node.members.isNotEmpty()) {
                    append(" (${wrapper.node.members.size})", italicAttr)
                }
                if (treeNode.parent === root) {
                    val source = wrapper.node.declFile
                        ?: "0x%08X".format(java.util.Locale.ROOT, wrapper.node.address)
                    append(" · $source", grayAttr)
                }
                if (wrapper.isAdded) {
                    append("  [已添加]", addedAttr)
                }
                icon = if (wrapper.node.members.isNotEmpty()) AllIcons.Nodes.Class
                else AllIcons.Nodes.Variable
            }
        }

        tree.addTreeSelectionListener { updateSelectionSummary() }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 2) {
                    val path = tree.getPathForLocation(e.x, e.y) ?: return
                    val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
                    if (node.isLeaf && node.userObject is SymbolNodeWrapper) {
                        tree.selectionPath = path
                        doOKAction()
                    }
                }
            }
        })

        rebuild("")
        showSystemSymbols.addActionListener {
            val show = showSystemSymbols.isSelected
            properties.setValue(SHOW_SYSTEM_SYMBOLS, show, false)
            SystemSymbols.setVisible(tree, systemRows, show)
            updateSelectionSummary()
        }
        filter.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                debounceTimer.restart()
            }
        })
        init()
        updateSelectionSummary()
    }

    override fun getPreferredFocusedComponent(): JComponent = filter.textEditor

    private fun updateSelectionSummary() {
        val selectedCount = tree.selectionPaths.orEmpty().count {
            (it.lastPathComponent as? DefaultMutableTreeNode)?.userObject is SymbolNodeWrapper
        }
        isOKActionEnabled = selectedCount > 0
        val hidden = if (showSystemSymbols.isSelected) 0 else systemRows.size
        summaryLabel.text = "已选 $selectedCount 项 · 显示 ${matchedCount - hidden} / $totalRootCount 个全局符号" +
            if (hidden > 0) " · 已隐藏 $hidden 个系统符号" else ""
        if (root.childCount == 0) {
            tree.emptyText.text = if (hidden > 0) "匹配的系统符号已隐藏，请勾选「显示系统符号」"
                else "无匹配符号，请调整关键词或确认已加载 ELF"
        }
    }

    private fun rebuild(query: String) {
        root.removeAllChildren()
        systemRows.clear()
        val q = query.trim().lowercase()
        val all = service.elfVariables()
        val vars = SymbolPickerLayout.symbols(all)
        totalRootCount = vars.size

        fun matches(node: SymbolNode, query: String): Boolean {
            if (node.name.lowercase().contains(query) || node.typeName.lowercase().contains(query)) return true
            return node.members.any { matches(it, query) }
        }

        val selected = if (q.isEmpty()) vars else vars.filter { matches(it, q) }
        matchedCount = selected.size

        fun addMembers(parentTreeNode: DefaultMutableTreeNode, node: SymbolNode, parent: Selection) {
            for (m in node.members) {
                val separator = if (m.name.startsWith("[")) "" else "."
                val selection = parent.copy(expr = "${parent.expr}$separator${m.name}")
                val childTreeNode = DefaultMutableTreeNode(SymbolNodeWrapper(m, selection))
                addMembers(childTreeNode, m, selection)
                parentTreeNode.add(childTreeNode)
            }
        }

        val rootsByName = all.groupBy { it.name }
        fun symbolTree(v: SymbolNode): DefaultMutableTreeNode {
            val hasNamesakes = rootsByName.getValue(v.name).distinctBy { it.address }.size > 1
            val selection = Selection(v.name, v.declFile.takeIf { hasNamesakes })
            val node = DefaultMutableTreeNode(SymbolNodeWrapper(v, selection))
            addMembers(node, v, selection)
            return node
        }
        for ((index, group) in SymbolPickerLayout.groups(selected).withIndex()) {
            if (group.owner != null) {
                val folder = DefaultMutableTreeNode("${group.owner}  (static)")
                group.symbols.forEach { folder.add(symbolTree(it)) }
                root.add(folder)
                continue
            }
            val v = group.symbols.single()
            val node = symbolTree(v)
            if (SystemSymbols.isSystemSymbol(v)) {
                systemRows.add(IndexedValue(index, node))
                if (!showSystemSymbols.isSelected) continue
            }
            root.add(node)
        }
        (tree.model as DefaultTreeModel).reload()
        if (q.isNotEmpty()) {
            for (i in tree.rowCount - 1 downTo 0) {
                tree.expandRow(i)
            }
        }
        updateSelectionSummary()
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(0, JBUI.scale(6)))
        panel.add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(filter, BorderLayout.CENTER)
            add(showSystemSymbols, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        val scroll = JBScrollPane(tree)
        scroll.preferredSize = JBUI.size(480, 420)
        panel.add(scroll, BorderLayout.CENTER)
        panel.add(summaryLabel, BorderLayout.SOUTH)
        return panel
    }

    override fun doOKAction() {
        val exprs = LinkedHashSet<Selection>()
        val sel = tree.selectionPaths
        if (sel != null) {
            for (path in sel) collectExpr(path, exprs)
        } else {
            tree.selectionRows?.forEach { row ->
                val path = tree.getPathForRow(row)
                if (path != null) collectExpr(path, exprs)
            }
        }
        if (exprs.isEmpty()) return
        if (exprs.size != exprs.map { it.expr }.distinct().size) {
            setErrorText("同名变量请一次只选择一个源文件中的声明")
            return
        }
        val (alreadyAdded, newExprs) = exprs.partition { service.isWatchItemAdded(it.expr, it.declarationFile) }
        if (newExprs.isEmpty() && alreadyAdded.isNotEmpty()) {
            service.notify("所选的 ${alreadyAdded.size} 个变量均已在监视列表中", com.intellij.notification.NotificationType.INFORMATION)
            super.doOKAction()
            return
        }
        // addWatch 异步执行：挂 whenComplete 汇总失败项并通知——此前 future 被丢弃，
        // 全部失败也无任何反馈（甚至照常提示"添加了 N 个"）
        val futures = newExprs.map { it.expr to service.addWatch(it.expr, declarationFile = it.declarationFile) }
        if (futures.isNotEmpty()) {
            java.util.concurrent.CompletableFuture.allOf(*futures.map { it.second }.toTypedArray())
                .whenComplete { _, _ ->
                    val failed = futures.filter { it.second.isCompletedExceptionally }
                    if (failed.isNotEmpty()) {
                        val preview = failed.take(5).joinToString("、") { (expr, result) ->
                            "$expr (${runCatching { result.join() }.exceptionOrNull()?.cause?.message ?: "解析失败"})"
                        } +
                            if (failed.size > 5) " 等 ${failed.size} 项" else ""
                        service.notify(
                            "有 ${failed.size} 个变量添加失败：$preview",
                            com.intellij.notification.NotificationType.WARNING,
                        )
                    }
                }
        }
        if (alreadyAdded.isNotEmpty()) {
            service.notify("已提交 ${newExprs.size} 个新变量（解析完成后出现在列表中），跳过 ${alreadyAdded.size} 个已存在变量", com.intellij.notification.NotificationType.INFORMATION)
        }
        super.doOKAction()
    }

    private fun collectExpr(path: TreePath, out: MutableCollection<Selection>) {
        val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
        val w = node.userObject as? SymbolNodeWrapper ?: return
        out.add(w.selection)
    }

    override fun dispose() {
        debounceTimer.stop()
        super.dispose()
    }

    private companion object {
        const val SHOW_SYSTEM_SYMBOLS = "org.embedded.monitor.symbolPicker.showSystemSymbols"
    }

    private data class Selection(val expr: String, val declarationFile: String?)

    private inner class SymbolNodeWrapper(
        val node: SymbolNode,
        val selection: Selection,
    ) {
        val isAdded: Boolean
            get() = service.isWatchItemAdded(selection.expr, selection.declarationFile)

        override fun toString(): String = "${node.name} (${node.typeName})"
    }
}
