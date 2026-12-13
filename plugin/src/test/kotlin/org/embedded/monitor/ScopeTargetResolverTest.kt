package org.embedded.monitor

import org.embedded.monitor.agent.ScopeTargetResolver
import org.embedded.monitor.agent.SymbolNode
import org.embedded.monitor.core.SampleSeries
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.scope.ScopeChannelTableModel
import org.junit.Assert.*
import org.junit.Test

class ScopeTargetResolverTest {
    private fun symbols(vararg nodes: SymbolNode) = ScopeTargetResolver.indexSymbols(nodes.toList())

    @Test
    fun qualifiedStaticAndInheritedPointerPathsUseTheSameLayout() {
        val type = "app::Controller<app::Machine, 2>"
        val rootName = "$type::instance()::object"
        val baseName = "<base:$type>"
        val count = SymbolNode("count", address = 12, size = 4)
        val next = SymbolNode("next", address = 16, isPointer = true, size = 4, members = listOf(count))
        val base = SymbolNode(baseName, type, 8, 12, "composite", members = listOf(count, next))
        val root = SymbolNode(rootName, address = 0x20001000, size = 4, isPointer = true, members = listOf(base))
        fun resolve(path: String): SymbolNode {
            assertEquals(path, ScopeTargetResolver.expression(path))
            return checkNotNull(ScopeTargetResolver.resolve(path, listOf(root)) {
                assertEquals(root.address, it)
                0x20002000
            })
        }
        assertEquals(0x2000200cL, resolve("$rootName.count").address)
        assertEquals(0x2000200cL, resolve("$rootName->$baseName.count").address)
        val standalone = resolve("$rootName.$baseName")
        assertEquals(0x20002008L, standalone.address)
        assertEquals(0x2000200cL, standalone.members.first().address)
        assertEquals(0x20002010L, standalone.members.last().address)
        assertEquals(12L, standalone.members.last().members.single().address)
    }

    @Test
    fun ambiguousBasesRequireExplicitSelectionAndDirectMembersHideInheritedOnes() {
        val first = SymbolNode("field", address = 0x20001000, size = 4)
        val second = first.copy(address = first.address + 4)
        val left = SymbolNode("<base:Left>", members = listOf(first))
        val right = SymbolNode("<base:Right>", members = listOf(second))
        val shared = SymbolNode("<base:Common>", members = listOf(left, right))
        val root = SymbolNode("obj", members = listOf(shared))
        assertTrue(ScopeTargetResolver.layout("obj.field", symbols(root)) is ScopeTargetResolver.Layout.Ambiguous)
        val path = "obj.<base:Common>.<base:Right>.field"
        assertEquals(path, ScopeTargetResolver.expression(path))
        assertEquals(second, ScopeTargetResolver.resolve(path, listOf(root)) { null })
        val direct = first.copy(address = first.address + 8)
        assertEquals(direct, ScopeTargetResolver.resolve("obj.field", listOf(root.copy(members = listOf(shared, direct)))) { null })
    }

    @Test
    fun reloadUsesCurrentGlobalAndAbsoluteMemberAddresses() {
        val old = SymbolNode("state", address = 0x20000100, size = 16,
            members = listOf(SymbolNode("vx", address = 0x20000104, size = 4, encoding = "float")))
        val current = old.copy(address = 0x20000300,
            members = listOf(old.members[0].copy(address = 0x20000304)))
        assertEquals(0x20000300L, ScopeTargetResolver.resolve("state", listOf(current)) { error("not a pointer") }?.address)
        assertEquals(0x20000304L, ScopeTargetResolver.resolve("state.vx", listOf(current)) { error("not a pointer") }?.address)
        assertNull(ScopeTargetResolver.resolve("removed", listOf(current)) { error("not a pointer") })
    }

    @Test
    fun sameNamedStaticsRequireDeclarationAndKeepIdentityAcrossLinkOrderChanges() {
        val first = SymbolNode("counter", address = 0x20000100, size = 4, declFile = "app/drive.c")
        val second = first.copy(address = 0x20000200, declFile = "app/actuator.c")
        val old = ScopeVariable("counter", first.address, 4, expression = "counter", channelId = 42)
        val conflict = ScopeTargetResolver.layout("counter", symbols(first, second))
        assertTrue(conflict is ScopeTargetResolver.Layout.Ambiguous)
        val pending = ScopeTargetResolver.rebind(old, conflict, true, null)!!
        assertFalse(pending.resolved)
        assertNotNull(pending.bindingIssue)

        val relocated = first.copy(address = 0x20000300)
        val current = ScopeTargetResolver.layout("counter", symbols(second, relocated),
            declarationFile = "app\\drive.c") as ScopeTargetResolver.Layout.Found
        val selected = pending.copy(declarationFile = "app/drive.c")
        val rebound = ScopeTargetResolver.rebind(selected, current, true, current.address { null })!!
        assertTrue(rebound.resolved)
        assertEquals(relocated.address, rebound.address)
        assertEquals("app/drive.c", rebound.declarationFile)
        assertEquals(old.channelId, rebound.channelId)

        assertEquals(ScopeTargetResolver.Layout.Missing,
            ScopeTargetResolver.layout("counter", symbols(second), declarationFile = rebound.declarationFile))
        assertEquals(ScopeTargetResolver.Layout.Unknown,
            ScopeTargetResolver.layout("counter", symbols(second.copy(declFile = null)),
                declarationFile = rebound.declarationFile))
    }

