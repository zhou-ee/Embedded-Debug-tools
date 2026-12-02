package org.embedded.monitor.scope

import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.ProjectRule
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.core.ScopeEventClock
import org.embedded.monitor.core.ScopeEventKind
import org.embedded.monitor.core.ScopeTimelineEvent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ScopeTimelinePanelTest {
    @get:Rule
    val projectRule = ProjectRule()

    @Test
    fun selectionNavigatesAndSurvivesNewEventsWithoutJumpingAgain() {
        EdtTestUtil.runInEdtAndWait<RuntimeException> {
            val jumps = mutableListOf<Long>()
            val panel = ScopeTimelinePanel(projectRule.project, reveal = { jumps.add(it) })
            val first = ScopeTimelineEvent(1, "stream", ScopeEventKind.PAUSE, ScopeEventClock.HOST_OBSERVED, 50, 30, "Pause")
            val second = first.copy(id = 2, kind = ScopeEventKind.GAP, clock = ScopeEventClock.SAMPLE_TIMELINE, anchorNs = 40)
            val list = checkNotNull(UIUtil.findComponentOfType(panel, JBList::class.java))

            panel.setEvents(listOf(first))
            list.selectedIndex = 0
            assertEquals(listOf(30L), jumps)
            panel.setEvents(listOf(first, second))
            assertEquals(first, list.selectedValue)
            assertEquals(listOf(30L), jumps)
            list.selectedIndex = 0
            assertEquals(listOf(30L, 40L), jumps)
        }
    }
}
