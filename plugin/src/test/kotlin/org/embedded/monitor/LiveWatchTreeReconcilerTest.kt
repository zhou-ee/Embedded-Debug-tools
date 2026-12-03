package org.embedded.monitor

import org.embedded.monitor.agent.SymbolNode
import org.embedded.monitor.watch.LiveWatchTreeNode
import org.embedded.monitor.watch.WatchItem
import org.embedded.monitor.watch.expandedWatchPaths
import org.embedded.monitor.watch.reconcileWatchTree
import org.embedded.monitor.watch.restoreWatchExpansions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.event.TreeModelEvent
import javax.swing.event.TreeModelListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class LiveWatchTreeReconcilerTest {
    @Test
    fun relocatedWatchKeepsExpandedNodesAndSelectionWhileRemovingMissingWatch() {
        SwingUtilities.invokeAndWait {
            val root = DefaultMutableTreeNode("root")
            val model = DefaultTreeModel(root)
            val tree = JTree(model).apply { isRootVisible = false }
            val address = 0x2000_1000L
            val old = watch("old", group("pose", address, group("angles", address, scalar("yaw", address))))
            val missing = watch("gone", scalar("obsolete", address + 16))
            reconcileWatchTree(tree, listOf(missing, old))
            assertEquals(2, tree.rowCount)
            val pose = child(root, 1)
            val angles = child(pose)
            val yaw = child(angles)
            tree.expandPath(path(pose))
            tree.expandPath(path(angles))
            tree.selectionPath = path(yaw)
            yaw.cachedBytes = byteArrayOf(1, 2, 3, 4)
            yaw.physicalAddress = address

            val relocated = address + 0x200
            val updated = watch("new", group("pose", relocated, group("angles", relocated, scalar("yaw", relocated))))
            val removed = mutableListOf<Any>()
            model.addTreeModelListener(object : TreeModelListener {
                override fun treeNodesChanged(e: TreeModelEvent) = Unit
                override fun treeNodesInserted(e: TreeModelEvent) = fail("Existing subtree must not be reinserted")
                override fun treeStructureChanged(e: TreeModelEvent) = fail("Model must not be reloaded")
                override fun treeNodesRemoved(e: TreeModelEvent) { removed.addAll(e.children) }
            })
            reconcileWatchTree(tree, listOf(updated))

            assertSame(pose, child(root))
            assertSame(angles, child(pose))
            assertSame(yaw, child(angles))
            assertTrue(tree.isExpanded(path(pose)))
            assertTrue(tree.isExpanded(path(angles)))
            assertEquals(path(yaw), tree.selectionPath)
            assertEquals("new", yaw.data.entryId)
            assertSame(updated, yaw.data.entry)
            assertEquals(relocated, yaw.address)
            assertNull(yaw.cachedBytes)
            assertEquals(0L, yaw.physicalAddress)
            assertEquals(listOf("obsolete"), removed.map { (it as LiveWatchTreeNode).name })
        }
    }

    @Test
    fun changedMembersDoNotReplaceUnchangedBranch() {
        SwingUtilities.invokeAndWait {
            val root = DefaultMutableTreeNode("root")
            val tree = JTree(DefaultTreeModel(root))
            val address = 0x2000_2000L
            val steady = group("steady", address, scalar("value", address))
            val changing = group("changing", address + 4, scalar("oldField", address + 4))
            reconcileWatchTree(tree, listOf(watch("old", group("state", address, steady, changing))))
            val state = child(root)
            val steadyNode = child(state)
            val steadyValue = child(steadyNode)
            val changingNode = child(state, 1)
            val oldField = child(changingNode)
            tree.expandPath(path(state))
            tree.expandPath(path(steadyNode))
            tree.expandPath(path(changingNode))

            val changed = changing.copy(members = listOf(scalar("newField", address + 4)))
            reconcileWatchTree(tree, listOf(watch("new", group("state", address, changed, steady))))

            assertSame(state, child(root))
            assertSame(changingNode, child(state))
            assertSame(steadyNode, child(state, 1))
            assertSame(steadyValue, child(steadyNode))
            assertNull(oldField.parent)
            assertEquals("newField", child(changingNode).name)
            assertTrue(tree.isExpanded(path(state)))
            assertTrue(tree.isExpanded(path(steadyNode)))
            assertTrue(tree.isExpanded(path(changingNode)))
        }
    }

    @Test
    fun aNewDebugPanelRestoresExpandedWatchPaths() {
        SwingUtilities.invokeAndWait {
            val firstRoot = DefaultMutableTreeNode("root")
            val firstTree = JTree(DefaultTreeModel(firstRoot)).apply { isRootVisible = false }
            val address = 0x2000_1000L
            val node = group("pose", address, group("angles", address, scalar("yaw", address)))
            reconcileWatchTree(firstTree, listOf(watch("session-1", node)))
            firstTree.expandPath(path(child(firstRoot)))
            firstTree.expandPath(path(child(child(firstRoot))))
            val expansions = expandedWatchPaths(firstTree)
            assertEquals(setOf("pose", "pose.angles"), expansions)

            val secondRoot = DefaultMutableTreeNode("root")
            val secondTree = JTree(DefaultTreeModel(secondRoot)).apply { isRootVisible = false }
            reconcileWatchTree(secondTree, listOf(watch("session-2", node)))
            restoreWatchExpansions(secondTree, expansions)

            assertTrue(secondTree.isExpanded(path(child(secondRoot))))
            assertTrue(secondTree.isExpanded(path(child(child(secondRoot)))))
        }
    }

    @Test
    fun refreshedEvalXValueReplacesHandleAndClearsStaleLazyChildren() {
        SwingUtilities.invokeAndWait {
            val root = DefaultMutableTreeNode("root")
            val model = DefaultTreeModel(root)
            val tree = JTree(model).apply { isRootVisible = false }
            val firstHandle = Any()
            val secondHandle = Any()
            val item = WatchItem("e1", "get_state()", 0L, 0, "eval", "CLion eval").apply {
                evalOnly = true
                evalXValue = firstHandle
                evalHasChildren = true
            }
            reconcileWatchTree(tree, listOf(item))
            val top = child(root)
            assertSame(firstHandle, top.evalXValue)
            // 模拟第一次断点展开产生的懒加载子节点
            val staleChild = LiveWatchTreeNode(
                org.embedded.monitor.watch.WatchNodeData(
                    "e1", "field", SymbolNode("field", "int", 0L, 0, "eval"),
                    "get_state().field", false, false, item,
                )
            ).apply { evalXValue = Any() }
            model.insertNodeInto(staleChild, top, 0)
            assertEquals(1, top.childCount)

            // 第二次断点停住：evalXValue 更新，重调 reconcileWatchTree 必须更新句柄并清掉旧懒子节点
            item.evalXValue = secondHandle
            reconcileWatchTree(tree, listOf(item))
            assertSame(secondHandle, top.evalXValue)
            assertEquals(0, top.childCount)
        }
    }

    private fun child(parent: DefaultMutableTreeNode, index: Int = 0) =
        parent.getChildAt(index) as LiveWatchTreeNode

    private fun path(node: DefaultMutableTreeNode) = TreePath(node.path)

    private fun watch(id: String, node: SymbolNode) =
        WatchItem(id, node.name, node.address, node.size, node.encoding, node.typeName, node = node)

    private fun group(name: String, address: Long, vararg members: SymbolNode) =
        SymbolNode(name, name, address, members.sumOf { it.size }, "composite", members = members.toList())

    private fun scalar(name: String, address: Long) = SymbolNode(name, "uint32_t", address, 4, "unsigned")
}
