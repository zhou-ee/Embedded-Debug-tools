package org.embedded.monitor

import org.embedded.monitor.agent.AgentService.DynamicWatchTarget
import org.embedded.monitor.agent.DynamicWatchSubscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DynamicWatchSubscriptionsTest {
    @Test
    fun panelsOnlyReplaceTheirOwnRequestsAndSharedReadsKeepTheirWidestView() {
        val subscriptions = DynamicWatchSubscriptions()
        val toolWindow = Any()
        val debugTab = Any()
        val shared = DynamicWatchTarget("shared", 0x2000_1000, 4, autoRefresh = true)
        val wide = shared.copy(size = 32, autoRefresh = false)
        val other = DynamicWatchTarget("other", 0x2000_2000, 8)

        assertEquals(mapOf(shared.id to shared), subscriptions.replace(toolWindow, listOf(shared)))
        assertEquals(mapOf(shared.id to wide.copy(autoRefresh = true), other.id to other),
            subscriptions.replace(debugTab, listOf(wide, other)))
        assertNull(subscriptions.replace(toolWindow, listOf(shared)))
        assertEquals(mapOf(shared.id to wide, other.id to other), subscriptions.replace(toolWindow, emptyList()))
        assertEquals(emptyMap<String, DynamicWatchTarget>(), subscriptions.replace(debugTab, emptyList()))
    }
}
