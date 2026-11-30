package org.embedded.monitor

import org.embedded.monitor.agent.ScopeFrameState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopeFrameStateTest {
    @Test
    fun arrivingSamplesDoNotStarveRenderingOrPermitDisplayToMoveBackward() {
        val state = ScopeFrameState()
        val displayed = state.stamp
        state.samplesChanged()
        val inFlight = state.stamp
        state.samplesChanged()
        val latest = state.stamp

        assertTrue(inFlight.canReplace(displayed, latest))
        assertTrue(latest.canReplace(inFlight, latest))
        assertFalse(inFlight.canReplace(latest, latest))
        assertFalse(latest.canReplace(latest, latest))
    }

    @Test
    fun invalidationRejectsInFlightFramesEvenIfSelectionReturnsToTheSameChannel() {
        val state = ScopeFrameState()
        val oldFrame = state.stamp
        state.invalidate()
        val otherAxis = state.stamp
        state.invalidate()
        val axisRestored = state.stamp
        assertFalse(oldFrame.canReplace(null, axisRestored))
        assertFalse(otherAxis.canReplace(null, axisRestored))
        assertTrue(axisRestored.canReplace(oldFrame, axisRestored))

        state.invalidate()
        val cleared = state.stamp
        assertFalse(axisRestored.canReplace(oldFrame, cleared))
        assertTrue(cleared.canReplace(axisRestored, cleared))
    }
}