    @Test
    fun uniqueNamesRemainUsableWhenReleaseBuildOnlyHasTheSymbolTable() {
        val old = ScopeVariable("counter", 0x20000100, 4, expression = "counter")
        val debug = SymbolNode("counter", address = 0x20000100, size = 4, declFile = "app/drive.c")
        val release = debug.copy(address = 0x20000200, declFile = null)
        val first = ScopeTargetResolver.layout("counter", symbols(debug)) as ScopeTargetResolver.Layout.Found
        val bound = ScopeTargetResolver.rebind(old, first, true, first.address { null })!!
        val second = ScopeTargetResolver.layout("counter", symbols(release)) as ScopeTargetResolver.Layout.Found
        val rebound = ScopeTargetResolver.rebind(bound, second, true, second.address { null })!!
        assertNull(bound.declarationFile)
        assertTrue(rebound.resolved)
        assertEquals(release.address, rebound.address)
    }

    @Test
    fun pointerAndArrayMembersUseFreshPointeeBase() {
        val vx = SymbolNode("vx", address = 0x4c, size = 4, encoding = "float")
        val element = SymbolNode("[0]", address = 0x40, size = 16, members = listOf(vx))
        val data = SymbolNode("data", address = 0x40, size = 32, members = listOf(element))
        val ctx = SymbolNode("_ctx", address = 0x20, size = 64, members = listOf(data))
        val root = SymbolNode("g_chassis_ptr", address = 0x20000100, size = 4,
            isPointer = true, members = listOf(ctx))
        val expression = "g_chassis_ptr->_ctx.data[0].vx"
        var pointer = 0x20000400L
        val reads = mutableListOf<Long>()
        fun resolve() = ScopeTargetResolver.resolve(expression, listOf(root)) { address -> reads.add(address); pointer }
        assertEquals(0x2000044cL, resolve()?.address)
        pointer = 0x20000600L
        assertEquals(0x2000064cL, resolve()?.address)
        assertEquals(listOf(0x20000100L, 0x20000100L), reads)
    }

    @Test
    fun runningPointerPassReadsEachSharedPointerOnceAndDoesNotReuseEarlierValues() {
        val first = SymbolNode("first", address = 4, size = 4)
        val second = first.copy(name = "second", address = 12)
        val ptr = SymbolNode("ptr", address = 0x20000080, size = 4, isPointer = true, members = listOf(first, second))
        val layouts = listOf("ptr.first", "ptr.second").map {
            ScopeTargetResolver.layout(it, symbols(ptr)) as ScopeTargetResolver.Layout.Found
        }
        for (base in listOf(0x20000100L, 0x20000200L, null, 0x20000300L)) {
            val reads = mutableListOf<Long>()
            val targets = ScopeTargetResolver.resolvePointerPass(layouts) { address ->
                reads.add(address)
                base
            }
            assertEquals(listOf(ptr.address), reads)
            assertEquals(listOf(base?.plus(first.address), base?.plus(second.address)), targets)
        }
    }

    @Test
    fun nestedPointerReplacesBaseRatherThanAddingItTwice() {
        val value = SymbolNode("value", address = 12, size = 4)
        val child = SymbolNode("child", address = 8, size = 4, isPointer = true, members = listOf(value))
        val root = SymbolNode("root", address = 0x20000100, size = 4, isPointer = true, members = listOf(child))
        val pointers = mapOf(0x20000100L to 0x20001000L, 0x20001008L to 0x20002000L)
        assertEquals(0x2000200cL, ScopeTargetResolver.resolve("root.child.value", listOf(root)) { pointers[it] }?.address)
        assertNull(ScopeTargetResolver.resolve("root.child.value", listOf(root)) { if (it == root.address) 0x20001000 else 0 })
    }

    @Test
    fun scalarDereferenceUsesPointeeSizeAndEncoding() {
        val pointer = SymbolNode("ptr", address = 0x20000100, size = 4, isPointer = true,
            pointeeSize = 8, pointeeEncoding = "float")
        val target = ScopeTargetResolver.resolve("*ptr", listOf(pointer)) { 0x20001000L }
        assertEquals(0x20001000L, target?.address)
        assertEquals(8, target?.size)
        assertEquals("float", target?.encoding)
        assertNull(ScopeTargetResolver.resolve("*ptr", listOf(pointer)) { 0 })
    }

    @Test
    fun explicitMemoryAddressesRemainFixedBindings() {
        assertNull(ScopeTargetResolver.expression("0x20000000"))
        assertNull(ScopeTargetResolver.expression("float @ 0x20000000"))
        assertNull(ScopeTargetResolver.expression("0x20000000:f32"))
        assertEquals("motor.vx", ScopeTargetResolver.expression("motor.vx"))
        assertEquals("ptr->vx", ScopeTargetResolver.expression("ptr->vx"))
        assertNull(ScopeTargetResolver.binding("custom_name", 0x20000100, fixedAddress = true))
        assertNull(ScopeTargetResolver.binding("GPIOA.ODR", 0x48000014))
        assertNull(ScopeTargetResolver.binding("SysTick.VAL", 0xE000E018))
        assertEquals("motor.vx", ScopeTargetResolver.binding("motor.vx", 0x20000100))
    }

