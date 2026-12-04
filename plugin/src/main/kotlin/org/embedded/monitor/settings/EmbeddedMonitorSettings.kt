package org.embedded.monitor.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.annotations.XCollection

/** 监视条目持久化（按表达式恢复）。 */
data class PersistedWatchItem(
    var expr: String = "",
    var autoRefresh: Boolean = true,
    /** CLion 求值型监视（无法解析为地址的 C 表达式，断点暂停时由 IDE 调试器求值） */
    var evalOnly: Boolean = false,
    var declarationFile: String = "",
)

data class PersistedTuningItem(
    var expression: String = "",
    var declarationFile: String = "",
    var typeName: String = "",
    var encoding: String = "",
    var size: Int = 0,
)

/** 示波通道持久化。 */
data class PersistedScopeChannel(
    var name: String = "",
    var address: Long = 0,
    var size: Int = 4,
    var encoding: String = "unsigned",
    var format: String = "U32",
    var colorIndex: Int = 0,
    var visible: Boolean = true,
    var customColorRgb: Int = -1,
    var expression: String = "",
    /** 旧配置缺省 false，可按通道名称迁移为符号绑定。 */
    var fixedAddress: Boolean = false,
    var formatOverride: Boolean = false,
    var declarationFile: String = "",
    var useAsXAxis: Boolean = false,
    var displayLane: Int = 1,
)

/**
 * 工程/插件级设置。Storage 文件名沿用模板习惯（embeddedScope.xml → 独立文件名避免冲突）。
 */
@State(name = "EmbeddedMonitor", storages = [Storage("embeddedMonitor.xml")])
@Service(Service.Level.PROJECT)
class EmbeddedMonitorSettings : PersistentStateComponent<EmbeddedMonitorSettings.State> {

    data class State(
        /** agent 可执行文件路径；空 = 自动探测 */
        var agentPath: String = "",
        /** probe-rs / openocd / sim */
        var backend: String = "openocd",
        /** probe-rs 芯片名；空 = 自动探测 */
        var chipTarget: String = "",
        var openocdPath: String = "",
        var scriptsDir: String = "",
        var tclPort: Int = 6666,
        /** 探针序列号（多探针系统按 serial 选择）；空 = 第一个可用探针 */
        var probeSerial: String = "",
        /** true = 只 attach 已运行的 OpenOCD（与 CLion 调试共存），不自行拉起 */
        var attachOnly: Boolean = true,
        /** 调试会话启动时自动开始监视（与调试器共存） */
        var autoStartWithDebug: Boolean = true,
        /** CLion 调试或 OpenOCD 运行中时，自动将后端切换为 openocd attach-only，杜绝 probe-rs 端口冲突 */
        var autoSwitchBackendOnDebug: Boolean = true,
        /** CLion 命中断点/目标暂停时，挂起示波器与实时总线轮询（防 GDB 冲突），仅执行单次快照刷新 */
        var pausePollingOnBreakpoint: Boolean = true,
        var speedHz: Int = 4_000_000,
        /** Fallback for projects saved before rates were kept per source. */
        var scopeFreqHz: Double = 100.0,
        var scopeSwdFreqHz: Double = 0.0,
        var scopeRttFreqHz: Double = 0.0,
        var rttReadLimitBytes: Int = DEFAULT_RTT_READ_LIMIT_BYTES,
        var scopeUartFreqHz: Double = 0.0,
        /** 手动指定 ELF；空 = 自动探测 */
        var elfOverride: String = "",
        var elfAuto: Boolean = true,
        /** SVD 文件路径；空 = 自动探测 */
        var svdPath: String = "",
        /** 寄存器自动刷新频率（Hz）：1, 2, 5, 10 */
        var registerRefreshFreq: Int = 2,
        /** 是否开启动态全局刷新（全部展开项） */
        var registerAutoRefreshAll: Boolean = false,
        /** 勾选了动态刷新的寄存器路径集合 */
        var registerAutoRefreshPaths: MutableSet<String> = mutableSetOf(),
        /** 实时变量监视刷新频率（Hz）：2 ~ 15，默认 5 */
        var watchRefreshFreq: Int = 5,
        var watchItems: MutableList<PersistedWatchItem> = mutableListOf(),
        var tuningItems: MutableList<PersistedTuningItem> = mutableListOf(),
        var scopeChannels: MutableList<PersistedScopeChannel> = mutableListOf(),
        var scopeSplitDisplay: Boolean = false,
        /** 示波数据源：swd（SWD 轮询）/ rtt（RTT 推送）/ uart（串口，待硬件） */
        var scopeSource: String = "swd",
        /** UART 数据源串口号（如 COM5）；空 = 未配置 */
        var scopeSerialPort: String = "",
        /** UART 波特率 */
        var scopeSerialBaud: Int = 921600,
    )

    private val stateLock = Any()
    private var state = State()

    private fun copyState(src: State): State = src.copy(
        registerAutoRefreshPaths = src.registerAutoRefreshPaths.toMutableSet(),
        watchItems = src.watchItems.mapTo(mutableListOf()) { it.copy() },
        tuningItems = src.tuningItems.mapTo(mutableListOf()) { it.copy() },
        scopeChannels = src.scopeChannels.mapTo(mutableListOf()) { it.copy() },
    )

