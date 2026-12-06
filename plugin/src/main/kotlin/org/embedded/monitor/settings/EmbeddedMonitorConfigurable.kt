package org.embedded.monitor.settings

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.TitledSeparator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.cmake.OpenOcdConfigReader
import org.embedded.monitor.mcp.EmbeddedMonitorMcpAccess
import org.embedded.monitor.mcp.McpDebugPermission
import org.embedded.monitor.mcp.McpDebugPermissions
import org.embedded.monitor.ui.MonitorUiTokens
import org.embedded.monitor.ui.WrapLayout
import java.awt.FlowLayout
import java.io.File
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/** Settings → Tools → Embedded Monitor。 */
class EmbeddedMonitorConfigurable(private val project: Project) : Configurable {

    private val settings get() = EmbeddedMonitorSettings.getInstance(project)

    private val agentPathField = TextFieldWithBrowseButton(JBTextField(32).apply {
        emptyText.text = "留空则自动探测（环境变量 / 开发目录 / PATH）"
    })
    private val backendCombo = JComboBox(DefaultComboBoxModel(arrayOf("openocd", "probe-rs", "sim"))).apply {
        toolTipText = "选择采样后端：openocd（与 CLion 调试共存）/ probe-rs（直连高速）/ sim（本地仿真）"
    }
    private val chipTargetField = JBTextField(24).apply {
        emptyText.text = "留空自动识别，如 STM32H723VGTx"
        toolTipText = "仅 probe-rs 后端需要；留空则自动根据工程配置与 ELF 识别"
    }
    private val openocdPathField = TextFieldWithBrowseButton(JBTextField(28).apply {
        emptyText.text = "留空自动探测 openocd 可执行文件"
    })
    private val scriptsDirField = TextFieldWithBrowseButton(JBTextField(28).apply {
        emptyText.text = "留空自动探测 OpenOCD scripts 目录"
    })
    private val tclPortSpinner = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(6666, 1, 65535, 1)).apply {
        toolTipText = "OpenOCD Tcl RPC 端口（默认 6666；须在板级 .cfg 末尾配置 tcl_port 6666）"
    }
    private val probeSelector = ProbeSelector(project)
    private val attachOnlyCheck = JBCheckBox("attach-only：仅连接已运行的 OpenOCD（与 CLion 调试共存）", true)
    private val autoStartCheck = JBCheckBox("调试会话启动时自动开始监视", true)
    private val autoSwitchCheck = JBCheckBox("调试中自动切换为 OpenOCD attach-only（防止 probe-rs 端口冲突断联）", true)
    private val pauseOnBpCheck = JBCheckBox("命中断点暂停时挂起高频轮询（避免干扰 GDB 单步/恢复，仅单次快照刷新）", true)
    private val speedSpinner = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(4_000_000, 100_000, 50_000_000, 100_000)).apply {
        toolTipText = "SWD 通信时钟频率（Hz），仅直连模式生效"
    }
    private val scopeFrequency = ScopeFrequencyField()
    private val rttReadLimitField = JBTextField(6).apply {
        emptyText.text = "128"
        toolTipText = "请输入 4–256 字节之间的 4 字节倍数，默认 128 字节。"
    }
    private val rttValidationLabel = JBLabel(" ").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private var rateSource = "swd"
    private val watchFreqCombo = com.intellij.openapi.ui.ComboBox(EmbeddedMonitorSettings.VALID_WATCH_FREQS.map { "$it Hz" }.toTypedArray()).apply {
        toolTipText = "实时变量监视默认刷新率（2–15 Hz）"
    }
    private val mcpAccessCheck = JBCheckBox("允许 MCP 客户端只读访问本项目的示波和实时监视数据")
    private val mcpDebugChecks = mapOf(
        McpDebugPermission.START to JBCheckBox("允许启动调试（运行配置可能烧录固件）"),
        McpDebugPermission.CONTROL to JBCheckBox("允许执行控制和断点操作（暂停、恢复、单步、停止）"),
        McpDebugPermission.WRITE to JBCheckBox("允许写入目标变量和求值（表达式可能调用目标函数）"),
    )
    private var loadedDebugPermissions = emptySet<McpDebugPermission>()
    private val elfOverrideField = TextFieldWithBrowseButton(JBTextField(32).apply {
        emptyText.text = "留空则按构建目录与 CMake File API 自动探测"
    })
    private val elfAutoCheck = JBCheckBox("自动从 CLion 构建路径探测 ELF（CMake File API / 构建目录扫描）", true)
    private val detectedLabel = JBLabel("").apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }
    private var browseWired = false
    private var panel: JComponent? = null

    override fun getDisplayName(): String = "Embedded Monitor（实时变量监视与示波器）"

    private fun hintLabel(text: String): JBLabel = JBLabel(text).apply {
        font = JBFont.small()
        foreground = MonitorUiTokens.secondaryText
    }

    private fun wireBrowseButtonsOnce() {
        if (browseWired) return
        browseWired = true

        fun bindBrowse(
            field: TextFieldWithBrowseButton,
            title: String,
            description: String,
            chooseFiles: Boolean,
            chooseFolders: Boolean,
            extensions: Set<String>? = null,
        ) {
            field.addActionListener {
                var descriptor = FileChooserDescriptor(chooseFiles, chooseFolders, false, false, false, false).apply {
                    this.title = title
                    this.description = description
                }
                if (extensions != null) {
                    descriptor = descriptor.withFileFilter { f ->
                        val ext = f.extension?.lowercase()
                        ext == null || ext in extensions
                    }
                }
                val initial = field.text.trim().takeIf { it.isNotEmpty() }?.let(::File)
                    ?.let { if (it.exists()) it else it.parentFile }
                    ?: project.basePath?.let(::File)
                val initialVf = initial?.let { LocalFileSystem.getInstance().findFileByIoFile(it) }
                val chosen = FileChooser.chooseFile(descriptor, project, initialVf) ?: return@addActionListener
                field.text = chosen.path
            }
        }

        bindBrowse(agentPathField, "选择 Agent 可执行文件", "选择 embedded-clion-agent 可执行文件", chooseFiles = true, chooseFolders = false)
        bindBrowse(openocdPathField, "选择 OpenOCD 可执行文件", "选择 openocd 可执行文件", chooseFiles = true, chooseFolders = false)
        bindBrowse(scriptsDirField, "选择 OpenOCD scripts 目录", "选择 OpenOCD 内置 scripts 根目录", chooseFiles = false, chooseFolders = true)
        bindBrowse(
            elfOverrideField,
            "选择固件 ELF 文件",
            "选择用于符号表解析的固件构建产物 (.elf / .axf / .out)",
            chooseFiles = true,
            chooseFolders = false,
            extensions = setOf("elf", "axf", "out"),
        )
    }

    private fun updateRttValidationHint() {
        val raw = rttReadLimitField.text.trim()
        val parsed = raw.toIntOrNull()
        if (parsed != null && EmbeddedMonitorSettings.isValidRttReadLimit(parsed)) {
            rttValidationLabel.foreground = MonitorUiTokens.secondaryText
            rttValidationLabel.text = "合法（4–256 字节，4 字节倍数，默认 128）"
        } else {
            rttValidationLabel.foreground = MonitorUiTokens.errorForeground
            rttValidationLabel.text = "须为 4–256 之间的 4 字节倍数（当前值无法保存）"
        }
    }

    override fun createComponent(): JComponent {
        wireBrowseButtonsOnce()
        val diagActions = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(2))).apply {
            add(JButton("从当前运行配置识别", AllIcons.Actions.Find).apply {
                toolTipText = "读取 CLion OpenOCD 运行配置并重新扫描构建目录 ELF"
                addActionListener { rescanProjectConfigAsync() }
            })
            add(JButton("连接诊断…", AllIcons.General.InspectionsEye).apply {
                toolTipText = "查看当前调试会话、探针枚举与 ELF 绑定诊断报告"
                addActionListener { ConnectionDiagnosticsDialog(project).show() }
            })
        }
        val globalMcpBanner = JBLabel("以下 3 项为全局应用级授权，对当前 CLion 实例中打开的所有项目生效", AllIcons.General.Warning, JBLabel.LEFT).apply {
            font = JBFont.small().asBold()
            foreground = MonitorUiTokens.warningForeground
            iconTextGap = JBUI.scale(6)
            border = JBUI.Borders.emptyTop(4)
        }
        val rttRow = JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            add(rttReadLimitField)
            add(rttValidationLabel)
        }

        panel = FormBuilder.createFormBuilder()
            .addComponent(TitledSeparator("连接与探针"))
            .addLabeledComponent("采样后端：", backendCombo)
            .addLabeledComponent("调试探针：", probeSelector)
            .addLabeledComponent("probe-rs 芯片名：", chipTargetField)
            .addComponentToRightColumn(hintLabel("留空自动识别（仅 probe-rs 后端使用）"))
            .addLabeledComponent("OpenOCD 可执行文件：", openocdPathField)
            .addLabeledComponent("OpenOCD scripts 目录：", scriptsDirField)
            .addLabeledComponent("OpenOCD Tcl RPC 端口：", tclPortSpinner)
            .addLabeledComponent("Agent 可执行文件：", agentPathField)
            .addComponentToRightColumn(attachOnlyCheck)
            .addComponentToRightColumn(autoStartCheck)
            .addComponentToRightColumn(autoSwitchCheck)
            .addComponentToRightColumn(pauseOnBpCheck)
            .addComponentToRightColumn(diagActions)
            .addComponent(TitledSeparator("示波器与采样参数"))
            .addLabeledComponent("SWD 时钟 (Hz)：", speedSpinner)
            .addLabeledComponent("示波采样率 (Hz)：", scopeFrequency)
            .addLabeledComponent("RTT 单次读取上限 (字节)：", rttRow)
            .addLabeledComponent("实时变量刷新率：", watchFreqCombo)
            .addComponent(TitledSeparator("固件与符号表 (ELF)"))
            .addLabeledComponent("ELF 路径覆盖：", elfOverrideField)
            .addComponentToRightColumn(elfAutoCheck)
            .addComponentToRightColumn(detectedLabel)
            .addComponent(TitledSeparator("AI / MCP 权限"))
            .addComponentToRightColumn(mcpAccessCheck)
            .addComponentToRightColumn(JButton("MCP 自检…", AllIcons.General.Settings).apply {
                addActionListener { McpSelfCheckDialog(project).show() }
            })
            .addComponentToRightColumn(globalMcpBanner)
            .apply { mcpDebugChecks.values.forEach { addComponentToRightColumn(it) } }
            .addComponent(TitledSeparator("OpenOCD 共存提示"))
            .addComponent(hintLabel("attach-only + OpenOCD 后端时，先在 CLion 启动「OpenOCD 下载并运行」，本插件经 Tcl RPC(6666) 读内存且不抢占调试器。"))
            .addComponent(hintLabel("CLion 默认禁用 Tcl 端口，请确保板级 .cfg 末尾包含「tcl_port 6666」。"))
            .addComponentFillVertically(JPanel(), 0)
            .panel

        backendCombo.addActionListener { updateBackendFieldStates() }
        rttReadLimitField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = updateRttValidationHint()
        })
        applyFromSettings()

        // 扫描构建目录/CMake File API 是磁盘 IO，不能在 EDT 同步做（设置页卡顿）
        refreshDetectedLabelAsync()
        return panel ?: JBLabel("设置初始化失败")
    }

    internal fun updateBackendFieldStates() {
        val selected = backendCombo.selectedItem as? String
        val isOcd = selected == "openocd"
        val isProbeRs = selected == "probe-rs"
        val isSim = selected == "sim"
        attachOnlyCheck.isEnabled = isOcd
        tclPortSpinner.isEnabled = isOcd
        openocdPathField.isEnabled = isOcd
        scriptsDirField.isEnabled = isOcd
        chipTargetField.isEnabled = isProbeRs
        probeSelector.isEnabled = !isSim
        speedSpinner.isEnabled = !isSim
    }

    private fun detectCandidatesText(): String {
        val cands = AgentService.getInstance(project).listElfCandidates()
        return if (cands.isEmpty()) "当前工程未探测到 ELF（构建后刷新）"
        else "探测到 ${cands.size} 个 ELF：${cands.take(3).joinToString { it.file.name }}${if (cands.size > 3) " …" else ""}"
    }

    private fun refreshDetectedLabelAsync() {
        detectedLabel.text = "正在扫描 ELF …"
        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            val text = runCatching { detectCandidatesText() }.getOrElse { "ELF 探测失败: ${it.message}" }
            com.intellij.util.ui.UIUtil.invokeLaterIfNeeded { detectedLabel.text = text }
        }
    }

    private fun rescanProjectConfigAsync() {
        detectedLabel.text = "正在读取 CLion 运行配置与构建产物…"
        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            val cfg = runCatching { OpenOcdConfigReader.readAll(project).firstOrNull() }.getOrNull()
            val elfSummary = runCatching { detectCandidatesText() }.getOrElse { "ELF 探测失败: ${it.message}" }
            com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                val cfgPart = cfg?.let { "运行配置「${it.name}」(board=${it.boardConfig ?: "未设"}, gdb=${it.gdbPort ?: 3333}) · " } ?: ""
                detectedLabel.text = "$cfgPart$elfSummary"
            }
        }
    }

    private fun applyFromSettings() {
        val s = settings.state
        agentPathField.text = s.agentPath
        backendCombo.selectedItem = s.backend
        chipTargetField.text = s.chipTarget
        openocdPathField.text = s.openocdPath
        scriptsDirField.text = s.scriptsDir
        tclPortSpinner.value = s.tclPort
        probeSelector.serial = s.probeSerial
        attachOnlyCheck.isSelected = s.attachOnly
        autoStartCheck.isSelected = s.autoStartWithDebug
        autoSwitchCheck.isSelected = s.autoSwitchBackendOnDebug
        pauseOnBpCheck.isSelected = s.pausePollingOnBreakpoint
        speedSpinner.value = s.speedHz
        rateSource = s.scopeSource
        scopeFrequency.showRate(rateSource, settings.scopeFrequency(rateSource))
        rttReadLimitField.text = settings.rttReadLimitBytes.toString()
        updateRttValidationHint()
        watchFreqCombo.selectedItem = "${EmbeddedMonitorSettings.snapWatchFreq(s.watchRefreshFreq)} Hz"
        mcpAccessCheck.isSelected = EmbeddedMonitorMcpAccess.getInstance(project).isEnabled()
        loadDebugPermissions()
        elfOverrideField.text = s.elfOverride
        elfAutoCheck.isSelected = s.elfAuto
        updateBackendFieldStates()
    }

    override fun isModified(): Boolean {
        val s = settings.state
        val currentSelectedWatchFreq = watchFreqCombo.selectedItem?.toString()?.substringBefore(" ")?.toIntOrNull() ?: 5
        return agentPathField.text.trim() != s.agentPath.trim() ||
            backendCombo.selectedItem != s.backend ||
            chipTargetField.text.trim() != s.chipTarget.trim() ||
            openocdPathField.text.trim() != s.openocdPath.trim() ||
            scriptsDirField.text.trim() != s.scriptsDir.trim() ||
            (tclPortSpinner.value as Int) != s.tclPort ||
            probeSelector.serial != s.probeSerial ||
            attachOnlyCheck.isSelected != s.attachOnly ||
            autoStartCheck.isSelected != s.autoStartWithDebug ||
            autoSwitchCheck.isSelected != s.autoSwitchBackendOnDebug ||
            pauseOnBpCheck.isSelected != s.pausePollingOnBreakpoint ||
            (speedSpinner.value as Int) != s.speedHz ||
            scopeFrequency.rateHz != settings.scopeFrequency(rateSource) ||
            rttReadLimitField.text.trim().toIntOrNull() != settings.rttReadLimitBytes ||
            // 两侧都过 snapWatchFreq 归一，避免存量非法值导致"应用"按钮永久点亮
            currentSelectedWatchFreq != EmbeddedMonitorSettings.snapWatchFreq(s.watchRefreshFreq) ||
            mcpAccessCheck.isSelected != EmbeddedMonitorMcpAccess.getInstance(project).isEnabled() ||
            selectedDebugPermissions() != loadedDebugPermissions ||
            elfOverrideField.text.trim() != s.elfOverride.trim() ||
            elfAutoCheck.isSelected != s.elfAuto
    }

    override fun apply() {
        val rttReadLimit = rttReadLimitField.text.trim().toIntOrNull()
            ?.takeIf { EmbeddedMonitorSettings.isValidRttReadLimit(it) }
            ?: throw ConfigurationException("RTT 单次读取上限须为 4–256 字节之间的 4 字节倍数。")
        val selectedWatchFreq = watchFreqCombo.selectedItem?.toString()?.substringBefore(" ")?.toIntOrNull() ?: 5
        val snappedWatchFreq = EmbeddedMonitorSettings.snapWatchFreq(selectedWatchFreq)
        val oldElfOverride = settings.elfOverride
        val oldElfAuto = settings.elfAuto
        val oldPausePolling = settings.pausePollingOnBreakpoint
        val oldWatchFreq = settings.watchRefreshFreq
        val oldRttReadLimit = settings.rttReadLimitBytes
        EmbeddedMonitorMcpAccess.getInstance(project).setEnabled(mcpAccessCheck.isSelected)
        val selected = selectedDebugPermissions()
        if (selected != loadedDebugPermissions) {
            val current = McpDebugPermissions.enabled.value
            McpDebugPermissions.setEnabled((current - (loadedDebugPermissions - selected)) + (selected - loadedDebugPermissions))
        }
        loadDebugPermissions()
        val newElfOverride = elfOverrideField.text.trim()
        val newElfAuto = elfAutoCheck.isSelected
        settings.update { s ->
            s.agentPath = agentPathField.text.trim()
            s.backend = backendCombo.selectedItem as String
            s.chipTarget = chipTargetField.text.trim()
            s.openocdPath = openocdPathField.text.trim()
            s.scriptsDir = scriptsDirField.text.trim()
            s.tclPort = tclPortSpinner.value as Int
            s.probeSerial = probeSelector.serial
            s.attachOnly = attachOnlyCheck.isSelected
            s.autoStartWithDebug = autoStartCheck.isSelected
            s.autoSwitchBackendOnDebug = autoSwitchCheck.isSelected
            s.pausePollingOnBreakpoint = pauseOnBpCheck.isSelected
            s.speedHz = speedSpinner.value as Int
            s.watchRefreshFreq = snappedWatchFreq
            s.rttReadLimitBytes = rttReadLimit
            s.elfOverride = newElfOverride
            s.elfAuto = newElfAuto
        }
        val svc = runCatching { org.embedded.monitor.agent.AgentService.getInstance(project) }.getOrNull()
        if (oldWatchFreq != snappedWatchFreq) svc?.setWatchFreq(snappedWatchFreq.toDouble())
        if (oldRttReadLimit != rttReadLimit) svc?.pushRttReadLimit()
        if (scopeFrequency.rateHz != settings.scopeFrequency(rateSource)) {
            if (svc == null) settings.setScopeFrequency(rateSource, scopeFrequency.rateHz)
            else svc.setScopeFreq(scopeFrequency.rateHz, rateSource)
        }
        if (oldPausePolling != pauseOnBpCheck.isSelected) svc?.pushScopeTargets()
        if (svc != null && (newElfOverride != oldElfOverride || newElfAuto != oldElfAuto)) {
            if (newElfOverride.isNotBlank()) {
                val f = File(newElfOverride)
                if (f.isFile) svc.loadElf(f, "手动指定")
            } else if (newElfAuto) {
                svc.autoDetectElf()
            }
        }
    }

    override fun reset() {
        applyFromSettings()
        refreshDetectedLabelAsync()
    }

    private fun selectedDebugPermissions() = mcpDebugChecks.filterValues { it.isSelected }.keys

    private fun loadDebugPermissions() {
        loadedDebugPermissions = McpDebugPermissions.enabled.value
        mcpDebugChecks.forEach { (permission, check) -> check.isSelected = permission in loadedDebugPermissions }
    }

    override fun disposeUIResources() {
        probeSelector.cancelRefresh()
        // 设置页关闭后释放全部 Swing 组件引用，避免持有 spinner/面板图
        panel = null
    }

    /** 从 CLion 的 OpenOCD 运行配置预填充 board-config。 */
    fun suggestFromRunConfig() {
        val cfg = OpenOcdConfigReader.readAll(project).firstOrNull() ?: return
        if (cfg.boardConfig != null && openocdPathField.text.isBlank()) {
            // board config 是 .cfg 文件路径，不是 openocd 可执行文件；这里只展示提示
            detectedLabel.text = "检测到 OpenOCD 运行配置「${cfg.name}」：board=${cfg.boardConfig} gdb=${cfg.gdbPort}"
        }
    }
}
