package org.embedded.monitor

import com.intellij.execution.ui.RunnerLayoutUi
import com.intellij.execution.ui.layout.PlaceInGrid
import com.intellij.execution.ui.layout.impl.RunnerLayoutUiImpl
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.ProjectRule
import org.embedded.monitor.agent.DebugMonitorTab
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import javax.swing.JPanel

class DebugMonitorTabTest {
    @get:Rule
    val projectRule = ProjectRule()

    @Test
    fun existingSplitPanePositionsDoNotAffectMonitorTabs() {
        val project = projectRule.project
        EdtTestUtil.runInEdtAndWait<Throwable> {
            val owner = Disposer.newDisposable()
            try {
                val ui = RunnerLayoutUi.Factory.getInstance(project)
                    .create(javaClass.name, "Debugger", "Test session", owner)
                checkMonitorTabs(ui)
            } finally {
                Disposer.dispose(owner)
            }
        }
    }

    private fun checkMonitorTabs(ui: RunnerLayoutUi) {
        val layout = (ui as RunnerLayoutUiImpl).layout
        val debugger = ui.createContent("debugger", JPanel(), "Threads & Variables", null, null)
        ui.addContent(debugger, 0, PlaceInGrid.center, false)

        val previousIds = listOf("EmbeddedLiveWatch", "EmbeddedLiveVariableWatch", "EmbeddedRegisterMonitor")
        for (id in previousIds) {
            val previous = ui.createContent(id, JPanel(), id, null, null)
            ui.addContent(previous, 0, PlaceInGrid.bottom, false)
            assertEquals(0, layout.getStateFor(previous).tabIndex)
        }

        val panels = DebugMonitorTab.entries.associateWith { TestPanel() }
        for ((tab, panel) in panels) {
            tab.install(ui) { panel }
        }
        for ((tab, panel) in panels) {
            val content = checkNotNull(tab.find(ui))
            assertSame(panel, content.component)
            assertEquals(tab.tabId, layout.getStateFor(content).tabIndex)
            assertEquals(PlaceInGrid.center, layout.getStateFor(content).placeInGrid)
            assertFalse(content.isCloseable)
            tab.install(ui) { error("Existing panel must be reused") }
            assertSame(content, tab.find(ui))
        }

        assertSame(debugger, ui.findContent("debugger"))
        assertEquals(0, layout.getStateFor(debugger).tabIndex)
        for (id in previousIds) assertNull(ui.findContent(id))

        for ((tab, panel) in panels) {
            tab.remove(ui)
            assertNull(tab.find(ui))
            assertTrue(panel.disposed)
        }
    }

    private class TestPanel : JPanel(), Disposable {
        var disposed = false
            private set

        override fun dispose() {
            disposed = true
        }
    }
}
