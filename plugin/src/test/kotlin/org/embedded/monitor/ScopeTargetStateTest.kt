package org.embedded.monitor

import org.embedded.monitor.agent.ScopeTargetState
import org.embedded.monitor.core.ScopeVariable
import org.junit.Assert.*
import org.junit.Test

class ScopeTargetStateTest {
    @Test
    fun limitsLegacyTargetsWhileStillMergingAliasesWithinTheLimit() {
        val valid = List(66) { ScopeVariable("v$it", 0x2000_0000L + 64 * it, 4) }
        val unresolved = valid.first().copy(address = 0x8000L, resolved = false)
        val invalid = valid.first().copy(address = 0xFFFF_FFFFL, size = 2)
        val alias = valid.first().copy(name = "alias", size = 8)

        val sizes = ScopeTargetState.readSizes(listOf(unresolved, invalid) + valid + alias)

        assertEquals(valid.take(64).map { it.address }, sizes.keys.toList())
        assertEquals(8, sizes.getValue(alias.address))
        assertEquals(4, sizes.getValue(valid[63].address))
    }

    @Test
    fun rapidResumeRejectsBatchesFromBothPreviousStates() {
        val targets = ScopeTargetState()
        val beforePause = targets.stamp.generation
        assertTrue(targets.setSuspended(true))
        val paused = targets.stamp.generation
        assertFalse(targets.stamp.accepts(paused))

        assertTrue(targets.setSuspended(false))
        val resumed = targets.stamp.generation
        assertFalse(targets.setSuspended(false))
        assertFalse(targets.stamp.accepts(beforePause))
        assertFalse(targets.stamp.accepts(paused))
        assertTrue(targets.stamp.accepts(resumed))

        targets.invalidate()
        assertFalse(targets.stamp.accepts(resumed))
        assertTrue(targets.stamp.accepts(targets.stamp.generation))
    }
}
