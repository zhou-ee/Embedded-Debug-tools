package org.embedded.monitor

import org.embedded.monitor.agent.ScopeTargetResolver
import org.embedded.monitor.agent.SymbolNode
import org.embedded.monitor.watch.SystemSymbols
import org.embedded.monitor.watch.SymbolPickerLayout
import org.embedded.monitor.watch.WatchExpressionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class SystemSymbolsTest {
    @Test
    fun staticMembersAppearOnceUnderTheirOwnClassAndKeepTheQualifiedBinding() {
        val field = SymbolNode("counter", "uint64_t", 0x20001000, 8)
        val first = field.copy(name = "app::Clock::counter", staticOwner = "app::Clock")
        val second = field.copy(name = "app::Other::counter", address = 0x20002000, staticOwner = "app::Other")
        val other = field.copy(address = 0x20003000)
        val namespace = field.copy(name = "app::nested::counter")
        val local = field.copy(name = "app::Clock::get()::counter")
        val all = listOf(field, first, second, other, namespace, local)
        val visible = SymbolPickerLayout.symbols(all)
        assertEquals(all.drop(1), visible)
        val groups = SymbolPickerLayout.groups(visible)
        assertEquals(listOf("app::Clock", "app::Other", null, null, null), groups.map { it.owner })
        val member = groups.first().symbols.single()
        assertEquals("counter", member.displayName)
        assertEquals("app::Clock::counter", member.name)
        assertEquals(first.address, ScopeTargetResolver.resolve(member.name, all) { null }?.address)
    }

    private fun fallback(name: String) = SymbolNode(name, "uint32_t (sym)", 0x20001000, 4)

    @Test
    fun recognizesOnlyKnownSystemNamesAndNumberedSwitchTables() {
        for (name in listOf("__malloc_free_list", "__sf", "_impure_ptr", "errno", "CSWTCH.123", "_estack")) {
            assertTrue(name, SystemSymbols.isSystemSymbol(fallback(name)))
        }
        assertTrue(SystemSymbols.isSystemSymbol(SymbolNode("g_pfnVectors", "sym (716B)", size = 716)))
        assertTrue(SystemSymbols.isSystemSymbol(SymbolNode("atanhi", "sym (16B)", size = 16)))
        for (name in listOf("state", "_SEGGER_RTT", "__custom", "app::errno", "CSWTCH.config", "CSWTCH.3x")) {
            assertFalse(name, SystemSymbols.isSystemSymbol(fallback(name)))
        }
        assertFalse(SystemSymbols.isSystemSymbol(SymbolNode("user_table", "sym (716B)", size = 716)))
    }

    @Test
    fun preservesUserDeclarationsAndTypesRecoveredFromSource() {
        val node = fallback("errno")
        assertFalse(SystemSymbols.isSystemSymbol(node.copy(declFile = "app.c")))
        assertFalse(SystemSymbols.isSystemSymbol(node.copy(declLine = 12)))
        assertFalse(SystemSymbols.isSystemSymbol(node.copy(typeName = "int", encoding = "signed")))
    }

    @Test
    fun hiddenSymbolsRemainResolvableFromTheFullIndex() {
        val nodes = listOf(fallback("errno"), fallback("CSWTCH.6"), fallback("state"))
        assertEquals(listOf("state"), nodes.filterNot(SystemSymbols::isSystemSymbol).map { it.name })
        for (node in nodes) {
            assertTrue(WatchExpressionParser.isMemberChain(node.name))
            assertEquals(node, ScopeTargetResolver.resolve(node.name, nodes) { error("unexpected pointer") })
        }
    }

    @Test
    fun togglingOnlyChangesSystemRowsAndKeepsUserSelectionAndExpansion() {
        SwingUtilities.invokeAndWait {
            val root = DefaultMutableTreeNode("globals")
            val state = DefaultMutableTreeNode("state")
            val field = DefaultMutableTreeNode("value")
            val other = DefaultMutableTreeNode("other")
            state.add(field)
            root.add(state)
            root.add(other)
            val tree = JTree(root).apply { isRootVisible = false }
            val rows = listOf(IndexedValue(0, DefaultMutableTreeNode("__sf")), IndexedValue(2, DefaultMutableTreeNode("errno")))
            tree.expandPath(TreePath(state.path))
            val selected = arrayOf(TreePath(field.path), TreePath(other.path))
            tree.selectionPaths = selected
            SystemSymbols.setVisible(tree, rows, true)
            assertEquals(listOf("__sf", "state", "errno", "other"), root.children().toList().map { it.toString() })
            assertEquals(selected.toSet(), tree.selectionPaths.toSet())
            tree.addSelectionPath(TreePath(rows.last().value.path))
            SystemSymbols.setVisible(tree, rows, false)
            assertEquals(listOf(state, other), root.children().toList())
            assertTrue(tree.isExpanded(TreePath(state.path)))
            assertEquals(selected.toSet(), tree.selectionPaths.toSet())
        }
    }

    @Test
    fun systemOnlySearchCanShowResultsFromAnEmptyTree() {
        SwingUtilities.invokeAndWait {
            val tree = JTree(DefaultMutableTreeNode("globals")).apply { isRootVisible = false }
            val rows = listOf(IndexedValue(0, DefaultMutableTreeNode("errno")))
            repeat(2) {
                SystemSymbols.setVisible(tree, rows, true)
                assertEquals(1, tree.rowCount)
                SystemSymbols.setVisible(tree, rows, false)
                assertEquals(0, tree.rowCount)
            }
        }
    }
}
