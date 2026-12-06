package org.embedded.monitor.scope

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import org.embedded.monitor.core.ScopeEventKind
import org.embedded.monitor.core.ScopeTimelineEvent
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.agent.NativeDebugView
import org.embedded.monitor.mcp.ScopeMcpIncident
import org.embedded.monitor.ui.MonitorUiTokens
import com.google.gson.GsonBuilder
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.Action
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

internal class ScopeTimelinePanel(
    private val project: Project,
    private val reveal: (Long) -> Boolean,
    private val evidence: (ScopeTimelineEvent) -> String? = { null },
    private val saveFault: ((ScopeTimelineEvent) -> Unit)? = null,
) : JPanel(BorderLayout(0, JBUI.scale(3))) {
    private val events = JBList<ScopeTimelineEvent>().apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = "暂无时间线事件（暂停、断点与硬件异常将记录于此）"
        getAccessibleContext().accessibleName = "示波器事件时间线"
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): java.awt.Component {
                val event = value as? ScopeTimelineEvent ?: return super.getListCellRendererComponent(list, value, index, selected, focus)
                val anchor = event.anchorNs?.let { String.format(Locale.ROOT, "%.6f s", it / 1e9) } ?: "无采样锚点"
                val text = "$anchor  ${event.kind.label} · ${event.detail}"
                val comp = super.getListCellRendererComponent(list, text, index, selected, focus)
                if (!selected && event.kind == ScopeEventKind.FAULT) {
                    comp.foreground = MonitorUiTokens.errorForeground
                }
                return comp
            }
        }
    }
    private val status = JBLabel("暂无事件").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private val details = JButton().withScopeIcon(AllIcons.Actions.Preview, "查看所选事件现场")
    private val source = JButton().withScopeIcon(AllIcons.Actions.EditSource, "转到异常栈 PC 对应源码")
    private val debug = JButton().withScopeIcon(AllIcons.Toolwindows.ToolWindowDebugger, "打开此暂停对应的 CLion 调试会话")
    private val save = JButton().withScopeIcon(AllIcons.ToolbarDecorator.Export, "保存故障前波形与现场")
    private var replacing = false

    init {
        border = JBUI.Borders.empty(1, 4, 3, 4)
        add(JBScrollPane(events).apply { preferredSize = Dimension(0, JBUI.scale(84)) }, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(status, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
                if (saveFault != null) add(save)
                add(details)
                add(source)
                add(debug)
            }, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
        events.addListSelectionListener {
            if (!it.valueIsAdjusting && !replacing) updateSelection(jump = true)
        }
        details.addActionListener { events.selectedValue?.let(::showDetails) }
        source.addActionListener { openSource() }
        debug.addActionListener {
            val pause = events.selectedValue?.pauseId ?: return@addActionListener
            val session = AgentService.getInstance(project).scopePausedSession(pause)
            if (session == null || !NativeDebugView.open(project, session)) {
                Messages.showInfoMessage(project, "该暂停现场已结束或当前调试视图不可用。", "CLion 调试")
            }
        }
        save.addActionListener { events.selectedValue?.let { saveFault?.invoke(it) } }
        updateSelection(jump = false)
    }

    fun setEvents(items: List<ScopeTimelineEvent>) {
        val selected = events.selectedValue?.id
        replacing = true
        try {
            val newest = items.asReversed()
            events.setListData(newest.toTypedArray())
            events.selectedIndex = newest.indexOfFirst { it.id == selected }
            if (events.selectedIndex >= 0) events.ensureIndexIsVisible(events.selectedIndex)
        } finally {
            replacing = false
        }
        updateSelection(jump = false)
    }

    private fun updateSelection(jump: Boolean) {
        val event = events.selectedValue
        details.isEnabled = event != null
        source.isEnabled = event?.fault?.source != null
        debug.isVisible = event?.pauseId != null
        save.isEnabled = event?.fault != null && event.anchorNs != null
        val anchor = event?.anchorNs
        val outside = jump && anchor != null && !reveal(anchor)
        status.text = when {
            event == null && events.model.size == 0 -> "暂无事件"
            event == null -> "选择事件以定位波形"
            outside -> "此事件无法在当前波形定位 · ${event.clock.label}"
            else -> event.clock.label
        }
    }

    private fun showDetails(event: ScopeTimelineEvent) {
        val text = buildString {
            appendLine(event.detail)
            appendLine(event.clock.label)
            appendLine("主机观察时间  ${timeFormat.format(Instant.ofEpochMilli(event.observedAtEpochMs))}")
            event.anchorNs?.let { appendLine("采样锚点  $it ns") }
            event.previousSampleNs?.let { appendLine("上一采样  $it ns") }
            event.fault?.let { fault ->
                appendLine()
                mapOf("CPUID" to fault.cpuid, "CFSR" to fault.cfsr, "HFSR" to fault.hfsr,
                    "MMFAR" to fault.mmfar, "BFAR" to fault.bfar, "停机 PC" to fault.handlerPc,
                    "EXC_RETURN" to fault.excReturn).forEach { (label, word) ->
                    appendLine("$label  ${word?.let(::hex) ?: "—"}")
                }
                fault.frame?.let { frame ->
                    appendLine()
                    appendLine("异常栈候选 · ${frame.stack.uppercase(Locale.ROOT)} ${hex(frame.stackPointer)}")
                    appendLine("PC ${hex(frame.pc)}  LR ${hex(frame.lr)}  xPSR ${hex(frame.xpsr)}")
                    appendLine("R0 ${hex(frame.r0)}  R1 ${hex(frame.r1)}  R2 ${hex(frame.r2)}  R3 ${hex(frame.r3)}  R12 ${hex(frame.r12)}")
                }
                fault.source?.let { appendLine("${it.file}:${it.line}") }
            }
            evidence(event)?.let { appendLine(); appendLine(it) }
        }
        object : DialogWrapper(project) {
            init { title = event.kind.label; setOKButtonText("关闭"); init() }
            override fun createActions(): Array<Action> = arrayOf(okAction)
            override fun createCenterPanel() = diagnosticText(text)
        }.show()
    }

    private fun openSource() {
        val location = events.selectedValue?.fault?.source ?: return
        val path = File(location.file).let { file ->
            if (file.isAbsolute) file else project.basePath?.let { File(it, location.file) } ?: file
        }
        val file = LocalFileSystem.getInstance().findFileByIoFile(path)
        if (file == null) Messages.showInfoMessage(project, "当前工程无法打开 ${location.file}", "异常源码")
        else OpenFileDescriptor(project, file, location.line - 1, 0).navigate(true)
    }

    private fun hex(word: Long) = "0x%08X".format(Locale.ROOT, word)

    companion object {
        private val timeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
    }
}

internal fun timelineEvidence(event: ScopeTimelineEvent, incident: ScopeMcpIncident?): String? =
    incident?.takeIf { it.pause.pauseId == event.pauseId }?.let { timelineGson.toJson(it) }

private val timelineGson = GsonBuilder().setPrettyPrinting().serializeNulls().create()
