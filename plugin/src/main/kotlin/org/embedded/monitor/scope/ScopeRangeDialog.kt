package org.embedded.monitor.scope

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import org.embedded.monitor.mcp.ScopeMcpBounds
import java.math.BigDecimal

internal fun scopeSeconds(nanos: Long): String = BigDecimal.valueOf(nanos, 9).stripTrailingZeros().toPlainString()

internal fun scopeNanos(seconds: String): Long? = runCatching {
    BigDecimal(seconds.trim()).scaleByPowerOfTen(9).longValueExact().takeIf { it >= 0 }
}.getOrNull()

internal class ScopeRangeDialog(project: Project, private val retained: ScopeMcpBounds, initial: ScopeMcpBounds) : DialogWrapper(project) {
    private val from = JBTextField(scopeSeconds(initial.fromNs), 19)
    private val to = JBTextField(scopeSeconds(initial.toNs), 19)
    var chosen: ScopeMcpBounds? = null
        private set

    init {
        title = "设置示波时间选区"
        setOKButtonText("应用选区")
        init()
    }

    override fun createCenterPanel() = FormBuilder.createFormBuilder()
        .addComponent(JBLabel("已保留 ${scopeSeconds(retained.fromNs)} ～ ${scopeSeconds(retained.toNs)} s"))
        .addLabeledComponent("起点（s）", from)
        .addLabeledComponent("终点（s）", to)
        .panel

    override fun getPreferredFocusedComponent() = from

    override fun doValidate(): ValidationInfo? {
        val start = scopeNanos(from.text) ?: return ValidationInfo("请输入有效的秒数，最多精确到纳秒。", from)
        val end = scopeNanos(to.text) ?: return ValidationInfo("请输入有效的秒数，最多精确到纳秒。", to)
        if (start !in retained.fromNs until retained.toNs) return ValidationInfo("起点超出保留范围。", from)
        if (end <= start || end > retained.toNs) return ValidationInfo("终点须晚于起点，并在保留范围内。", to)
        return null
    }

    override fun doOKAction() {
        if (doValidate() != null) return
        chosen = ScopeMcpBounds(checkNotNull(scopeNanos(from.text)), checkNotNull(scopeNanos(to.text)))
        super.doOKAction()
    }
}
