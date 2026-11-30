package org.embedded.monitor.agent

import com.intellij.execution.ui.RunnerLayoutUi
import com.intellij.execution.ui.layout.PlaceInGrid
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.content.Content
import javax.swing.Icon
import javax.swing.JComponent

internal enum class DebugMonitorTab(
    private val contentId: String,
    val tabId: Int,
    val displayName: String,
    private val icon: Icon,
    private val previousContentIds: List<String>,
) {
    // A fresh content ID prevents a saved split-pane position from overriding the tab defaults.
    LiveWatch(
        "EmbeddedLiveVariableWatch.Tab", 11800, "实时变量监视", AllIcons.Debugger.Watch,
        listOf("EmbeddedLiveVariableWatch", "EmbeddedLiveWatch"),
    ),
    Registers(
        "EmbeddedRegisterMonitor.Tab", 11801, "寄存器实时监视", AllIcons.Debugger.Db_primitive,
        listOf("EmbeddedRegisterMonitor"),
    );

    fun find(ui: RunnerLayoutUi): Content? =
        ui.findContent(contentId) ?: previousContentIds.firstNotNullOfOrNull(ui::findContent)

    fun <T> install(ui: RunnerLayoutUi, createPanel: () -> T) where T : JComponent, T : Disposable {
        for (id in previousContentIds) {
            ui.findContent(id)?.let { ui.removeContent(it, true) }
        }
        if (ui.findContent(contentId) != null) return

        ui.defaults.initTabDefaults(tabId, displayName, icon)
        val panel = createPanel()
        val content = ui.createContent(contentId, panel, displayName, icon, null)
        content.isCloseable = false
        Disposer.register(content, panel)
        ui.addContent(content, tabId, PlaceInGrid.center, false)
    }

    fun remove(ui: RunnerLayoutUi) {
        ui.findContent(contentId)?.let { ui.removeContent(it, true) }
    }
}