    override fun getState(): State = synchronized(stateLock) { copyState(state) }
    override fun loadState(s: State) = synchronized(stateLock) {
        state = copyState(s)
    }

    val agentPath: String get() = synchronized(stateLock) { state.agentPath }
    val backend: String get() = synchronized(stateLock) { state.backend }
    val chipTarget: String get() = synchronized(stateLock) { state.chipTarget }
    val openocdPath: String get() = synchronized(stateLock) { state.openocdPath }
    val scriptsDir: String get() = synchronized(stateLock) { state.scriptsDir }
    val tclPort: Int get() = synchronized(stateLock) { state.tclPort }
    val probeSerial: String get() = synchronized(stateLock) { state.probeSerial }
    val attachOnly: Boolean get() = synchronized(stateLock) { state.attachOnly }
    val autoStartWithDebug: Boolean get() = synchronized(stateLock) { state.autoStartWithDebug }
    val autoSwitchBackendOnDebug: Boolean get() = synchronized(stateLock) { state.autoSwitchBackendOnDebug }
    val pausePollingOnBreakpoint: Boolean get() = synchronized(stateLock) { state.pausePollingOnBreakpoint }
    val scopeSource: String get() = synchronized(stateLock) { state.scopeSource }
    val scopeSerialPort: String get() = synchronized(stateLock) { state.scopeSerialPort }
    val scopeSerialBaud: Int get() = synchronized(stateLock) { state.scopeSerialBaud }
    fun setScopeSource(v: String) = synchronized(stateLock) { state.scopeSource = v }
    fun setScopeSerialPort(v: String) = synchronized(stateLock) { state.scopeSerialPort = v }
    fun setScopeSerialBaud(v: Int) = synchronized(stateLock) { state.scopeSerialBaud = v }
    val speedHz: Int get() = synchronized(stateLock) { state.speedHz }
    val rttReadLimitBytes: Int get() = synchronized(stateLock) {
        state.rttReadLimitBytes.takeIf(::isValidRttReadLimit) ?: DEFAULT_RTT_READ_LIMIT_BYTES
    }
    fun scopeFrequency(source: String = scopeSource): Double = synchronized(stateLock) {
        val saved = when (source) {
            "rtt" -> state.scopeRttFreqHz
            "uart" -> state.scopeUartFreqHz
            else -> state.scopeSwdFreqHz
        }
        scopeFrequencyForSource(saved.takeIf { it.isFinite() && it > 0 } ?: state.scopeFreqHz, source)
    }

    fun setScopeFrequency(source: String, freq: Double) = synchronized(stateLock) {
        val normalized = scopeFrequencyForSource(freq, source)
        when (source) {
            "rtt" -> state.scopeRttFreqHz = normalized
            "uart" -> state.scopeUartFreqHz = normalized
            else -> state.scopeSwdFreqHz = normalized
        }
    }
    val elfOverride: String get() = synchronized(stateLock) { state.elfOverride }
    val elfAuto: Boolean get() = synchronized(stateLock) { state.elfAuto }
    val svdPath: String get() = synchronized(stateLock) { state.svdPath }
    val registerRefreshFreq: Int get() = synchronized(stateLock) { state.registerRefreshFreq }
    val registerAutoRefreshAll: Boolean get() = synchronized(stateLock) { state.registerAutoRefreshAll }
    val registerAutoRefreshPaths: MutableSet<String> get() = synchronized(stateLock) { state.registerAutoRefreshPaths }
    val watchRefreshFreq: Int get() = synchronized(stateLock) { snapWatchFreq(state.watchRefreshFreq) }
    val watchItems: MutableList<PersistedWatchItem> get() = synchronized(stateLock) { state.watchItems }
    val tuningItems: MutableList<PersistedTuningItem> get() = synchronized(stateLock) { state.tuningItems }
    val scopeChannels: MutableList<PersistedScopeChannel> get() = synchronized(stateLock) { state.scopeChannels }

    fun update(block: (State) -> Unit) = synchronized(stateLock) {
        block(state)
    }

    companion object {
        const val DEFAULT_RTT_READ_LIMIT_BYTES = 128

        fun isValidRttReadLimit(bytes: Int): Boolean = bytes in 4..256 && bytes % 4 == 0

        val VALID_WATCH_FREQS = listOf(2, 5, 10, 15)
        val RTT_SCOPE_RATES_HZ = listOf(100, 200, 500, 1000)

        fun scopeFrequencyLimit(source: String): Double =
            if (source == "rtt" || source == "uart") 1000.0 else 5000.0

        fun scopeFrequencyForSource(freq: Double, source: String): Double {
            val limit = scopeFrequencyLimit(source)
            val bounded = (if (freq.isFinite()) freq else 100.0).coerceIn(1.0, limit)
            return when (source) {
                "rtt" -> RTT_SCOPE_RATES_HZ.minBy { kotlin.math.abs(it - bounded) }.toDouble()
                "uart" -> Math.round(bounded).toDouble()
                else -> bounded
            }
        }

        @JvmStatic
        fun snapWatchFreq(freq: Int): Int {
            return VALID_WATCH_FREQS.minByOrNull { kotlin.math.abs(it - freq) } ?: 5
        }

        @JvmStatic
        fun getInstance(project: com.intellij.openapi.project.Project): EmbeddedMonitorSettings =
            project.getService(EmbeddedMonitorSettings::class.java)
    }
}
