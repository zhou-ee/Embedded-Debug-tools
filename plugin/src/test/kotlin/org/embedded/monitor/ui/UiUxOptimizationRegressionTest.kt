package org.embedded.monitor.ui

import com.intellij.testFramework.ProjectRule
import com.intellij.testFramework.runInEdtAndWait
import org.embedded.monitor.core.ScopePalette
import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ScopeWaveformPanel
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.scope.ScopePanel
import org.embedded.monitor.settings.EmbeddedMonitorConfigurable
import com.intellij.openapi.util.Disposer
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.awt.Color
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class UiUxOptimizationRegressionTest {

    @get:Rule
    val projectRule = ProjectRule()

    @Test
    fun lightAndDarkTokensMeetWcagContrastThresholds() {
        val white = Color.WHITE
        val darkHudOpaque = Color(
            MonitorUiTokens.DARK_HUD_BG.red,
            MonitorUiTokens.DARK_HUD_BG.green,
            MonitorUiTokens.DARK_HUD_BG.blue,
        )

        // Every ScopePalette channel color must meet >= 4.5:1 contrast on Light white canvas
        for ((idx, base) in ScopePalette.COLORS.withIndex()) {
            val lightColor = MonitorUiTokens.adaptChannelColor(base, dark = false)
            val ratio = MonitorUiTokens.contrastRatio(lightColor, white)
            assertTrue("Light adapted palette[$idx] contrast was $ratio (< 4.5)", ratio >= 4.5)
        }

        // Light HUD & status pill texts must all meet >= 4.5:1 on white
        val lightTexts = listOf(
            "hudPrimary" to MonitorUiTokens.hudPrimaryText(false),
            "hudCursorA" to MonitorUiTokens.hudCursorAText(false),
            "hudCursorB" to MonitorUiTokens.hudCursorBText(false),
            "hudDelta" to MonitorUiTokens.hudDeltaText(false),
            "pillWarning" to MonitorUiTokens.pillWarningText(false),
            "pillPaused" to MonitorUiTokens.pillPausedText(false),
            "emptyHint" to MonitorUiTokens.emptyHintText(false),
        )
        for ((name, color) in lightTexts) {
            val ratio = MonitorUiTokens.contrastRatio(color, white)
            assertTrue("Light $name contrast was $ratio (< 4.5)", ratio >= 4.5)
        }

        // Dark HUD & status pill texts must meet >= 4.5:1 on dark HUD bg
        val darkTexts = listOf(
            "hudPrimary" to MonitorUiTokens.hudPrimaryText(true),
            "hudCursorA" to MonitorUiTokens.hudCursorAText(true),
            "hudCursorB" to MonitorUiTokens.hudCursorBText(true),
            "hudDelta" to MonitorUiTokens.hudDeltaText(true),
            "pillWarning" to MonitorUiTokens.pillWarningText(true),
            "pillPaused" to MonitorUiTokens.pillPausedText(true),
            "emptyHint" to MonitorUiTokens.emptyHintText(true),
        )
        for ((name, color) in darkTexts) {
            val ratio = MonitorUiTokens.contrastRatio(color, darkHudOpaque)
            assertTrue("Dark $name contrast was $ratio (< 4.5)", ratio >= 4.5)
        }
    }

    @Test
    fun parseUnsignedRegisterInputUsesDecimalDefaultAndSupportsHexAndBinary() {
        // Default decimal prevents 10 -> 0x10 MMIO footgun
        assertEquals(10UL, MonitorUiTokens.parseUnsignedRegisterInput("10", 32))
        assertEquals(16UL, MonitorUiTokens.parseUnsignedRegisterInput("0x10", 32))
        assertEquals(0xFF00UL, MonitorUiTokens.parseUnsignedRegisterInput("0XFF_00", 32))
        assertEquals(0xA5UL, MonitorUiTokens.parseUnsignedRegisterInput("0b1010_0101", 8))
        assertEquals(255UL, MonitorUiTokens.parseUnsignedRegisterInput("255", 8))
        assertNull(MonitorUiTokens.parseUnsignedRegisterInput("256", 8))
        assertNull(MonitorUiTokens.parseUnsignedRegisterInput("-1", 32))
        assertNull(MonitorUiTokens.parseUnsignedRegisterInput("  ", 32))
    }

    @Test
    fun installPopupMenuFiresExactlyOnceOnWindowsAndMacEvents() {
        val target = JPanel()
        var popupCount = 0
        MonitorUiTokens.installPopupMenu(target) { popupCount++ }

        // Windows sequence: pressed(popup=false) -> released(popup=true)
        val winPressed = MouseEvent(target, MouseEvent.MOUSE_PRESSED, 1L, 0, 10, 10, 1, false, MouseEvent.BUTTON3)
        val winReleased = MouseEvent(target, MouseEvent.MOUSE_RELEASED, 2L, 0, 10, 10, 1, true, MouseEvent.BUTTON3)
        target.mouseListeners.forEach {
            it.mousePressed(winPressed)
            it.mouseReleased(winReleased)
        }
        assertEquals("Windows right-click must trigger popup once", 1, popupCount)

        // macOS sequence: pressed(popup=true) -> released(popup=false)
        popupCount = 0
        val macPressed = MouseEvent(target, MouseEvent.MOUSE_PRESSED, 3L, 0, 10, 10, 1, true, MouseEvent.BUTTON1)
        val macReleased = MouseEvent(target, MouseEvent.MOUSE_RELEASED, 4L, 0, 10, 10, 1, false, MouseEvent.BUTTON1)
        target.mouseListeners.forEach {
            it.mousePressed(macPressed)
            it.mouseReleased(macReleased)
        }
        assertEquals("macOS popup trigger must trigger popup once", 1, popupCount)
    }

    @Test
    fun scopeKeyboardShortcutsAndHorizontalPanDeadzoneWork() = SwingUtilities.invokeAndWait {
        val panel = ScopeWaveformPanel()
        panel.size = Dimension(640, 320)
        val v = ScopeVariable("sig", 0x20000000L, 4, ValueFormat.F32)
        val samples = (0..100).map { i -> ScopeSample(i * 100_000_000L, (i % 20).toFloat()) }
        panel.setFrame(mapOf(v.channelId to samples), listOf(v))

        // 1. Horizontal drag with tiny 3px vertical drift must NOT disable autoRange
        val press = MouseEvent(panel, MouseEvent.MOUSE_PRESSED, 1L, 0, 300, 150, 1, false, MouseEvent.BUTTON1)
        val dragHoriz = MouseEvent(panel, MouseEvent.MOUSE_DRAGGED, 2L, 0, 200, 153, 0, false, MouseEvent.BUTTON1)
        val release = MouseEvent(panel, MouseEvent.MOUSE_RELEASED, 3L, 0, 200, 153, 1, false, MouseEvent.BUTTON1)
        panel.mouseListeners.forEach { it.mousePressed(press) }
        panel.mouseMotionListeners.forEach { it.mouseDragged(dragHoriz) }
        panel.mouseListeners.forEach { it.mouseReleased(release) }
        assertFalse("Horizontal drag exits followLatest", panel.isFollowLatest())
        assertTrue("Tiny vertical drift during horizontal pan must keep autoRange enabled", panel.isAutoRange())

        // 2. Deliberate vertical drag DOES disable autoRange
        val pressV = MouseEvent(panel, MouseEvent.MOUSE_PRESSED, 4L, 0, 300, 150, 1, false, MouseEvent.BUTTON1)
        val dragVert = MouseEvent(panel, MouseEvent.MOUSE_DRAGGED, 5L, 0, 302, 195, 0, false, MouseEvent.BUTTON1)
        val relV = MouseEvent(panel, MouseEvent.MOUSE_RELEASED, 6L, 0, 302, 195, 1, false, MouseEvent.BUTTON1)
        panel.mouseListeners.forEach { it.mousePressed(pressV) }
        panel.mouseMotionListeners.forEach { it.mouseDragged(dragVert) }
        panel.mouseListeners.forEach { it.mouseReleased(relV) }
        assertFalse("Deliberate vertical drag must disable autoRange", panel.isAutoRange())

        // 3. Keyboard shortcuts via InputMap / ActionMap
        fun fireKey(keyCode: Int) {
            val key = panel.getInputMap(javax.swing.JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(keyCode, 0))
            assertTrue("Missing binding for keyCode=$keyCode", key != null)
            panel.actionMap.get(key).actionPerformed(ActionEvent(panel, ActionEvent.ACTION_PERFORMED, key.toString()))
        }

        // R restores followLatest & autoRange
        fireKey(KeyEvent.VK_R)
        assertTrue(panel.isFollowLatest())
        assertTrue(panel.isAutoRange())

        // Space toggles pause
        assertFalse(panel.isPaused())
        fireKey(KeyEvent.VK_SPACE)
        assertTrue(panel.isPaused())
        fireKey(KeyEvent.VK_SPACE)
        assertFalse(panel.isPaused())

        // G toggles grid & notifies listener
        var gridNotified: Boolean? = null
        panel.onGridChange = { gridNotified = it }
        fireKey(KeyEvent.VK_G)
        assertFalse(panel.showGrid)
        assertEquals(false, gridNotified)

        // Esc clears timeSelection & notifies
        var selectionCleared = false
        panel.onClearTimeSelectionRequest = { selectionCleared = true }
        panel.setTimeSelection(ScopeMcpBounds(1_000_000_000L, 3_000_000_000L))
        fireKey(KeyEvent.VK_ESCAPE)
        assertTrue(selectionCleared)

        // Paint with paused + selection + hover does not throw even in narrow view
        panel.setPaused(true)
        panel.setTimeSelection(ScopeMcpBounds(1_000_000_000L, 3_000_000_000L))
        val img = BufferedImage(640, 320, BufferedImage.TYPE_INT_ARGB)
        val g2 = img.createGraphics()
        try {
            panel.paint(g2)
        } finally {
            g2.dispose()
        }
    }

    @Test
    fun monoFontDisplaysBothCjkChineseAndAsciiHexGlyphs() {
        val sampleText = "[agent] 实时日志 MCP 自检：已连接 0x2000e11c RTT 慢排空=285"
        for (size in listOf(10.5f, 11.5f, 12f)) {
            val font = MonitorUiTokens.monoFont(java.awt.Font.PLAIN, size)
            val missing = font.canDisplayUpTo(sampleText)
            assertEquals("monoFont($font) failed to display char index $missing ('${sampleText.getOrNull(missing)}')", -1, missing)
        }
    }

    @Test
    fun scopePanelShowsDropDiagnosticsOnlyInBottomBarNotTopToolbar() {
        runInEdtAndWait {
            val panel = ScopePanel(projectRule.project)
            try {
                val layout = panel.layout as BorderLayout
                val topControls = layout.getLayoutComponent(BorderLayout.NORTH) as Container
                val bottomBar = layout.getLayoutComponent(BorderLayout.SOUTH) as Container
                val droppedLabel = ScopePanel::class.java.getDeclaredField("droppedLabel").apply { isAccessible = true }
                    .get(panel) as JLabel

                fun containsComponent(root: Container, target: Component): Boolean {
                    for (c in root.components) {
                        if (c === target) return true
                        if (c is Container && containsComponent(c, target)) return true
                    }
                    return false
                }

                assertFalse("droppedLabel must NOT be in top toolbar", containsComponent(topControls, droppedLabel))
                assertTrue("droppedLabel MUST be in bottom status bar", containsComponent(bottomBar, droppedLabel))

                // Verify RTT mode hides external "Hz" label to avoid "1000 Hz Hz" duplication
                val unitLabel = ScopePanel::class.java.getDeclaredField("scopeFreqUnitLabel").apply { isAccessible = true }
                    .get(panel) as JLabel
                val syncMethod = ScopePanel::class.java.getDeclaredMethod("syncScopeFrequency", String::class.java).apply { isAccessible = true }
                syncMethod.invoke(panel, "rtt")
                assertFalse("External Hz unit label must hide in RTT mode", unitLabel.isVisible)
                syncMethod.invoke(panel, "swd")
                assertTrue("External Hz unit label must show in SWD numeric spinner mode", unitLabel.isVisible)
            } finally {
                Disposer.dispose(panel)
            }
        }
    }

    @Test
    fun wrapLayoutIncreasesPreferredHeightWhenConstrainedNarrow() {
        val bar = JPanel(WrapLayout(java.awt.FlowLayout.LEFT, 4, 2))
        repeat(6) {
            bar.add(JButton("Btn$it").apply { preferredSize = Dimension(80, 26) })
        }
        bar.setSize(600, 100)
        val wideHeight = bar.preferredSize.height
        bar.setSize(200, 100)
        val narrowHeight = bar.preferredSize.height
        assertTrue("Expected wrapped height ($narrowHeight) > single-row height ($wideHeight)", narrowHeight >= wideHeight * 2)
    }

    @Test
    fun configurableBackendStatesAndWhitespaceTrimConsistency() {
        runInEdtAndWait {
            val configurable = EmbeddedMonitorConfigurable(projectRule.project)
            try {
                configurable.createComponent()
                assertFalse("Fresh configurable must not be modified", configurable.isModified())

                // Trailing whitespace in text fields should NOT make isModified() true vs trimmed saved state
                val agentField = EmbeddedMonitorConfigurable::class.java.getDeclaredField("agentPathField").apply { isAccessible = true }
                    .get(configurable) as com.intellij.openapi.ui.TextFieldWithBrowseButton
                agentField.text = agentField.text + "   "
                assertFalse("Trailing spaces must not trigger spurious isModified()", configurable.isModified())

                // Switching backend updates openocdPathField and probeSelector enablement
                val backendCombo = EmbeddedMonitorConfigurable::class.java.getDeclaredField("backendCombo").apply { isAccessible = true }
                    .get(configurable) as JComboBox<*>
                val openocdField = EmbeddedMonitorConfigurable::class.java.getDeclaredField("openocdPathField").apply { isAccessible = true }
                    .get(configurable) as com.intellij.openapi.ui.TextFieldWithBrowseButton
                val probeSelector = EmbeddedMonitorConfigurable::class.java.getDeclaredField("probeSelector").apply { isAccessible = true }
                    .get(configurable) as javax.swing.JComponent

                backendCombo.selectedItem = "openocd"
                assertTrue(openocdField.isEnabled)
                assertTrue(probeSelector.isEnabled)

                backendCombo.selectedItem = "probe-rs"
                assertFalse(openocdField.isEnabled)
                assertTrue(probeSelector.isEnabled)

                backendCombo.selectedItem = "sim"
                assertFalse(openocdField.isEnabled)
                assertFalse(probeSelector.isEnabled)
            } finally {
                configurable.disposeUIResources()
            }
        }
    }
}
