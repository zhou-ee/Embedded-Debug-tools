package org.embedded.monitor.settings

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.NativeDebugView
import org.embedded.monitor.mcp.EmbeddedMonitorMcpAccess
import org.embedded.monitor.mcp.McpDebugPermission
import org.embedded.monitor.mcp.McpDebugPermissions
import org.embedded.monitor.mcp.NativeMcpServerStatus
import org.embedded.monitor.ui.MonitorUiTokens
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JPanel

internal class McpSelfCheckDialog(private val project: Project) : DialogWrapper(project) {
    private val serverStatus = ApplicationManager.getApplication().getService(NativeMcpServerStatus::class.java)
    private val report = JBTextArea(13, 69).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = MonitorUiTokens.monoFont(Font.PLAIN, 11.5f)
        border = JBUI.Borders.empty(6)
        getAccessibleContext().accessibleName = "MCP 自检结果"
    }
    private val debug = JButton("打开 CLion 调试视图", AllIcons.Toolwindows.ToolWindowDebugger).apply {
        addActionListener {
            val session = NativeDebugView.current(project) ?: run {
                refresh()
                return@addActionListener
            }
            close(OK_EXIT_CODE)
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed && !NativeDebugView.open(project, session)) {
                    Messages.showInfoMessage(project, "当前调试会话已结束或视图不可用。", "CLion 调试")
                }
            }
        }
    }

    init {
        title = "MCP 自检"
        setOKButtonText("关闭")
        init()
        refresh()
    }

    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel() = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        add(JBScrollPane(report), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(6), 0)).apply {
            add(JButton("刷新", AllIcons.Actions.Refresh).apply { addActionListener { refresh() } })
            add(JButton("复制报告", AllIcons.Actions.Copy).apply {
                addActionListener {
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(report.text), null)
                }
            })
            add(JButton("CLion MCP 设置…", AllIcons.General.Settings).apply {
                isEnabled = serverStatus != null
                addActionListener {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, { configurable ->
                        (configurable as? SearchableConfigurable)?.id == "com.intellij.mcpserver.settings"
                    }, null)
                    refresh()
                }
            })
            add(debug)
        }, BorderLayout.SOUTH)
    }

    private fun refresh() {
        val access = EmbeddedMonitorMcpAccess.getInstance(project)
        val enabled = McpDebugPermissions.enabled.value
        val session = NativeDebugView.current(project)
        val service = AgentService.getInstance(project)
        val scopes = service.scopeMcpFrame()
        debug.isEnabled = session != null
        report.text = buildString {
            val server = when (serverStatus?.isRunning()) {
                true -> "运行中"
                false -> "未运行"
                null -> "MCP Server 插件不可用"
            }
            appendLine("CLion MCP 服务  $server")
            appendLine("本项目数据读取  ${if (access.isEnabled()) "允许" else "关闭"}")
            for ((permission, label) in listOf(McpDebugPermission.START to "启动调试与附加",
                McpDebugPermission.CONTROL to "执行控制与断点", McpDebugPermission.WRITE to "写入变量与求值")) {
                appendLine("$label  ${if (permission in enabled) "允许" else "关闭"}")
            }
            appendLine("CLion 原生调试会话  ${session?.sessionName ?: "暂无"}")
            appendLine("活动暂停快照  ${scopes.debugPause?.pauseId ?: "暂无"}")
            appendLine()
            appendLine("在已连接的客户端运行 embedded_mcp_self_check，可检查该连接的实际工具列表及过滤状态。")
        }
        report.caretPosition = 0
    }
}