    @Test
    fun relocatesWithSameChannelIdentityAndAdaptsAutomaticFormat() {
        val old = ScopeVariable("velocity", 0x20000100, 4, ValueFormat.I32,
            colorIndex = 6, visible = false, customColor = java.awt.Color.CYAN,
            expression = "velocity", channelId = 42)
        val symbol = SymbolNode("velocity", address = 0x20000a00, size = 4, encoding = "float")
        val layout = ScopeTargetResolver.layout("velocity", symbols(symbol))
        val updated = ScopeTargetResolver.rebind(old, layout, removeMissing = true, address = symbol.address)!!

        assertEquals(42L, updated.channelId)
        assertEquals(symbol.address, updated.address)
        assertEquals(ValueFormat.F32, updated.format)
        assertEquals(6, updated.colorIndex)
        assertFalse(updated.visible)
        assertEquals(java.awt.Color.CYAN, updated.customColor)

        val manual = old.copy(formatOverride = true)
        val preserved = ScopeTargetResolver.rebind(manual, layout, true, symbol.address)!!
        assertEquals(ValueFormat.I32, preserved.format)
        assertTrue(preserved.formatOverride)
        val wide = symbol.copy(size = 8)
        val wideLayout = ScopeTargetResolver.layout(wide.name, symbols(wide))
        val widened = ScopeTargetResolver.rebind(manual, wideLayout, true, wide.address)!!
        assertEquals(ValueFormat.F64, widened.format)
        assertFalse(widened.formatOverride)
    }

    @Test
    fun removesConfirmedMissingChannelsAndPreservesUnavailableLayoutsAndFixedAddresses() {
        val channel = ScopeVariable("state.value", 0x20000100, 4, expression = "state.value", channelId = 3)
        val root = SymbolNode("state", address = 0x20000200, size = 8)
        val nodes = symbols(root)
        val missing = ScopeTargetResolver.layout("state.value", nodes)
        assertNull(ScopeTargetResolver.rebind(channel, missing, true, null))
        assertFalse(ScopeTargetResolver.rebind(channel, missing, false, null)!!.resolved)

        val incomplete = ScopeTargetResolver.layout("state.value", nodes, setOf("state"))
        val pending = ScopeTargetResolver.rebind(channel, incomplete, true, null)!!
        assertFalse(pending.resolved)
        assertEquals(channel.channelId, pending.channelId)

        val fixed = channel.copy(expression = null)
        assertSame(fixed, ScopeTargetResolver.rebind(fixed, missing, true, null))
    }

    @Test
    fun temporarilyNullPointerKeepsChannelUntilItCanBind() {
        val channel = ScopeVariable("ptr.value", 0x20000100, 4, expression = "ptr.value", channelId = 3)
        val value = SymbolNode("value", address = 4, size = 4)
        val ptr = SymbolNode("ptr", address = 0x20000200, size = 4, isPointer = true, members = listOf(value))
        val layout = ScopeTargetResolver.layout("ptr.value", symbols(ptr)) as ScopeTargetResolver.Layout.Found
        val pending = ScopeTargetResolver.rebind(channel, layout, true, layout.address { 0 })!!
        assertFalse(pending.resolved)
        val rebound = ScopeTargetResolver.rebind(pending, layout, true, layout.address { 0x20000600 })!!
        assertTrue(rebound.resolved)
        assertEquals(0x20000604L, rebound.address)
        assertEquals(channel.channelId, rebound.channelId)
    }

    @Test
    fun firstSampleAfterRebindBreaksCurveWithoutCountingProgrammingTimeAsMissingSamples() {
        val series = SampleSeries()
        val channel = ScopeVariable("value", 0x20000100, 1, ValueFormat.U8)
        series.appendSample(1_000_000, byteArrayOf(1), channel, 1_000_000, 1024)
        val missing = series.appendSample(100_000_000, byteArrayOf(2), channel.copy(address = 0x20000200),
            1_000_000, 1024, breakBefore = true)
        assertEquals(0, missing)
        assertTrue(series[1].gapBefore)
        assertEquals(2.0f, series[1].value, 0f)
    }

    @Test
    fun unresolvedChannelDoesNotShowStaleAddressOrValue() {
        val variable = ScopeVariable("removed", 0x20000100, 4, ValueFormat.F32, expression = "removed", resolved = false)
        val model = ScopeChannelTableModel()
        model.update(listOf(variable), mapOf(variable.address to 99f))
        model.setCursorValues(mapOf(variable.name to 99f))
        assertEquals("待定位", model.getValueAt(0, 3))
        assertEquals("-", model.getValueAt(0, 5))
        assertEquals("-", model.getValueAt(0, 6))
    }
}
