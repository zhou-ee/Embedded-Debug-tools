package org.embedded.monitor

import org.embedded.monitor.agent.ScopeTargetState
import org.junit.Assert.*
import org.junit.Test

class ScopeTargetStateTest {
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
