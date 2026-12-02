package org.embedded.monitor.scope

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.ProjectRule
import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.mcp.ScopeMcpChannel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ScopeSpectrumDialogTest {
    @get:Rule
    val projectRule = ProjectRule()

    @Test
    fun createsTheSpectrumDialogWithAnAccessibleChart() {
        EdtTestUtil.runInEdtAndWait<RuntimeException> {
            val samples = List(32) { index -> ScopeSample(index * 1_000_000L, index.toFloat(), rawBits = index.toLong()) }
            val channel = ScopeMcpChannel("1", "signal", ValueFormat.I32, false, true, 0L, 31_000_000L, samples)
            val dialog = ScopeSpectrumDialog(projectRule.project, listOf(channel), "测试波形")
            try {
                assertEquals("频谱分析 · 测试波形", dialog.title)
                assertEquals("FFT 幅度频谱", ScopeSpectrumChart().getAccessibleContext().accessibleName)
            } finally {
                dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
            }
        }
    }
}
