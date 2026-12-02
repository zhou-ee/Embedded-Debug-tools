package org.embedded.monitor.settings

import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.ProjectRule
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.agent.ProbeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CompletableFuture
import javax.swing.JButton
import javax.swing.JComboBox

class ProbeSelectorTest {
    @get:Rule val projectRule = ProjectRule()

    @Test
    fun remembersPinnedProbeWhenRefreshOnlyFindsAnotherProbe() {
        lateinit var selector: ProbeSelector
        lateinit var refresh: JButton
        lateinit var choices: JComboBox<*>
        var detected = listOf(ProbeInfo(name = "CMSIS-DAP", serial = "A"), ProbeInfo(name = "ST-LINK", serial = "B"))
        EdtTestUtil.runInEdtAndWait<RuntimeException> {
            selector = ProbeSelector(projectRule.project) { CompletableFuture.completedFuture(detected) }
            selector.serial = "A"
            refresh = selector.components.filterIsInstance<JButton>().single()
            choices = checkNotNull(UIUtil.findComponentOfType(selector, JComboBox::class.java))
            refresh.doClick(0)
        }
        EdtTestUtil.runInEdtAndWait<RuntimeException> {
            assertTrue(choices.selectedItem.toString(), choices.selectedItem.toString().contains("CMSIS-DAP"))
            detected = detected.drop(1)
            refresh.doClick(0)
        }
        EdtTestUtil.runInEdtAndWait<RuntimeException> {
            assertEquals("A", selector.serial)
            assertTrue(choices.selectedItem.toString(), choices.selectedItem.toString().contains("未检测到"))
        }
    }
}
