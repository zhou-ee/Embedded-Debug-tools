package org.embedded.monitor.watch

import org.embedded.monitor.agent.SymbolNode
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

internal fun setPointerArrayView(tree: JTree, items: List<WatchItem>, node: LiveWatchTreeNode, count: Int) {
    val path = TreePath(node.path)
    if (count == 0) tree.collapsePath(path)
    node.setArrayLength(count)
    reconcileWatchTree(tree, items)
    (tree.model as DefaultTreeModel).nodeChanged(node)
    if (count > 0) tree.expandPath(path)
}

/** Update the Swing model by expression and member path, independently of Agent sampling IDs. */
internal fun reconcileWatchTree(tree: JTree, items: List<WatchItem>) {
    val model = tree.model as DefaultTreeModel
    val root = model.root as DefaultMutableTreeNode
    val expansionsToRestore = mutableListOf<TreePath>()
    val selected = tree.selectionPath

    fun reconcileChildren(parent: DefaultMutableTreeNode, desired: List<WatchNodeData>) {
        val previous = (0 until parent.childCount).map { parent.getChildAt(it) as LiveWatchTreeNode }
        val byPath = previous.groupBy { it.data.fullPath }.mapValues { ArrayDeque(it.value) }
        val retained = desired.map { byPath[it.fullPath]?.removeFirstOrNull() }

        // Removing absent entries first lets the surviving siblings shift naturally.
        byPath.values.forEach { removed -> removed.forEach(model::removeNodeFromParent) }
        for ((index, data) in desired.withIndex()) {
            val existing = retained[index]
            val node = existing ?: LiveWatchTreeNode(data)
            val sameBinding = existing?.data?.entry === data.entry
            val previousData = node.data
            val bindingChanged = !sameBinding || previousData.node !== data.node
            val changed = bindingChanged || previousData.autoRefresh != data.autoRefresh
            if (changed) node.userObject = data
            if (bindingChanged) node.clearSample()
            if (previousData.node !== data.node && node.arrayElements.isNotEmpty()) {
                val old = previousData.node
                val count = node.arrayElements.size
                val compatible = old.pointeeType == data.node.pointeeType &&
                    old.pointeeSize == data.node.pointeeSize && old.pointeeEncoding == data.node.pointeeEncoding &&
                    count <= data.node.arrayLimit
                node.setArrayLength(if (compatible) count else 0)
            }
            if (!sameBinding) {
                node.evalXValue = null
                node.evalValueText = null
                node.evalTypeText = null
                node.evalExpandInFlight = false
            }
            val evalRefreshed = sameBinding && data.isTop && data.entry.evalOnly &&
                data.entry.evalXValue !== node.evalXValue
            if (data.isTop && data.entry.evalOnly) {
                node.evalXValue = data.entry.evalXValue
                node.evalHasChildren = data.entry.evalHasChildren
                if (evalRefreshed) node.evalExpandInFlight = false
            }

            // Lazy children from the current GDB evaluation still belong to this binding until evalXValue refreshes.
            val keepLazyChildren = sameBinding && !evalRefreshed && data.entry.evalOnly && data.node.members.isEmpty() &&
                node.childCount > 0 && (node.getChildAt(0) as LiveWatchTreeNode).evalXValue != null
            if (!keepLazyChildren) {
                val members = node.arrayElements.ifEmpty { data.node.members }.map { symbol ->
                    val separator = if (symbol.name.startsWith("[")) "" else "."
                    val path = "${data.fullPath}$separator${symbol.name}"
                    WatchNodeData(data.entryId, path, symbol, path, false, data.autoRefresh, data.entry)
                }
                reconcileChildren(node, members)
            }

            if (existing == null) {
                // Build new detached subtrees before publishing their root to Swing.
                if (parent.root === root) model.insertNodeInto(node, parent, index)
                else parent.insert(node, index)
            } else if (parent.getIndex(node) != index) {
                val path = TreePath(node.path)
                tree.getExpandedDescendants(path)?.let { expansionsToRestore.addAll(it.toList()) }
                model.removeNodeFromParent(node)
                model.insertNodeInto(node, parent, index)
            } else if (changed) {
                model.nodeChanged(node)
            }
        }
    }

    val desired = items.map { item ->
        val symbol = item.node ?: SymbolNode(item.expr, item.typeName, item.address, item.size, item.encoding)
        WatchNodeData(item.id, item.expr, symbol, item.expr, true, item.autoRefresh, item)
    }
    reconcileChildren(root, desired)
    if (!tree.isRootVisible && root.childCount > 0) tree.expandPath(TreePath(root.path))
    expansionsToRestore.sortedBy { it.pathCount }.forEach(tree::expandPath)
    if (tree.selectionPath != selected && selected != null &&
        (selected.lastPathComponent as? DefaultMutableTreeNode)?.root === root
    ) {
        tree.selectionPath = selected
    }
}

internal fun expandedWatchPaths(tree: JTree): Set<String> {
    val root = tree.model.root as DefaultMutableTreeNode
    return tree.getExpandedDescendants(TreePath(root.path))?.asSequence().orEmpty()
        .mapNotNull { (it.lastPathComponent as? LiveWatchTreeNode)?.data?.fullPath }
        .toSet()
}

internal fun restoreWatchExpansions(tree: JTree, paths: Set<String>) {
    val root = tree.model.root as DefaultMutableTreeNode
    root.preorderEnumeration().asSequence().filterIsInstance<LiveWatchTreeNode>()
        .filter { it.data.fullPath in paths && !it.isLeaf }
        .forEach { tree.expandPath(TreePath(it.path)) }
}
