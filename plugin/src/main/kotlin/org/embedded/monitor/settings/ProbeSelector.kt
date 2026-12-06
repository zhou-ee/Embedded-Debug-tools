package org.embedded.monitor.settings

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.ProbeInfo
import org.embedded.monitor.scope.withScopeIcon
import org.embedded.monitor.ui.MonitorUiTokens
import com.intellij.icons.AllIcons
import java.awt.BorderLayout
import java.util.concurrent.CompletableFuture
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel

internal class ProbeSelector(
    private val project: Project,
    private val enumerate: () -> CompletableFuture<List<ProbeInfo>> = { AgentService.getInstance(project).enumerateProbes() },
) : JPanel(BorderLayout(JBUI.scale(4), JBUI.scale(2))) {
    private data class Option(val serial: String?, val label: String) {
        override fun toString() = label
    }

    private val options = ComboBox<Option>().apply { getAccessibleContext().accessibleName = "probe-rs 调试探针" }
    private val refresh = JButton().withScopeIcon(AllIcons.Actions.Refresh, "刷新已连接探针")
    private val status = JBLabel("刷新可列出已连接的 USB 探针").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private var choices: List<ProbeInfo>? = null
    private var request = 0
    private var updating = false
    var serial: String = ""
        set(value) {
            field = value
            rebuild()
        }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        options.isEnabled = enabled
        refresh.isEnabled = enabled
        status.isEnabled = enabled
    }

    init {
        add(options, BorderLayout.CENTER)
        add(refresh, BorderLayout.EAST)
        add(status, BorderLayout.SOUTH)
        options.addActionListener {
            if (updating) return@addActionListener
            val option = options.selectedItem as? Option ?: return@addActionListener
            serial = option.serial ?: Messages.showInputDialog(project, "输入探针序列号", "指定探针", null, serial, null)
                ?.trim() ?: serial
        }
        refresh.addActionListener { refreshProbes() }
        rebuild()
    }

    fun cancelRefresh() {
        request++
        refresh.isEnabled = true
    }

    private fun rebuild() {
        val saved = serial
        val devices = choices.orEmpty().mapNotNull { probe ->
            val key = probe.serial?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            Option(key, "${probe.name} · $key")
        }.distinctBy { it.serial }
        val listed = devices.any { it.serial == saved }
        val rows = buildList {
            add(Option("", "自动选择可用探针"))
            addAll(devices)
            if (saved.isNotBlank() && !listed) add(Option(saved, "$saved · ${if (choices == null) "待检查" else "未检测到"}"))
            add(Option(null, "手动输入序列号…"))
        }
        updating = true
        try {
            options.model = DefaultComboBoxModel(rows.toTypedArray())
            options.selectedItem = rows.first { it.serial == saved }
        } finally {
            updating = false
        }
        status.foreground = MonitorUiTokens.secondaryText
        status.text = when {
            choices == null -> "序列号用于 probe-rs，OpenOCD 共用调试时由 CLion 选择探针"
            saved.isNotBlank() && !listed -> "所选探针未连接，probe-rs 仍按该序列号选择"
            choices.orEmpty().isEmpty() -> "未检测到 USB 调试探针"
            else -> "检测到 ${choices.orEmpty().size} 个 USB 探针，${devices.size} 个可按序列号固定"
        }
    }

    private fun refreshProbes() {
        val token = ++request
        refresh.isEnabled = false
        status.foreground = MonitorUiTokens.secondaryText
        status.text = "正在枚举 USB 探针…"
        enumerate().whenComplete { probes, error ->
            UIUtil.invokeLaterIfNeeded {
                if (request != token || project.isDisposed) return@invokeLaterIfNeeded
                refresh.isEnabled = isEnabled
                if (error == null) {
                    choices = probes
                    rebuild()
                } else {
                    status.foreground = MonitorUiTokens.errorForeground
                    status.text = error.cause?.message ?: error.message ?: "探针枚举失败"
                }
            }
        }
    }
}
