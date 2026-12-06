package org.embedded.monitor.settings

import com.intellij.execution.RunManager
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.ConnectionDiagnostics
import org.embedded.monitor.ui.MonitorUiTokens
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.util.Locale
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities

internal class ConnectionDiagnosticsDialog(private val project: Project) : DialogWrapper(project) {
    private val service = AgentService.getInstance(project)
    private val report = JBTextArea(16, 68).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = MonitorUiTokens.monoFont(Font.PLAIN, 11.5f)
        border = JBUI.Borders.empty(6)
        getAccessibleContext().accessibleName = "嵌入式连接和固件详情"
    }
    private val refresh = JButton("刷新状态与探针", AllIcons.Actions.Refresh)
    private val copy = JButton("复制报告", AllIcons.Actions.Copy).apply {
        addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(report.text), null)
        }
    }

    init {
        title = "嵌入式连接诊断"
        setOKButtonText("关闭")
        init()
        refresh.addActionListener { refresh() }
        render("点击刷新可枚举 USB 探针")
    }

    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel() = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        add(JBScrollPane(report), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(6), 0)).apply {
            add(refresh)
            add(copy)
        }, BorderLayout.SOUTH)
    }

    private fun refresh() {
        refresh.isEnabled = false
        render("正在枚举 USB 探针…")
        service.enumerateProbes().whenComplete { probes, error ->
            SwingUtilities.invokeLater {
                if (isDisposed || project.isDisposed) return@invokeLater
                refresh.isEnabled = true
                val message = if (error != null) error.cause?.message ?: error.message ?: "探针枚举失败"
                else if (probes.isEmpty()) "未检测到 USB 探针"
                else probes.joinToString("\n") { probe -> "${probe.name} · ${probe.serial ?: "无序列号"}" }
                render(message, probePresent = probes?.any { it.serial == service.connectionDiagnostics().probeSerial })
            }
        }
    }

    private fun render(probes: String, probePresent: Boolean? = null) {
        val state = service.connectionDiagnostics()
        val profile = RunManager.getInstance(project).selectedConfiguration?.name
        report.text = connectionReport(state, profile, probes, probePresent)
        report.caretPosition = 0
    }
}

internal fun connectionReport(state: ConnectionDiagnostics, profile: String?, probes: String, probePresent: Boolean?): String = buildString {
    appendLine("CLion 调试会话  ${state.debugSession ?: "暂无"}")
    appendLine("CLion 所选运行配置  ${profile ?: "暂无"}")
    val target = when (state.targetState) {
        "running" -> "目标运行中"
        "halted" -> "目标已暂停"
        "connecting" -> "正在连接"
        else -> "目标未连接"
    }
    appendLine("Agent  ${if (state.agentRunning) "已启动" else "未启动"} · $target")
    val backend = state.backend?.let { if (state.attachOnly == true) "$it · attach-only" else it } ?: "尚未建立"
    appendLine("采样后端  $backend（设置 ${state.configuredBackend}）")
    appendLine("Agent 确认的采样源  ${state.acknowledgedSource ?: "尚未确认"}（设置 ${state.configuredSource}）")
    appendLine(String.format(Locale.ROOT, "收到采样  %.1f Hz", state.actualRateHz))
    appendLine()
    appendLine("probe-rs 设置序列号  ${state.probeSerial ?: "自动选择"}")
    if (state.probeSerial != null && probePresent == false) appendLine("所选探针未检测到")
    if (state.attachOnly == true) appendLine("共享 OpenOCD 的探针由 CLion 调试配置管理")
    appendLine(probes)
    appendLine()
    appendLine("本地 ELF  ${state.elfPath ?: if (state.bindingPending) "等待绑定" else "暂无"}")
    state.elfSource?.let { appendLine("ELF 来源  $it") }
    state.elfSha256?.let { appendLine("ELF SHA-256  $it") }
    appendLine("板上固件  未核验")
    state.error?.let { appendLine(); appendLine("最后错误  $it") }
}
