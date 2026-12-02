package org.embedded.monitor.scope

import com.intellij.icons.AllIcons
import com.google.gson.GsonBuilder
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.mcp.ScopeDiagnosticRecord
import org.embedded.monitor.mcp.ScopeDiagnosticStore
import org.embedded.monitor.mcp.ScopeMcpData
import org.embedded.monitor.mcp.ScopeMcpRange
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.Action
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel

internal class ScopeDiagnosticDialog(
    private val project: Project,
    private val store: ScopeDiagnosticStore,
    records: List<ScopeDiagnosticRecord>,
) : DialogWrapper(project) {
    private val list = JBList(records).apply {
        selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        accessibleContext.accessibleName = "本地示波诊断记录"
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, selected: Boolean, focus: Boolean): java.awt.Component {
                val row = value as? ScopeDiagnosticRecord
                val text = row?.let {
                    val timestamp = date.format(Instant.ofEpochMilli(it.savedAtEpochMs))
                    val snapshot = if (it.hasSnapshot) " · 含调试现场" else ""
                    "$timestamp  ${it.title} · ${it.channels.size} 通道$snapshot"
                }.orEmpty()
                return super.getListCellRendererComponent(list, text, index, selected, focus)
            }
        }
    }
    private val compare = JButton().withScopeIcon(AllIcons.Actions.Diff, "对比所选诊断记录", "选择两条记录后对比").apply { isEnabled = false }
    private var loading = false

    init {
        title = "本地诊断记录"
        setOKButtonText("打开")
        setCancelButtonText("关闭")
        init()
        list.addListSelectionListener { updateActions() }
        compare.addActionListener { compareSelected() }
        if (records.isNotEmpty()) list.selectedIndex = 0
        updateActions()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
        preferredSize = Dimension(JBUI.scale(610), JBUI.scale(320))
        add(JBLabel("选择一条记录回放，或选择两条记录对比。"), BorderLayout.NORTH)
        add(JBScrollPane(list), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply { add(compare) }, BorderLayout.SOUTH)
    }

    override fun getPreferredFocusedComponent(): JComponent = list

    override fun doOKAction() {
        val item = list.selectedValuesList.singleOrNull() ?: return
        load({
            val frame = store.replay(item.recordId)
            val rows = ScopeMcpData.read(frame, frame.channels.map { it.id }, ScopeMcpRange(null, null),
                null, includeStatistics = true).channels
            Triple(frame, rows, gson.toJson(store.details(item.recordId)))
        }) { (frame, rows, details) ->
            val variables = frame.channels.mapIndexed { index, channel ->
                val id = index.toLong()
                channel.id to ScopeVariable(channel.name, id, channel.format.byteSize, channel.format, index, channelId = id)
            }.toMap()
            ScopeReplayDialog(project, rows, variables, checkNotNull(frame.captureBounds),
                frame.channels.associateBy { it.id }, item.title, details, frame.timeline.orEmpty(), frame.incident).show()
        }
    }

    private fun compareSelected() {
        val selected = list.selectedValuesList.sortedBy { it.savedAtEpochMs }
        if (selected.size != 2) return
        load({ gson.toJson(store.compare(selected[0].recordId, selected[1].recordId)) }) { result ->
            object : DialogWrapper(project) {
                init { title = "诊断对比 · 较早记录为基准"; init() }
                override fun createActions(): Array<Action> = arrayOf(okAction)
                override fun createCenterPanel() = diagnosticText(result)
            }.show()
        }
    }

    private fun <T> load(work: () -> T, show: (T) -> Unit) {
        if (loading) return
        loading = true
        updateActions()
        val app = ApplicationManager.getApplication()
        val modality = ModalityState.stateForComponent(list)
        app.executeOnPooledThread {
            val result = runCatching(work)
            app.invokeLater({
                if (project.isDisposed || isDisposed) return@invokeLater
                loading = false
                updateActions()
                result.fold(show) { Messages.showErrorDialog(project, it.message ?: "无法读取诊断记录。", title) }
            }, modality)
        }
    }

    private fun updateActions() {
        isOKActionEnabled = !loading && list.selectedIndices.size == 1
        compare.isEnabled = !loading && list.selectedIndices.size == 2
    }

    companion object {
        private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
        private val gson = GsonBuilder().setPrettyPrinting().serializeNulls().create()
    }
}
