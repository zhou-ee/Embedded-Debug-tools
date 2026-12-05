package org.embedded.monitor.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import org.embedded.monitor.cmake.DebugFirmwareElf
import org.embedded.monitor.cmake.ElfAutoResolver
import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.SampleSeries
import org.embedded.monitor.core.ScopeXAxis
import org.embedded.monitor.core.ScopeSamples
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ScopeEventKind
import org.embedded.monitor.core.ScopeEventClock
import org.embedded.monitor.core.ScopeTimelineEvent
import org.embedded.monitor.core.SCOPE_TIMELINE_CAPACITY
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.mcp.ScopeMcpChannel
import org.embedded.monitor.mcp.ScopeMcpData
import org.embedded.monitor.mcp.ScopeMcpFrame
import org.embedded.monitor.mcp.ScopeMcpDebugPause
import org.embedded.monitor.mcp.ScopeMcpContext
import org.embedded.monitor.mcp.ScopeMcpFirmware
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.mcp.ScopeSelection
import org.embedded.monitor.mcp.ScopeSelectionState
import org.embedded.monitor.mcp.WatchMcpFrame
import org.embedded.monitor.mcp.WatchMcpValue
import org.embedded.monitor.settings.EmbeddedMonitorSettings
import org.embedded.monitor.settings.PersistedTuningItem
import org.embedded.monitor.watch.WatchExpressionParser
import org.embedded.monitor.watch.WatchItem
import org.embedded.monitor.watch.WatchValueFormatter
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.openapi.application.PathManager
import com.intellij.util.PathUtil
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 工程级 Agent 服务：持有 embedded-clion-agent 进程与连接，统一管理
 * ELF 加载（自动探测 CLion 构建路径）、实时变量监视目标、示波通道与采样缓冲。
 * 所有 agent 回调在 agent-reader 线程到达，仅更新线程安全状态；UI 通过
 * Swing 定时器拉取快照，避免 EDT 洪泛。
 */
class AgentService(private val project: Project) : Disposable {

    private val log = Logger.getInstance(AgentService::class.java)
    private val settings get() = EmbeddedMonitorSettings.getInstance(project)

    // ---------- agent 连接 ----------
    private val clientRef = AtomicReference<AgentClient?>()
    private val scopeConfigLock = Any()
    private var scopeConfigRevision = 0L
    private var scopeSourceRevision = 0L
    private class ScopeSourceRequest(val client: AgentClient, val kind: String, val revision: Long) {
        var acknowledged = false
    }
    private var configuredScopeSource: ScopeSourceRequest? = null
    @Volatile var agentRunning: Boolean = false
        private set
    @Volatile var lastAgentError: String? = null
        private set
    val agentLogs = ArrayDeque<String>() // 最近日志（UI 展示），lock: this
    private fun logLine(s: String) {
        synchronized(agentLogs) {
            agentLogs.addLast(s)
            while (agentLogs.size > 400) agentLogs.removeFirst()
        }
    }

    // ---------- 引擎状态 ----------
    @Volatile var engineState: String = "disconnected" // disconnected / connecting / running / halted
        private set
    @Volatile var currentEffectiveBackend: String = "openocd"
        private set
    @Volatile var currentEffectiveAttachOnly: Boolean = false
        private set
    @Volatile var isAttachedToDebugSession: Boolean = false
        private set
    @Volatile var isHaltedByDebug: Boolean = false
        private set
    @Volatile var engineDescription: String = ""
        private set
    @Volatile var lastEngineError: String? = null
        private set

    // ---------- 调试会话跟踪 ----------
    private val attachedSessions = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<com.intellij.xdebugger.XDebugSession, Boolean>()
    )

    // ---------- CLion 原生求值（XDebuggerEvaluator，复用 IDE 自己的 GDB） ----------
    /** 当前调试会话的求值器：仅断点暂停期有意义；会话结束即置空 */
    @Volatile private var clionEvaluator: com.intellij.xdebugger.evaluation.XDebuggerEvaluator? = null
    @Volatile private var clionEvalSession: com.intellij.xdebugger.XDebugSession? = null

    /** CLion 原生求值是否可用（调试会话激活且调试进程暴露了求值器）。 */
    fun clionEvalAvailable(): Boolean = currentClionEvaluator() != null

    /** 求值型监视的混合升级会改变既有条目的成员结构（地址重定基），递增此修订号
     *  驱动 LiveWatch 面板 rebuildTree。 */
    private val watchStructureRevisionCounter = AtomicLong(0)
    val watchStructureRevision: Long get() = watchStructureRevisionCounter.get()

    /**
     * 取当前调试会话的 CLion 原生求值器（带缓存）。
     * **必须按需重试**：processStarted 瞬间 CIDR 的 getEvaluator() 常返回 null
     * （调试进程尚在初始化），一次性捕获会让 evalOnly 回退永久失效
     * （真机实测 2026-09-29：`pyro::wl_chassis_t::instance()` 添加监视报
     * "无法解析表达式"）。改为每次调用时从存活会话现场获取并缓存。
     */
    private fun currentClionEvaluator(): com.intellij.xdebugger.evaluation.XDebuggerEvaluator? {
        clionEvaluator?.let { return it }
        val session = attachedSessions.firstOrNull() ?: return null
        return runCatching { session.debugProcess?.evaluator }.getOrNull()?.also {
            clionEvaluator = it
            clionEvalSession = session
        }
    }

    /**
     * 经 CLion 原生调试器求值表达式（复用 IDE 自己的 GDB，进程内 API 调用）。
     * 仅在目标暂停时有意义；回调保证至多触发一次：
     * 成功 → (XValue, null)——文本呈现/子项展开经 [ClionEvalBridge] 由调用方按需捕获；
     * 失败 → (null, 错误文本)；求值器不可用/超时 → (null, null)。
     */
    fun evaluateViaClion(expr: String, onResult: (value: Any?, error: String?) -> Unit) {
        val evaluator = currentClionEvaluator()
        if (evaluator == null) {
            onResult(null, null)
            return
        }
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        fun deliver(v: Any?, err: String?) {
            if (delivered.compareAndSet(false, true)) onResult(v, err)
        }
        // 超时兜底：会话中途退出等场景回调可能永不抵达
        val timeout = supervisor.schedule({
            deliver(null, null)
        }, clionEvalTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        ApplicationManager.getApplication().invokeLater {
            try {
                evaluator.evaluate(expr, object : com.intellij.xdebugger.evaluation.XDebuggerEvaluator.XEvaluationCallback {
                    override fun evaluated(result: com.intellij.xdebugger.frame.XValue) {
                        timeout.cancel(false)
                        deliver(result, null)
                    }

                    override fun errorOccurred(errorMessage: String) {
                        timeout.cancel(false)
                        deliver(null, "求值失败: $errorMessage")
                    }

                    override fun invalidExpression(errorMessage: String) {
                        // CIDR 会对无法作为代码片段解析的表达式走此分支（默认实现是
                        // no-op，V1.2.19 里曾让结果静默超时显示"…"）
                        timeout.cancel(false)
                        deliver(null, "表达式无效: $errorMessage")
                    }
                }, null)
            } catch (t: Throwable) {
                timeout.cancel(false)
                log.warn("CLion 求值调用失败: $expr", t)
                deliver(null, null)
            }
        }
    }

    /** 对全部 evalOnly 监视项执行一轮 CLion 求值并刷新 UI（断点暂停时调用）。 */
    private fun refreshEvalOnlyItems() {
        if (watchBindingsSuspended) return
        val items = synchronized(watchItems) { watchItems.filter { it.evalOnly } }
        for (item in items) {
            evaluateViaClion(item.expr) { value, error ->
                // 闩锁等待放后台线程，结果回填后统一刷新 UI
                ApplicationManager.getApplication().executeOnPooledThread {
                    if (!hasCurrentWatchItem(item)) return@executeOnPooledThread
                    when {
                        value != null -> {
                            val pres = ClionEvalBridge.capturePresentation(
                                value as com.intellij.xdebugger.frame.XValue,
                            )
                            item.evalXValue = value
                            item.evalHasChildren = pres?.hasChildren ?: true
                            if (pres != null) {
                                promoteEvalHybrid(item, pres)
                            }
                            item.evalValue = when {
                                pres == null -> "<CLion 求值结果获取超时>"
                                else -> buildString {
                                    pres.typeText?.let { append("{$it} ") }
                                    append(pres.valueText ?: "")
                                }.trim().ifEmpty { "<空值>" }
                            }
                        }
                        error != null -> item.evalValue = "<$error>"
                        else -> item.evalValue = "<求值超时或求值器不可用>"
                    }
                    com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                        watchDataListeners.forEach { runCatching { it() } }
                    }
                }
            }
        }
    }

    /**
     * 调试会话期间挂起引擎状态轮询（停/走由 CLion 调试会话事件即时感知，
     * 引擎无需每 150-600ms 读一次 DHCSR——那是 1kHz 示波空档的主源之一）。
     * 非调试场景保持轮询（外部复位/看门狗停机只有探针能看见）。
     */
    fun setPollSuppression(enabled: Boolean) {
        val client = clientRef.get() ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                client.requestSync(
                    "set_poll_suppression",
                    JsonObject().apply { addProperty("enabled", enabled) },
                    3000,
                )
            }.onFailure { log.warn("set_poll_suppression 失败: $enabled", it) }
        }
    }

    /** 展开 CLion 求值型节点的第一层子项（LiveWatch 树懒展开用）。 */
    fun computeEvalChildren(value: Any): List<Pair<String, Any>>? =
        ClionEvalBridge.computeChildren(value as com.intellij.xdebugger.frame.XValue)?.map { it.name to (it.value as Any) }

    /**
     * 混合升级：GDB 求值结果为指针/引用时，把该固定地址升级为常规内存监视通道。
     * 布局推导见 [EvalHybridPromoter]（纯函数）；升级后 item 进入 watch 目标下发，
     * 运行时按现有链路持续读取；下次断点重求值后地址随之更新。
     */
    private fun promoteEvalHybrid(item: WatchItem, pres: ClionEvalBridge.Presentation) {
        val result = EvalHybridPromoter.promote(pres.valueText, pres.typeText, elfVariables) ?: return
        // 求值结果未变（地址/布局一致）：只更新引用对象，不触发结构重建——
        // 重建会使已展开的树折叠（用户要求：结果不变保持展开状态）
        val changed = item.address != result.address ||
            item.size != result.size ||
            item.evalHasChildren != result.hasChildren ||
            item.node == null
        item.node = result.node
        item.address = result.address
        item.size = result.size
        item.encoding = result.encoding
        item.typeName = result.typeName
        item.evalHasChildren = result.hasChildren
        if (!changed) return
        watchStructureRevisionCounter.incrementAndGet()
        logLine(
            "求值型监视「${item.expr}」已升级为固定地址实时监视 @0x${"%08X".format(result.address)}" +
                "（${result.source}，类型 ${result.typeName}，${result.size}B）",
        )
        pushWatchTargets()
    }


    // ---------- ELF ----------
    @Volatile var elfPath: String? = null
        private set
    @Volatile var elfLoaded: Boolean = false
        private set
    @Volatile var elfMtime: Long = 0
    @Volatile var elfSource: String = ""
    @Volatile private var elfVariables: List<SymbolNode> = emptyList()
    @Volatile private var cachedSourceTypeIndex: SymtabSourceTypeResolver.SourceTypeIndex? = null
    private val gson = com.google.gson.Gson()
    private val elfLoadLock = Any()
    private var elfDiscoveryFuture: CompletableFuture<File?>? = null
    private val elfLoadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "embedded-monitor-elf").apply { isDaemon = true }
    }
    @Volatile private var elfRequest = 0L
    @Volatile private var elfLoadFuture: CompletableFuture<Boolean>? = null
    @Volatile private var debugElfProcess: XDebugProcess? = null
    @Volatile private var debugFirmwareFrameConfirmed: XDebugProcess? = null
    @Volatile var watchBindingsSuspended = false
        private set
    val isElfBindingPending: Boolean get() = elfLoadFuture?.isDone == false
    @Volatile var watchBindingEpoch: Long = 0
        private set

    /** LiveWatch 节点展示格式手动覆盖（key = fullPath；值如 F32/I32/U32/HEX/BOOL）。 */
    val watchFormatOverrides = ConcurrentHashMap<String, String>()

    fun watchFormatOverride(fullPath: String): String? = watchFormatOverrides[fullPath]

    fun setWatchFormatOverride(fullPath: String, format: String?) {
        if (format.isNullOrBlank()) {
            watchFormatOverrides.remove(fullPath)
        } else {
            watchFormatOverrides[fullPath] = format
        }
    }

    // ---------- 监视 / 示波 ----------
    val watchItems = CopyOnWriteArrayList(settings.watchItems.map { saved ->
        WatchItem.unbound(saved.expr, saved.autoRefresh, saved.evalOnly, saved.declarationFile.ifBlank { null })
    })
    private val scopeChannelSequence = AtomicLong()
    @Volatile internal var scopeXAxisChannelId: Long? = null
        private set
    val scopeVariables = run {
        val (channels, xAxisId) = ScopeTargetResolver.restoreChannels(settings.scopeChannels, scopeChannelSequence::incrementAndGet)
        scopeXAxisChannelId = xAxisId
        CopyOnWriteArrayList(channels)
    }
    private val colorSeq = AtomicInteger((scopeVariables.maxOfOrNull { it.colorIndex } ?: -1) + 1)
    @Volatile private var incompleteScopeRoots: Set<String> = emptySet()
    @Volatile private var elfSymbolsByName: ElfSymbolsByName = emptyMap()

    data class DynamicWatchTarget(
        val id: String,
        val address: Long,
        val size: Int,
        val autoRefresh: Boolean = true,
    )
    private val dynamicWatchTargets = ConcurrentHashMap<String, DynamicWatchTarget>()
    private val dynamicWatchSubscriptions = DynamicWatchSubscriptions()

    // The debug tool window disposes its panel at the end of a session.
    // Only the EDT reads or writes the paths needed by the next panel.
    private val liveWatchDebugExpansions = mutableSetOf<String>()

    private val watchDataListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addWatchDataListener(listener: () -> Unit) {
        watchDataListeners.add(listener)
    }

    fun removeWatchDataListener(listener: () -> Unit) {
        watchDataListeners.remove(listener)
    }

    private val stateListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    fun addStateListener(listener: (String) -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: (String) -> Unit) {
        stateListeners.remove(listener)
    }

    fun updateDynamicWatchTargets(owner: Any, targets: Collection<DynamicWatchTarget>, bindingEpoch: Long) {
        val newReads = synchronized(dynamicWatchTargets) {
            if (disposed || bindingEpoch != watchBindingEpoch || watchBindingsSuspended) return
            val merged = dynamicWatchSubscriptions.replace(owner, targets) ?: return
            if (dynamicWatchTargets == merged) return
            val newReads = merged.values.filter { target ->
                val old = dynamicWatchTargets[target.id]
                old == null || old.size != target.size || old.address != target.address
            }
            (dynamicWatchTargets.keys - merged.keys).forEach { watchValues.remove(it) }
            newReads.forEach { watchValues.remove(it.id) }
            dynamicWatchTargets.keys.retainAll(merged.keys)
            dynamicWatchTargets.putAll(merged)
            newReads
        }
        pushWatchTargets()
        if (engineState == "running" || engineState == "halted") {
            for (target in newReads) {
                readMem(target.address, target.size).whenComplete { bytes, err ->
                    if (err == null && bytes.size == target.size && bindingEpoch == watchBindingEpoch &&
                        dynamicWatchTargets[target.id] == target
                    ) {
                        watchValues[target.id] = bytes
                        watchDataListeners.forEach { runCatching { it() } }
                    }
                }
            }
        }
    }

    fun releaseDynamicWatchTargets(owner: Any) = updateDynamicWatchTargets(owner, emptyList(), watchBindingEpoch)

    private fun clearDynamicWatchTargets() = synchronized(dynamicWatchTargets) {
        dynamicWatchSubscriptions.clear()
        dynamicWatchTargets.clear()
    }

    // ---------- 采样缓冲 ----------
    private val watchValues = ConcurrentHashMap<String, ByteArray>()
    @Volatile var watchHalted: Boolean = false
        private set
    private val bufLock = Any()
    private val scopeSeries = LinkedHashMap<Long, SampleSeries>()
    private val scopeGapPending = mutableSetOf<Long>()
    private val scopeTargetState = ScopeTargetState()
    private val scopeFrames = ScopeFrameState()
    private val scopeMcpRunId = UUID.randomUUID().toString()
    private var scopeMcpEpoch = 0L
    private var scopeMcpPause: Pair<com.intellij.xdebugger.XDebugSession, ScopeMcpDebugPause>? = null
    @Volatile internal var scopeSelection: ScopeSelection? = null
        private set
    private val scopeTimeline = ArrayDeque<ScopeTimelineEvent>()
    private var scopeTimelineSequence = 0L
    private var observedAgentState: String? = null
    private val scopeDebugKeys = java.util.IdentityHashMap<com.intellij.xdebugger.XDebugSession, String>()
    @Volatile private var scopeMcpFirmware: ScopeMcpFirmware? = null
    private var scopeMcpFirstNanos: Long? = null
    private var scopeMcpNominalPeriodNs: Long? = null
    private var scopeMcpSawSequence = false
    internal val scopeFrameStamp: ScopeFrameState.Stamp get() = scopeFrames.stamp
    var scopeCapacity: Int = 100_000
    private val scopeSampleCounter = AtomicLong(0)
    private val scopeErrorCounter = AtomicLong(0)
    private val scopeDroppedCounter = AtomicLong(0)
    private val scopeGapCounter = AtomicLong(0)
    /** 传输丢帧：引擎已产出（seq 编号）但 IPC 未送达的样本数——与引擎缺拍分列 */
    private val scopeTransportLostCounter = AtomicLong(0)
    /** 目标侧 edt_scope_dropped_frames 最近读值（null=固件未提供符号/尚未读到） */
    @Volatile var edtScopeTargetDrops: Long? = null
        private set
    /** 最近一批 ScopeData 的到达时刻（引擎楔死检测：期望运行但数据流停摆
     *  而无断连事件 = 引擎卡死不发事件，监督循环据此强制重连） */
    @Volatile private var lastScopeDataAt: Long = 0L
    @Volatile private var wedgeReconnects: Int = 0
    /** 下一批 scopeData 期望的 seq0（-1 = 未知/待重同步） */
    @Volatile private var lastScopeSeqNext = -1L

    /** DWT 数据观察点：用户武装的地址集 + 地址→变量名（命中通知友好显示） */
    private val dwtEdits = DwtWatchpointEdits { ApplicationManager.getApplication().executeOnPooledThread(it) }
    val dwtWatchpoints: Set<Long> get() = dwtEdits.addresses

    /** 武装/更新 DWT 数据观察点（异步非阻塞，UI 线程安全调用；全量覆盖，最多 8 个）。 */
    fun setDwtWatchpointsAsync(addrs: List<Long>): CompletableFuture<Boolean> {
        val targets = addrs.distinct()
        return editDwtWatchpoints { current -> targets.associateWithTo(linkedMapOf()) { current[it] } }
    }

    private fun editDwtWatchpoints(
        edit: (Map<Long, String?>) -> Map<Long, String?>?,
    ): CompletableFuture<Boolean> {
        val client = clientRef.get() ?: return CompletableFuture.completedFuture(false)
        return dwtEdits.enqueue({ targets ->
            val params = JsonObject().apply {
                add("addrs", JsonArray().apply { targets.forEach { add(it) } })
            }
            client.request("set_watchpoints", params, 4000).handle { resp, error ->
                clientRef.get() === client && error == null && resp?.get("ok")?.asBoolean == true
            }
        }) { current -> if (clientRef.get() === client) edit(current) else null }
    }

    /** 武装/更新 DWT 数据观察点（同步版，仅供后台线程调用）。 */
    fun setDwtWatchpoints(addrs: List<Long>): Boolean =
        runCatching { setDwtWatchpointsAsync(addrs).get(5, java.util.concurrent.TimeUnit.SECONDS) }
            .getOrDefault(false)

    /** 读回硬件实际武装的观察点地址（UI 与硬件对齐）。 */
    fun readDwtWatchpoints(): List<Long> {
        val client = clientRef.get() ?: return emptyList()
        val resp = runCatching {
            client.requestSync("read_watchpoints", timeoutMs = 3000)
        }.getOrNull() ?: return emptyList()
        val arr = resp.get("result")?.asJsonArray ?: return emptyList()
        return arr.map { it.asLong }
    }

    /** 异步添加一个 DWT 观察点（地址 + 显示名）；UI 线程安全调用。 */
    fun armDwtWatchpointAsync(addr: Long, label: String): CompletableFuture<Boolean> =
        editDwtWatchpoints { current ->
            when {
                addr in current -> current
                current.size >= 8 -> null
                else -> current + (addr to label)
            }
        }

    fun removeDwtWatchpointAsync(addr: Long): CompletableFuture<Boolean> =
        editDwtWatchpoints { it - addr }

    /** 添加一个 DWT 观察点（同步版，仅供后台线程调用）。 */
    fun armDwtWatchpoint(addr: Long, label: String): Boolean =
        runCatching { armDwtWatchpointAsync(addr, label).get(5, java.util.concurrent.TimeUnit.SECONDS) }
            .getOrDefault(false)

    /** 异步清除全部 DWT 观察点（UI 线程安全调用）。 */
    fun clearAllDwtWatchpointsAsync(): CompletableFuture<Boolean> =
        setDwtWatchpointsAsync(emptyList())

    /** 清除全部 DWT 观察点（同步版，仅供后台线程调用）。 */
    fun clearAllDwtWatchpoints(): Boolean =
        runCatching { clearAllDwtWatchpointsAsync().get(5, java.util.concurrent.TimeUnit.SECONDS) }
            .getOrDefault(false)

    /** 引擎日志事件监听器（实时日志面板等订阅） */
    val logListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    fun setScopeSource(kind: String) {
        val revision = synchronized(scopeConfigLock) {
            if (disposed) return
            settings.setScopeSource(kind)
            configuredScopeSource = null
            resetRttDiagnostics()
            scopeBandwidthWarned.set(false)
            ++scopeSourceRevision
        }
        java.awt.EventQueue.invokeLater {
            if (synchronized(scopeConfigLock) { !disposed && scopeSourceRevision == revision }) {
                scopeSourceListeners.forEach { runCatching { it(kind) } }
            }
        }
        queueScopeSource(revision, userSelection = true)
    }

    private fun queueScopeSource(revision: Long, userSelection: Boolean) {
        synchronized(scopeConfigLock) {
            if (disposed) return
            pushExecutor.execute { applyScopeSource(revision, userSelection) }
        }
    }

    /** Runs on pushExecutor so source and rate commands are sent in order without holding the UI state lock. */
    private fun applyScopeSource(revision: Long, userSelection: Boolean) {
        val client = clientRef.get() ?: return
        val (request, params) = synchronized(scopeConfigLock) {
            if (disposed || revision != scopeSourceRevision || clientRef.get() !== client ||
                configuredScopeSource?.let { it.client === client && it.revision == revision } == true
            ) return
            val kind = settings.scopeSource
            val request = ScopeSourceRequest(client, kind, revision)
            configuredScopeSource = request
            request to JsonObject().apply {
                addProperty("kind", kind)
                addProperty("freq", settings.scopeFrequency(kind))
                if (kind == "uart") {
                    addProperty("port", settings.scopeSerialPort)
                    addProperty("baud", settings.scopeSerialBaud)
                }
            }
        }
        val kind = request.kind
        // Reject in-flight batches now and send the replacement target generation after the source command.
        val refreshTargets = userSelection && synchronized(bufLock) {
            if (scopeVariables.isEmpty()) false else {
                advanceScopeGeneration()
                true
            }
        }
        client.request("set_scope_source", params, 4000).whenComplete { reply, error ->
            if (error == null && reply.get("ok")?.asBoolean == true) {
                synchronized(scopeConfigLock) {
                    if (configuredScopeSource === request && clientRef.get() === client) request.acknowledged = true
                }
                val result = reply.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
                if (result?.get("rateApplied")?.asBoolean != true) pushScopeFrequency(kind, request)
            } else {
                val isCurrent = synchronized(scopeConfigLock) {
                    if (configuredScopeSource !== request || clientRef.get() !== client || disposed) {
                        false
                    } else {
                        configuredScopeSource = null
                        resetRttDiagnostics()
                        true
                    }
                }
                if (isCurrent) {
                    log.warn("set_scope_source ($kind): ${error?.message ?: reply?.get("error")?.asString}")
                    if (userSelection && kind != "swd") java.awt.EventQueue.invokeLater {
                        val shouldNotify = synchronized(scopeConfigLock) {
                            !disposed && desiredRunning.get() && scopeSourceRevision == revision &&
                                configuredScopeSource == null && clientRef.get() === client
                        }
                        if (shouldNotify) notify("数据源切换失败（源暂不可用）")
                    }
                }
            }
        }
        if (refreshTargets) pushScopeTargets()
        if (agentRunning && desiredRunning.get() && engineState == "running") {
            ApplicationManager.getApplication().executeOnPooledThread {
                val effectiveBackend = runCatching { determineEffectiveBackend(kind).backend }.getOrNull()
                    ?: return@executeOnPooledThread
                synchronized(scopeConfigLock) {
                    // connect 在 Agent 内顺序收尾并替换旧引擎，避免 disconnect 与 connect 竞序。
                    if (!disposed && clientRef.get() === client && configuredScopeSource === request &&
                        currentEffectiveBackend != effectiveBackend && desiredRunning.get() && engineState == "running"
                    ) {
                        logLine("数据源切换：有效后端 $currentEffectiveBackend → $effectiveBackend，重连引擎")
                        doConnectEngine()
                    }
                }
            }
        }
    }

    private val scopeSourceListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    internal val scopeSourceListenerCount: Int get() = scopeSourceListeners.size

    /** 同步面板的数据源选择。回调在 EDT 执行，订阅随面板释放。 */
    internal fun addScopeSourceListener(parent: Disposable, listener: (String) -> Unit) {
        scopeSourceListeners.add(listener)
        Disposer.register(parent) { scopeSourceListeners.remove(listener) }
    }

    /** 枚举系统可用串口（agent 经注册表 SERIALCOMM 读取）。 */
    fun listUartPorts(): List<String> {
        val client = clientRef.get() ?: return emptyList()
        val resp = runCatching {
            client.requestSync("list_uart_ports", JsonObject(), 2000)
        }.getOrNull() ?: return emptyList()
        if (resp.get("ok")?.asBoolean != true) return emptyList()
        val arr = resp.get("result")?.asJsonObject?.get("ports")?.asJsonArray ?: return emptyList()
        return arr.map { it.asString }
    }

    /** 最近引擎日志（面板初始化时回填） */
    fun recentAgentLogs(): List<String> = synchronized(agentLogs) { agentLogs.toList() }

    /** 异步继续运行（观察点命中/手动暂停后恢复目标机；UI 线程安全调用）。 */
    fun resumeTargetAsync(): CompletableFuture<Boolean> {
        val client = clientRef.get() ?: return CompletableFuture.completedFuture(false)
        return client.request("resume", timeoutMs = 3000)
            .handle { resp, err -> err == null && (resp?.get("ok")?.asBoolean == true) }
    }

    /** 继续运行（同步版，仅供后台线程调用）。 */
    fun resumeTarget(): Boolean =
        runCatching { resumeTargetAsync().get(4, java.util.concurrent.TimeUnit.SECONDS) }
            .getOrDefault(false)

    @Volatile var isScopePaused: Boolean = false
        set(value) = synchronized(bufLock) {
            if (field != value) {
                field = value
                lastScopeSeqNext = -1L
            }
        }
    @Volatile var continueScopeHistory: Boolean = true
    private var timeOffsetSec = 0.0
    private var lastRawTimeSec = -1.0
    @Volatile private var isNewEngineSession: Boolean = true
    private var lastEmittedTimestampNanos: Long = 0L

    // ---------- 统计 ----------
    @Volatile private var rateWindowStart: Long = 0
    @Volatile private var rateWindowCount: Long = 0
    @Volatile private var lastScopeFrameTime: Long = 0
    @Volatile private var _actualRateHz: Double = 0.0
    val actualRateHz: Double
        get() {
            val now = System.currentTimeMillis()
            synchronized(this) {
                if (lastScopeFrameTime > 0 && now - lastScopeFrameTime > 2000) {
                    _actualRateHz = 0.0
                    rateWindowStart = 0
                    rateWindowCount = 0
                }
                return _actualRateHz
            }
        }

    @Volatile private var watchRateWindowStart: Long = 0
    @Volatile private var watchRateWindowCount: Long = 0
    @Volatile private var lastWatchFrameTime: Long = 0
    @Volatile private var _actualWatchRateHz: Double = 0.0
    val actualWatchRateHz: Double
        get() {
            val now = System.currentTimeMillis()
            synchronized(this) {
                if (lastWatchFrameTime > 0 && now - lastWatchFrameTime > 2000) {
                    _actualWatchRateHz = 0.0
                    watchRateWindowStart = 0
                    watchRateWindowCount = 0
                }
                return _actualWatchRateHz
            }
        }

    // ---------- 监督重连 ----------
    /** 用户期望的引擎状态；true 时监督线程自动拉起重连（指数退避）。 */
    private val desiredRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val hasConnectedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private val supervisor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "embedded-monitor-supervisor").apply { isDaemon = true }
    }
    private val reconnectAttempts = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var connectWatchdog: java.util.concurrent.ScheduledFuture<*>? = null

    /** CLion 原生求值的超时兜底（回调未抵达时置空结果，避免监视项永久停在"…"） */
    private val clionEvalTimeoutMs: Long get() = 8000

    private fun cancelConnectWatchdog() {
        connectWatchdog?.cancel(false)
        connectWatchdog = null
    }

    private fun startConnectWatchdog(timeoutSec: Long = 15) {
        cancelConnectWatchdog()
        connectWatchdog = supervisor.schedule({
            // 若已经处于连接成功态（running 或 halted），看门狗正常退出
            if (engineState == "running" || engineState == "halted") {
                cancelConnectWatchdog()
                return@schedule
            }
            if (engineState == "connecting") {
                logLine("连接超时（${timeoutSec}s 未收到目标连接成功事件），中止连接")
                val lastErr = lastEngineError
                engineState = "disconnected"
                desiredRunning.set(false)
                hasConnectedOnce.set(false)
                val client = clientRef.get()
                client?.let {
                    ApplicationManager.getApplication().executeOnPooledThread {
                        runCatching { it.requestSync("disconnect", timeoutMs = 2000) }
                    }
                }
                val detail = if (!lastErr.isNullOrBlank()) "（最后信息: $lastErr）" else ""
                notify("连接超时：未能在 ${timeoutSec} 秒内连接到目标芯片$detail。若使用 probe-rs 请确认芯片型号；若使用 OpenOCD 请确认已在 CLion 启动调试。")
            }
        }, timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
    }

    // ---------- 推送防抖 ----------
    private val pushExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "embedded-monitor-push").apply { isDaemon = true }
    }
    private val scopePointerExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "embedded-monitor-scope-pointers").apply { isDaemon = true }
    }
    private val watchPushPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val scopePushPending = java.util.concurrent.atomic.AtomicBoolean(false)

    companion object {
        @JvmStatic
        fun getInstance(project: Project): AgentService = project.getService(AgentService::class.java)

        /** agent 可执行文件探测：设置 → 环境变量 → 插件安装目录 bin/ → 工程目录 → 开发目录 → PATH。 */
        @JvmStatic
        @JvmOverloads
        fun locateAgent(configuredPath: String = "", project: Project? = null): String? {
            // 1. 用户手动设置的路径
            if (configuredPath.isNotBlank() && File(configuredPath).isFile) return configuredPath

            // 2. 环境变量
            System.getenv("EMBEDDED_CLION_AGENT")?.let { if (File(it).isFile) return it }

            val ext = if (System.getProperty("os.name").lowercase().contains("win")) ".exe" else ""
            val agentExeName = "embedded-clion-agent$ext"

            // 3. 独立版的 Agent 位于与 lib/ 并列的 bin/ 目录。
            val pluginDir = runCatching {
                (AgentService::class.java.classLoader as? PluginAwareClassLoader)?.pluginDescriptor?.pluginPath?.toFile()
            }.getOrNull()
            runCatching {
                val installedAgent = pluginDir?.resolve("bin/$agentExeName")?.takeIf { it.isFile }
                val bundledAgent = installedAgent ?: findBundledAgent(
                    File(PathUtil.getJarPathForClass(AgentService::class.java)),
                    agentExeName,
                )
                bundledAgent?.let { exe ->
                    ensureExecutable(exe)
                    return exe.canonicalPath
                }
            }

            // 插件类从开发目录加载时，仍可通过配置的插件安装目录查找。
            runCatching {
                val pluginsDir = PathManager.getPluginsDir().toFile()
                if (pluginsDir.isDirectory) {
                    val direct = File(pluginsDir, "embedded-debug-plugin/bin/$agentExeName")
                    if (direct.isFile) {
                        ensureExecutable(direct)
                        return direct.canonicalPath
                    }
                    pluginsDir.listFiles { f -> f.isDirectory && f.name.contains("embedded") }?.forEach { dir ->
                        val exe = File(dir, "bin/$agentExeName")
                        if (exe.isFile) {
                            ensureExecutable(exe)
                            return exe.canonicalPath
                        }
                    }
                }
            }

            // 4. 当前工程 / 源码根目录下的 bin/ 目录与 monorepo 相对路径
            project?.basePath?.let { root ->
                val candidates = listOf(
                    File(root, "bin/$agentExeName"),
                    File(root, "agent/target/release/$agentExeName"),
                    File(root, "agent/target/debug/$agentExeName"),
                    File(root, "../agent/target/release/$agentExeName"),
                    File(root, "../agent/target/debug/$agentExeName"),
                )
                for (c in candidates) {
                    if (c.isFile) {
                        ensureExecutable(c)
                        return c.canonicalPath
                    }
                }
            }

            // 5. 环境变量与系统属性探测
            listOfNotNull(
                System.getenv("EMBEDDED_AGENT_PATH"),
                System.getenv("EMBEDDED_CLION_AGENT"),
                System.getProperty("embedded.agent.path")
            ).forEach { path ->
                val f = File(path)
                if (f.isFile) {
                    ensureExecutable(f)
                    return f.canonicalPath
                } else if (f.isDirectory) {
                    val direct = File(f, agentExeName)
                    if (direct.isFile) {
                        ensureExecutable(direct)
                        return direct.canonicalPath
                    }
                }
            }

            // 6. 系统 PATH
            for (dir in System.getenv("PATH")?.split(File.pathSeparator) ?: emptyList()) {
                val f = File(dir, agentExeName)
                if (f.isFile) return f.canonicalPath
            }

            return null
        }

        internal fun findBundledAgent(pluginJar: File, executableName: String): File? {
            val libDir = pluginJar.parentFile?.takeIf { it.name == "lib" } ?: return null
            val pluginDir = libDir.parentFile ?: return null
            return pluginDir.resolve("bin").resolve(executableName).takeIf { it.isFile }
        }

        private fun ensureExecutable(file: File) {
            if (!System.getProperty("os.name").lowercase().contains("win")) {
                runCatching {
                    if (!file.canExecute()) {
                        file.setExecutable(true, false)
                    }
                }
            }
        }

        fun encodingOf(format: ValueFormat): String = when (format) {
            ValueFormat.F32, ValueFormat.F64 -> "float"
            ValueFormat.I8, ValueFormat.I16, ValueFormat.I32, ValueFormat.I64 -> "signed"
            else -> "unsigned"
        }

        @JvmStatic
        fun extractError(e: Throwable): String? {
            var t: Throwable? = e
            var timeoutMsg: String? = null
            var illegalStateMsg: String? = null

            while (t != null) {
                if (t is java.util.concurrent.TimeoutException) {
                    timeoutMsg = if (!t.message.isNullOrBlank()) t.message else "连接超时（底层探针或 Agent 未响应）"
                } else if (t is IllegalStateException && !t.message.isNullOrBlank()) {
                    val m = t.message!!
                    if (!m.contains("TimeoutException") && m != "connect 失败") {
                        if (illegalStateMsg == null) illegalStateMsg = m
                    }
                }
                t = t.cause
            }
            return timeoutMsg ?: illegalStateMsg
        }
    }

    init {
        Disposer.register(this) { closeAgent() }
        startSupervisor()
        scopePointerExecutor.scheduleWithFixedDelay({
            runCatching { refreshScopePointers() }.onFailure {
                if (!disposed) log.warn("刷新示波指针失败", it)
            }
        }, 0, 750, java.util.concurrent.TimeUnit.MILLISECONDS)
        subscribeDebugSessions()
        subscribeVfsElfChanges()
    }

    /** 监督线程：期望运行但引擎掉线/agent 死亡时按退避自动重连。 */
    private fun startSupervisor() {
        // "调试已退出"须连续多拍确认才允许永久放弃重连：调试重启（烧录+复位）
        // 窗口内旧会话已停、新会话未注册，isDebuggingActive 会短暂变 false——
        // 单次命中就置 desiredRunning=false 会让示波器在每次调试重启后断连不恢复
        var debugExitedStreak = 0
        supervisor.scheduleWithFixedDelay({
            try {
                syncDebugAndEngineState()
                if (!desiredRunning.get() || !hasConnectedOnce.get()) {
                    reconnectAttempts.set(0)
                    return@scheduleWithFixedDelay
                }
                if (agentRunning && (engineState == "running" || engineState == "halted")) {
                    // 引擎楔死检测：期望示波运行、此前有数据流、非暂停态，
                    // 但 >10s 无任何 ScopeData 且无断连事件 = 引擎卡死不发事件
                    // （活体取证：引擎线程楔死在内核等待，engineState 停留 running
                    // 使监督循环全盲）——强制重连，V1.2.67 的僵尸共存让楔死引擎
                    // 可被绕开。阈值从 Connected/每批数据刷新。
                    val scopeWanted = desiredRunning.get() && currentEffectiveBackend.isNotBlank()
                    val paused = isHaltedByDebug || isScopePaused ||
                        org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)
                    // 全部示波变量被移除后本就没有样本流，不得视为楔死
                    val hasScopeTargets = synchronized(scopeVariables) {
                        scopeVariables.any { it.resolved }
                    }
                    // 调试重启窗口（openOcdExitPendingSince 非零）：烧录+复位
                    // 期间本就无数据流，不得视为楔死
                    val inRestartWindow = openOcdExitPendingSince != 0L
                    val idleMs = System.currentTimeMillis() - lastScopeDataAt
                    if (scopeWanted && hasScopeTargets && lastScopeDataAt > 0 &&
                        idleMs > 10_000 && !paused && !inRestartWindow &&
                        lastScopeSeqNext >= 0) {
                        wedgeReconnects++
                        logLine("引擎 $idleMs ms 未产出任何示波样本且无断连事件——判定楔死，强制重建（第 $wedgeReconnects 次）")
                        engineState = "connecting"
                        lastStateChangeAt = System.currentTimeMillis()
                        connectEngine(supervised = true).whenComplete { _, err ->
                            if (err != null) logLine("楔死重建失败: ${extractError(err) ?: err.message}")
                        }
                        return@scheduleWithFixedDelay
                    }
                    reconnectAttempts.set(0)
                    debugExitedStreak = 0
                    return@scheduleWithFixedDelay
                }
                if (engineState == "connecting") {
                    return@scheduleWithFixedDelay
                }
                // 关键防护 1：断点停机态下严禁触发监督重连
                if (isHaltedByDebug || org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)) {
                    reconnectAttempts.set(0)
                    return@scheduleWithFixedDelay
                }
                // 关键防护 2：若当前后端为 openocd attach-only 且 CLion 调试已停止，严禁触发监督重连
                // （统一退出判定：仅真实附属过调试会话参与；候选窗口内不判退）
                if (confirmDebugExited()) {
                    debugExitedStreak++
                    if (debugExitedStreak >= 5) {
                        // 连续 ≥10s 确认调试确已退出（而非重启窗口）
                        reconnectAttempts.set(0)
                        desiredRunning.set(false)
                        hasConnectedOnce.set(false)
                        isAttachedToDebugSession = false
                    }
                    return@scheduleWithFixedDelay
                }
                debugExitedStreak = 0
                val attempt = reconnectAttempts.incrementAndGet()
                val backoffMs = (1L shl attempt.coerceAtMost(5)) * 1000 // 2,4,8,16,32s 封顶
                val sinceStateChange = System.currentTimeMillis() - lastStateChangeAt
                if (sinceStateChange < backoffMs) return@scheduleWithFixedDelay
                logLine("监督重连（第 $attempt 次）")
                // 走 connectEngine 统一入口（inFlight 去重 + 状态收口）；supervised 模式
                // 失败不清 desiredRunning，由本线程按退避继续重试
                connectEngine(supervised = true).whenComplete { _, err ->
                    if (err != null) {
                        val msg = extractError(err) ?: err.message ?: "未知错误"
                        logLine("监督重连失败: $msg")
                    }
                }
            } catch (t: Throwable) {
                log.warn("supervisor 异常", t)
            }
        }, 2, 2, java.util.concurrent.TimeUnit.SECONDS)
    }

    @Volatile private var lastStateChangeAt: Long = System.currentTimeMillis()

    /** 订阅调试会话：调试启动即自动开始监视（openocd + attach-only，与调试共存），并深度监听断点与暂停态。 */
    private fun subscribeDebugSessions() {
        project.messageBus.connect(this).subscribe(
            com.intellij.xdebugger.XDebuggerManager.TOPIC,
            object : com.intellij.xdebugger.XDebuggerManagerListener {
                override fun processStarted(process: com.intellij.xdebugger.XDebugProcess) {
                    handleDebugProcessStarted(process)
                }

                override fun processStopped(process: com.intellij.xdebugger.XDebugProcess) {
                    handleDebugProcessStopped(process)
                }

                override fun currentSessionChanged(
                    previousSession: com.intellij.xdebugger.XDebugSession?,
                    currentSession: com.intellij.xdebugger.XDebugSession?,
                ) {
                    currentSession?.let {
                        attachDebugSession(it, isNewProcess = false)
                        bindDebugFirmware(it.debugProcess)
                    }
                }
            },
        )

        // 启动时检查已有调试会话并挂载监听器
        runCatching {
            val mgr = com.intellij.xdebugger.XDebuggerManager.getInstance(project) ?: return
            mgr.currentSession?.takeUnless { it.isStopped }?.let { bindDebugFirmware(it.debugProcess) }
            for (s in mgr.debugSessions) {
                if (!s.isStopped) {
                    attachDebugSession(s, isNewProcess = false)
                }
            }
        }
    }

    private fun registerDebugTabs(session: com.intellij.xdebugger.XDebugSession, attempt: Int = 0) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || session.isStopped) return@invokeLater
            val ui = session.ui
            if (ui == null) {
                if (attempt < 10) {
                    com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService().schedule({
                        registerDebugTabs(session, attempt + 1)
                    }, 150, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                return@invokeLater
            }
            if (ui.isDisposed) return@invokeLater

            DebugMonitorTab.LiveWatch.install(ui) {
                org.embedded.monitor.watch.LiveWatchPanel(project, liveWatchDebugExpansions)
            }
            DebugMonitorTab.Registers.install(ui) {
                org.embedded.monitor.registers.RegisterLiveWatchPanel(project)
            }
        }
    }

    private fun attachDebugSession(session: com.intellij.xdebugger.XDebugSession, isNewProcess: Boolean = false) {
        registerDebugTabs(session)
        if (!attachedSessions.add(session)) return
        // 捕获 CLion 原生调试器的求值器（即 IDE 自己的 GDB）：evalOnly 型监视项
        // 在断点暂停时经它求值——不新起 GDB、不占用 3333 端口、无与调试器抢目标的问题
        runCatching { session.debugProcess.evaluator }.getOrNull()?.let {
            clionEvaluator = it
            clionEvalSession = session
            logLine("CLion 原生求值器已就绪（复杂表达式断点期求值可用）")
        }
        setPollSuppression(true)
        // 监听器挂会话级 Disposable：此前 parent 为工程级 service，会话结束后
        // 注册节点（持有 session 强引用）不注销，反复启停调试会话逐次累积。
        // 会话正常结束时在 sessionStopped 主动 dispose；工程关闭时作为 service
        // 的子节点兜底释放
        val sessionDisposable = com.intellij.openapi.util.Disposer.newDisposable(
            "EmbeddedMonitor debug session listener"
        )
        com.intellij.openapi.util.Disposer.register(this, sessionDisposable)
        session.addSessionListener(object : com.intellij.xdebugger.XDebugSessionListener {
            override fun sessionPaused() {
                markScopeMcpPause(session)
                registerDebugTabs(session)
                confirmDebugFirmwareFromFrame(session)
                onDebugSessionPaused(session)
            }

            override fun stackFrameChanged() {
                confirmDebugFirmwareFromFrame(session)
            }

            override fun sessionResumed() {
                registerDebugTabs(session)
                onDebugSessionResumed(session)
            }

            override fun sessionStopped() {
                attachedSessions.remove(session)
                if (clionEvalSession === session) {
                    clionEvaluator = null
                    clionEvalSession = null
                }
                val ui = session.ui
                if (ui != null) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed && !ui.isDisposed) {
                            runCatching {
                                DebugMonitorTab.entries.forEach { it.remove(ui) }
                            }.onFailure { log.warn("移除调试会话监视标签页失败", it) }
                        }
                    }
                }
                com.intellij.openapi.util.Disposer.dispose(sessionDisposable)
                onDebugSessionStopped(session)
            }

            override fun beforeSessionResume() {
                onDebugSessionBeforeResume(session)
            }
        }, sessionDisposable)

        // 仅当非刚启动的已有会话在挂载时已明确停在断点上时，才同步暂停态；
        // 刚启动的调试进程（isNewProcess == true）在 GDB 握手/复位阶段绝不误判为用户断点暂停！
        if (!isNewProcess && (session.isPaused || session.isSuspended)) {
            markScopeMcpPause(session)
            onDebugSessionPaused(session)
        }
    }

    private fun handleDebugProcessStarted(process: com.intellij.xdebugger.XDebugProcess) {
        attachDebugSession(process.session, isNewProcess = true)

        bindDebugFirmware(process)

        // 关键防护：若插件正通过 probe-rs 连接硬件，必须立即断开释放 USB 端口，否则导致 OpenOCD 竞争崩溃（cannot read IDR）
        if (currentEffectiveBackend == "probe-rs" && (engineState == "running" || engineState == "connecting")) {
            logLine("检测到 CLion 启动调试，立即断开 probe-rs 后端释放硬件 USB 探针")
            disconnectEngine()
        }

        if (!settings.autoStartWithDebug) return

        desiredRunning.set(true)
        logLine("检测到调试会话启动，等待 OpenOCD 端口就绪...")
        ApplicationManager.getApplication().executeOnPooledThread {
            val targetPort = settings.tclPort
            var ready = false
            for (i in 0 until 60) {
                if (!desiredRunning.get()) {
                    logLine("监视已停止，终止等待 OpenOCD 端口")
                    return@executeOnPooledThread
                }
                if (!org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project) && attachedSessions.isEmpty()) {
                    logLine("调试会话已退出，终止等待 OpenOCD 端口")
                    return@executeOnPooledThread
                }
                if (agentRunning && (engineState == "running" || engineState == "halted")) {
                    logLine("OpenOCD 监视已处于连接态 ($engineState)")
                    return@executeOnPooledThread
                }
                if (org.embedded.monitor.cmake.OpenOcdConfigReader.isOpenOcdPortListening(targetPort, 300)) {
                    ready = true
                    break
                }
                Thread.sleep(500)
            }
            if (ready) {
                Thread.sleep(200) // 让步 200ms 等待 OpenOCD 稳定，避免 TCP 快速开关导致 OpenOCD Tcl 假死
                logLine("OpenOCD Tcl 端口 ($targetPort) 已就绪，自动启动调试监视（openocd attach-only）")
                runCatching {
                    connectEngine().get(60, java.util.concurrent.TimeUnit.SECONDS)
                    // 连接成功后，立即根据当前调试会话实际状态对齐（避免连接期间错过的 resume 事件导致一直处于暂停态）
                    syncDebugAndEngineState()
                }.onFailure {
                    if (!isHaltedByDebug && engineState != "halted") {
                        notify("调试会话自动监视启动失败: ${it.message}")
                    }
                }
            } else {
                val isGdbOrTelnetUp = org.embedded.monitor.cmake.OpenOcdConfigReader.isOpenOcdOrGdbActive(project, targetPort)
                val isDebugging = org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project)
                if (isGdbOrTelnetUp || isDebugging) {
                    val cfg = org.embedded.monitor.cmake.OpenOcdConfigReader.detectBoardConfig(project)
                    val cfgHint = if (!cfg.isNullOrBlank()) "在配置文件（$cfg）末尾" else "在 OpenOCD 配置文件（.cfg）末尾"
                    val msg = "CLion 调试会话已启动，但 OpenOCD Tcl RPC 端口 ($targetPort) 未开放（CLion 默认参数禁用了 Tcl）。请${cfgHint}添加一行 'tcl_port 6666' 并重新启动调试。"
                    logLine(msg)
                    notify(msg, com.intellij.notification.NotificationType.WARNING)
                } else {
                    logLine("OpenOCD Tcl 端口 ($targetPort) 未就绪，跳过自动启动")
                }
            }
        }
    }

    private fun handleDebugProcessStopped(process: com.intellij.xdebugger.XDebugProcess) {
        attachedSessions.remove(process.session)
        if (clionEvalSession === process.session) {
            clionEvaluator = null
            clionEvalSession = null
        }
        onDebugSessionStopped(process.session)
    }

    private fun onDebugSessionPaused(session: com.intellij.xdebugger.XDebugSession) {
        requestPausedFault(session)
        if (!settings.pausePollingOnBreakpoint) return
        isHaltedByDebug = true
        watchHalted = true
        cancelConnectWatchdog()
        if (engineState != "disconnected") {
            engineState = "halted"
        }
        synchronized(watchItems) {
            watchItems.forEach { it.halted = true }
        }
        logLine("CLion 命中断点（目标已暂停），暂停示波器高频轮询，执行单次快照刷新")

        pushScopeTargets()
        if (agentRunning) {
            ApplicationManager.getApplication().executeOnPooledThread { sampleWatchOnceOnPause() }
        }
        // evalOnly 型监视项（复杂 C 表达式）：借 CLion 原生调试器求值
        refreshEvalOnlyItems()
    }

    private fun onDebugSessionBeforeResume(session: com.intellij.xdebugger.XDebugSession) {
        clearScopeMcpPause(session)
    }

    private fun onDebugSessionResumed(session: com.intellij.xdebugger.XDebugSession) {
        synchronized(bufLock) {
            if (debugElfProcess?.session === session) {
                appendScopeEvent(ScopeEventKind.RESUME, "CLion · ${session.sessionName}")
            }
        }
        clearScopeMcpPause(session)
        isHaltedByDebug = false
        watchHalted = false
        cancelConnectWatchdog()
        if (!desiredRunning.get()) return
        hasConnectedOnce.set(true)
        if (engineState == "halted" || engineState == "connecting") {
            engineState = "running"
        }
        synchronized(watchItems) {
            watchItems.forEach { it.halted = false }
        }
        logLine("CLion 恢复运行，恢复示波器与实时变量监视轮询")
        if (!agentRunning || clientRef.get() == null || currentEffectiveBackend.isBlank()) {
            connectEngine()
        } else {
            pushWatchTargets()
            pushScopeTargets()
        }
        syncDebugAndEngineState()
    }

    private fun onDebugSessionStopped(session: com.intellij.xdebugger.XDebugSession) {
        clearScopeMcpPause(session)
        synchronized(bufLock) { scopeDebugKeys.remove(session) }
        attachedSessions.remove(session)
        val remaining = runCatching {
            com.intellij.xdebugger.XDebuggerManager.getInstance(project)
                .debugSessions.filter { !it.isStopped && it != session }
        }.getOrNull() ?: emptyList()
        synchronized(elfLoadLock) {
            if (debugElfProcess?.session === session) {
                debugElfProcess = null
                debugFirmwareFrameConfirmed = null
                if (elfLoadFuture?.isDone == false) elfRequest++
                remaining.firstOrNull { DebugFirmwareElf.supports(it.debugProcess) }
                    ?.let { bindDebugFirmware(it.debugProcess) }
            }
        }
        val isStillDebugging = remaining.isNotEmpty() || attachedSessions.any { !it.isStopped }
        if (!isStillDebugging) {
            isHaltedByDebug = false
            watchHalted = false
            cancelConnectWatchdog()
            if (currentEffectiveBackend == "openocd" && (currentEffectiveAttachOnly || isAttachedToDebugSession)) {
                logLine("CLion 调试会话已结束，安全断开 OpenOCD attach-only 监视连接")
                isAttachedToDebugSession = false
                disconnectEngine()
                lastEngineError = null
            }
            // 恢复示波目标：断点暂停时曾清空（避免打扰 GDB），若调试在
            // 暂停态直接停止则从未还原——示波面板将永远空白
            pushScopeTargets()
        }
    }

    /**
     * 关键协同机制：深度对齐 CLion 调试会话状态与插件引擎状态机。
     * 由 UI 刷新定时器 (LiveWatchPanel.tick) 以及调试状态变迁主动周期性调用。
     * 彻底消除：
     * 1) 调试进程启动阶段因 GDB 初始化瞬态产生假暂停导致 isHaltedByDebug 锁死的问题；
     * 2) 外部/命令行 resume 恢复运行未触发 sessionResumed 事件的状态脱节；
     * 3) 调试会话结束时残留断点暂停态的问题。
     */
    /** OpenOCD 调试退出判定的起始时刻：调试重启（烧录+复位）窗口内
     *  isDebuggingActive 短暂变 false，须持续 ≥10s 才允许清空连接意图 */
    @Volatile private var openOcdExitPendingSince: Long = 0L

    fun syncDebugAndEngineState() {
        val isDebugging = org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project)
        val isDebuggerPaused = org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)

        if (!desiredRunning.get()) {
            isHaltedByDebug = false
            watchHalted = false
            return
        }

        if (isDebugging) {
            // 有效调试会话存在（含暂停态）即结束旧退出候选——只在"无调试"
            // 分支累计，暂停不算退出空窗
            openOcdExitPendingSince = 0L
            if (isDebuggerPaused) {
                // 场景 2：CLion 处于断点命中态，同步对齐插件状态为 halted
                if (!isHaltedByDebug || engineState != "halted") {
                    if (settings.pausePollingOnBreakpoint) {
                        isHaltedByDebug = true
                        watchHalted = true
                        cancelConnectWatchdog()
                        if (engineState != "disconnected") {
                            engineState = "halted"
                        }
                        synchronized(watchItems) {
                            watchItems.forEach { it.halted = true }
                        }
                        pushScopeTargets()
                        if (agentRunning) {
                            ApplicationManager.getApplication().executeOnPooledThread { sampleWatchOnceOnPause() }
                        }
                        logLine("检测到 CLion 处于断点暂停态，同步挂起示波器高频轮询并执行快照")
                    }
                }
            } else {
                // 场景 1：CLion 处于全速运行态，解除暂停锁定并恢复实时变量监视
                // 有效调试恢复即清除退出候选计时——否则残留时间戳被看门狗
                // 当作持续重启窗口（楔死检测失效），且超 10s 后一次短暂重启
                // 空窗会被立即判为调试退出
                openOcdExitPendingSince = 0L
                if (isHaltedByDebug || (engineState == "halted" && currentEffectiveBackend == "openocd")) {
                    isHaltedByDebug = false
                    watchHalted = false
                    if (engineState == "halted") {
                        engineState = "running"
                    }
                    synchronized(watchItems) {
                        watchItems.forEach { it.halted = false }
                    }
                    if (!agentRunning || clientRef.get() == null || currentEffectiveBackend.isBlank()) {
                        connectEngine()
                    } else {
                        pushWatchTargets()
                        pushScopeTargets()
                    }
                    logLine("CLion 处于全速运行中，自动解除暂停锁定并恢复实时变量监视")
                }
            }
        } else {
            // 没有活动的调试会话，绝不可保留 isHaltedByDebug
            if (isHaltedByDebug) {
                isHaltedByDebug = false
                watchHalted = false
                if (engineState == "halted") {
                    engineState = "running"
                    synchronized(watchItems) {
                        watchItems.forEach { it.halted = false }
                    }
                    pushWatchTargets()
                    pushScopeTargets()
                }
            }
            if (currentEffectiveBackend == "openocd" && isAttachedToDebugSession &&
                (engineState == "running" || engineState == "halted" || engineState == "connecting")) {
                // 调试重启（烧录+复位）窗口内旧会话已停、新会话未注册，
                // isDebuggingActive 短暂变 false——单拍命中即清空连接意图
                // 会误杀自动恢复。统一退出判定：只认真实附属过的调试会话、
                // 候选时间为 0 时启动计时、持续 ≥10s 才判定真退出
                if (confirmDebugExited()) {
                    openOcdExitPendingSince = 0
                    disconnectEngine()
                }
            } else {
                // 有活动调试（含暂停）或非调试退出场景：候选计时由
                // confirmDebugExited 内部管理/清除
                confirmDebugExited()
            }
        }
    }

    private val isSnapshotRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 目标暂停瞬间执行一次全监视项快照采样。包含未勾选自动刷新的条目（未勾选时仅在暂停时读取）。 */
    fun sampleWatchOnceOnPause() {
        if (watchBindingsSuspended) return
        val bindingEpoch = watchBindingEpoch
        val client = clientRef.get() ?: return
        if (!agentRunning) return
        val itemsToSample = mutableListOf<Triple<String, Long, Int>>()
        synchronized(watchItems) {
            watchItems.forEach {
                if (it.size > 0 && it.address >= 0x1000L) {
                    itemsToSample.add(Triple(it.id, it.address, it.size.coerceIn(1, 4096)))
                }
            }
        }
        synchronized(dynamicWatchTargets) {
            dynamicWatchTargets.values.forEach {
                if (it.size > 0 && it.address >= 0x1000L) {
                    itemsToSample.add(Triple(it.id, it.address, it.size.coerceIn(1, 4096)))
                }
            }
        }
        if (itemsToSample.isEmpty()) return

        // 防抖与单飞保护：避免多个并发源造成读内存请求风暴与超时堆积
        if (!isSnapshotRunning.compareAndSet(false, true)) return

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                var anyUpdated = false
                for ((id, addr, size) in itemsToSample) {
                    // 若目标已恢复全速运行，提前终止快照采样
                    if (bindingEpoch != watchBindingEpoch || (!isHaltedByDebug && engineState == "running")) break
                    runCatching {
                        val p = JsonObject()
                        p.addProperty("addr", addr)
                        p.addProperty("size", size)
                        val resp = client.requestSync("read_mem", p, 1000)
                        val ok = resp.get("ok")?.asBoolean ?: false
                        if (ok) {
                            val res = resp.get("result")
                            if (res != null && res.isJsonArray) {
                                val arr = res.asJsonArray
                                val bytes = ByteArray(arr.size()) { arr[it].asByte }
                                if (bytes.isNotEmpty() && bindingEpoch == watchBindingEpoch) {
                                    watchValues[id] = bytes
                                    anyUpdated = true
                                }
                            }
                        }
                    }.onFailure {
                        log.debug("断点快照采样 $id @ 0x%08X 失败: ${it.message}".format(Locale.ROOT, addr))
                    }
                }
                if (anyUpdated) {
                    watchDataListeners.forEach { runCatching { it() } }
                }
            } finally {
                isSnapshotRunning.set(false)
            }
        }
    }

    /** 文件构建事件只触发离线探测。活动目标继续使用已加载的 ELF 快照。 */
    private fun subscribeVfsElfChanges() {
        project.messageBus.connect(this).subscribe(
            com.intellij.openapi.vfs.VirtualFileManager.VFS_CHANGES,
            object : com.intellij.openapi.vfs.newvfs.BulkFileListener {
                override fun after(events: MutableList<out com.intellij.openapi.vfs.newvfs.events.VFileEvent>) {
                    if (events.any { ElfAutoResolver.isElfName(it.path.substringAfterLast('/').substringAfterLast('\\')) }) {
                        ApplicationManager.getApplication().executeOnPooledThread { checkElfRefresh() }
                    }
                }
            },
        )
    }

    /** 非阻塞通知（替代模态错误框）。 */
    fun notify(message: String, type: com.intellij.notification.NotificationType = com.intellij.notification.NotificationType.WARNING) {
        com.intellij.notification.NotificationGroupManager.getInstance()
            .getNotificationGroup("Embedded Monitor")
            .createNotification("Embedded Monitor", message.take(400), type)
            .notify(project)
    }

    // ================= agent 生命周期 =================

    private val agentInitLock = Any()
    @Volatile private var agentInitFuture: CompletableFuture<Void>? = null
    /** dispose 与 agent 启动任务存在竞态窗口（locateAgent IO + start 秒级），
     *  关闭后启动任务必须自检放弃，否则拉起的 agent 进程无人回收 */
    @Volatile private var disposed = false

    private fun closeAgent() {
        val client = synchronized(agentInitLock) {
            agentRunning = false
            agentInitFuture = null
            clientRef.getAndSet(null)
        }
        client?.close()
    }

    private fun onAgentExit(client: AgentClient, code: Int?) {
        synchronized(agentInitLock) {
            if (!clientRef.compareAndSet(client, null)) return
            agentRunning = false
            elfLoaded = false
            lastAgentError = "agent 进程退出（code=$code）"
        }
        client.close()
        synchronized(scopeConfigLock) {
            if (clientRef.get() != null || disposed) return
            cancelConnectWatchdog()
            configuredScopeSource = null
            resetRttDiagnostics()
            inFlightConnectFuture = null
            if (engineState != "disconnected") {
                engineState = "disconnected"
                lastStateChangeAt = System.currentTimeMillis()
            }
        }
        // A retired Agent has no symbols in the next process.
        synchronized(elfLoadLock) {
            if (clientRef.get() == null) elfLoaded = false
        }
        logLine("agent 进程退出 code=$code")
        if (clientRef.get() == null && !disposed) {
            stateListeners.forEach { runCatching { it("disconnected") } }
        }
    }

    /** 确保 agent 进程与连接就绪（幂等且非阻塞，执行在线程池中）。 */
    fun ensureAgent(): CompletableFuture<Void> {
        synchronized(agentInitLock) {
            if (disposed) return CompletableFuture.failedFuture(IllegalStateException("工程已关闭，取消 agent 启动"))
            if (agentRunning && clientRef.get()?.isConnected == true) return CompletableFuture.completedFuture(null)
            val inFlight = agentInitFuture
            if (inFlight != null && !inFlight.isDone) return inFlight

            val future = CompletableFuture<Void>()
            agentInitFuture = future
            ApplicationManager.getApplication().executeOnPooledThread {
                var startingClient: AgentClient? = null
                try {
                    check(!disposed) { "工程已关闭，取消 agent 启动" }
                    clientRef.get()?.let { onAgentExit(it, null) }
                    val path = checkNotNull(locateAgent(settings.agentPath, project)) {
                        "未找到 embedded-clion-agent 可执行文件，请在插件设置中配置路径（先 cargo build --release -p embedded-clion-agent）。"
                    }
                    lateinit var client: AgentClient
                    client = AgentClient(
                        agentPath = path,
                        onEngineEvent = ::onEngineEvent,
                        onProcessExit = { code -> onAgentExit(client, code) },
                        onLog = { logLine(it) },
                    )
                    startingClient = client
                    client.start()
                    synchronized(agentInitLock) {
                        check(!disposed) { "工程已关闭，取消 agent 启动" }
                        // The exit callback may have fired while the client was still private.
                        check(client.isConnected) { "agent 在启动期间断开连接" }
                        clientRef.set(client)
                        agentRunning = true
                        lastAgentError = null
                        if (agentInitFuture === future) agentInitFuture = null
                    }
                    future.complete(null)
                } catch (e: Exception) {
                    startingClient?.close()
                    lastAgentError = "启动 agent 失败: ${e.message}"
                    log.warn(lastAgentError, e)
                    synchronized(agentInitLock) { if (agentInitFuture === future) agentInitFuture = null }
                    future.completeExceptionally(e)
                }
            }
            return future
        }
    }

    internal fun enumerateProbes(): CompletableFuture<List<ProbeInfo>> = ensureAgent().thenCompose {
        val client = checkNotNull(clientRef.get()) { "Agent 未启动。" }
        client.request("list_probes", timeoutMs = 5000).thenApply { response ->
            check(response.get("ok")?.asBoolean == true) { response.get("error")?.asString ?: "探针枚举失败。" }
            val rows = checkNotNull(response.get("result")?.takeIf { it.isJsonArray }?.asJsonArray) { "无效的探针清单。" }
            val gson = com.google.gson.Gson()
            rows.map { gson.fromJson(it, ProbeInfo::class.java) }
        }
    }

    internal fun connectionDiagnostics(): ConnectionDiagnostics {
        val activeSession = debugElfProcess?.session?.takeUnless { it.isStopped }
        val (backend, attached, source) = synchronized(scopeConfigLock) {
            val connected = agentRunning && (engineState == "running" || engineState == "halted")
            Triple(currentEffectiveBackend.takeIf { connected }, currentEffectiveAttachOnly.takeIf { connected },
                configuredScopeSource?.takeIf { it.acknowledged && it.client === clientRef.get() && connected }?.kind)
        }
        val (firmware, origin, pending) = synchronized(bufLock) {
            Triple(scopeMcpContext().firmware, elfSource.takeIf(String::isNotBlank), watchBindingsSuspended)
        }
        val state = settings.state
        return ConnectionDiagnostics(agentRunning, engineState, state.backend, backend, attached,
            activeSession?.sessionName, state.probeSerial.takeIf(String::isNotBlank), state.scopeSource, source, actualRateHz,
            firmware?.path, origin, firmware?.sha256, pending, lastEngineError ?: lastAgentError)
    }

    // ================= 引擎连接 =================

    @Volatile private var inFlightConnectFuture: CompletableFuture<Void>? = null
    @Volatile private var engineConnectRevision = 0L

    /** 连接目标（启动监视/示波采样）。异步非阻塞。supervised=true 表示由监督线程发起的自动重连：
     *  不重置退避计数、不启看门狗、失败后保持期望运行态交回监督线程继续重试。 */
    fun connectEngine(supervised: Boolean = false): CompletableFuture<Void> {
        var alreadyConnected = false
        var pausedShortcut = false
        val connectFuture: CompletableFuture<Void>? = synchronized(scopeConfigLock) {
            if (disposed) return CompletableFuture.completedFuture(null)
            desiredRunning.set(true)

            // 关键防护 1：已连接且处于 running 或 halted 态，直接判定成功并按需恢复刷新/快照，严禁触发重连
            if (agentRunning && (engineState == "running" || engineState == "halted")) {
                hasConnectedOnce.set(true)
                cancelConnectWatchdog()
                alreadyConnected = true
                return@synchronized null
            }

            // 关键防护 2：若当前调试器命中断点（目标处于暂停态），严禁向底层发起新的全量握手连接与看门狗
            if (org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)) {
                isHaltedByDebug = true
                engineState = "halted"
                watchHalted = true
                cancelConnectWatchdog()
                pausedShortcut = true
                return@synchronized null
            }

            // 关键防护 3：若已有连接在飞（connecting），原子复用该 Future，杜绝 TOCTOU 并发重入
            val inFlight = inFlightConnectFuture
            if (engineState == "connecting" && inFlight != null && !inFlight.isDone) {
                return@synchronized inFlight
            }

            if (!supervised) {
                hasConnectedOnce.set(false)
                reconnectAttempts.set(0)
            }
            doConnectEngine(supervised = supervised)
        }
        if (alreadyConnected) {
            val isDebuggerPaused = org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)
            if (isDebuggerPaused) {
                sampleWatchOnceOnPause()
            } else {
                pushWatchTargets()
                pushScopeTargets()
            }
            return CompletableFuture.completedFuture(null)
        }
        if (pausedShortcut) {
            sampleWatchOnceOnPause()
            return CompletableFuture.completedFuture(null)
        }
        return connectFuture ?: CompletableFuture.completedFuture(null)
    }

    data class EffectiveBackendConfig(
        val backend: String,
        val attachOnly: Boolean,
        val reason: String = "",
    )

    /** 动态判定实际使用的采样后端：调试态或 OpenOCD 运行中时自动路由为 openocd attach-only */
    fun determineEffectiveBackend(): EffectiveBackendConfig = determineEffectiveBackend(settings.scopeSource)

    private fun determineEffectiveBackend(scopeSource: String): EffectiveBackendConfig {
        val isDebugging = org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project)
        val isOcdPortListening = if (isDebugging) false else org.embedded.monitor.cmake.OpenOcdConfigReader.isOpenOcdPortListening(settings.tclPort, 300)

        if (settings.autoSwitchBackendOnDebug && (isDebugging || isOcdPortListening)) {
            val reason = if (isDebugging) {
                "检测到 CLion 处于调试态，自动切换为 openocd 后端 (attach-only)，杜绝 probe-rs 竞争硬件探针"
            } else {
                "检测到 OpenOCD (port ${settings.tclPort}) 正在监听，自动切换为 openocd 后端 (attach-only)"
            }
            return EffectiveBackendConfig(
                backend = "openocd",
                attachOnly = true,
                reason = reason,
            )
        }

        // UART 数据源：引擎不需要 DAP——无调试态时以 sim 后端承载
        // （COM 口独立于 DebugBackend 工作，示波/Watch/日志全部经 UART）。
        // 调试态仍走 openocd attach-only（UART 与 GDB 共存）。
        if (scopeSource == "uart" && !isDebugging && !isOcdPortListening) {
            return EffectiveBackendConfig(
                backend = "sim",
                attachOnly = false,
                reason = "示波数据源为 UART：引擎以 sim 后端承载（无需 SWD/探针，数据经 COM 口）",
            )
        }

        // 独立模式（未调试、无已运行 OpenOCD）+ attach-only 设置：若能从 CLion
        // 运行配置解析出 board config 且配置了 openocd 路径，则自动降级为
        // **自启模式**（agent 自己拉起 OpenOCD）——否则 attach 到空端口必然失败
        if (settings.backend == "openocd" && settings.attachOnly &&
            !isDebugging && !isOcdPortListening
        ) {
            val boardCfg = org.embedded.monitor.cmake.OpenOcdConfigReader.detectBoardConfig(project)
            if (!boardCfg.isNullOrBlank() && settings.openocdPath.isNotBlank()) {
                return EffectiveBackendConfig(
                    backend = "openocd",
                    attachOnly = false,
                    reason = "未检测到运行中的 OpenOCD，自动以独立模式启动（board config: $boardCfg）",
                )
            }
        }

        return EffectiveBackendConfig(
            backend = settings.backend,
            attachOnly = if (settings.backend == "openocd") settings.attachOnly else false,
            reason = "使用配置采样后端: ${settings.backend}",
        )
    }

    /**
     * 判断当前是否处于「附着于 CLion 调试会话的 OpenOCD 因调试结束而断开/退出」的状态。
     * 关键条件：
     * 1. 当前后端必须为 openocd；
     * 2. 该后端必须是附属于 CLion 调试会话的 (currentEffectiveAttachOnly 或 isAttachedToDebugSession)；
     * 3. CLion 调试已经不再处于活跃状态 (!isDebugging 或 attachedSessions 全部已停止)。
     * 注意：严格禁止将第 2 条与第 3 条使用 || 扁平连接，否则会导致非调试模式下的独立 OpenOCD 监控被误判为调试退出！
     */
    fun isOpenOcdDebugExited(): Boolean {
        val isDebugging = org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project)
        return currentEffectiveBackend == "openocd" &&
            isAttachedToDebugSession &&
            (!isDebugging || attachedSessions.isEmpty())
    }

    /**
     * 统一调试退出判定（State/Disconnected/监督器/无调试分支共用）：
     * - 任何活动调试会话（**含暂停态**）即取消退出候选；
     * - 从未真实附属调试会话（如仅后台 OpenOCD 监听路由的 attach-only）
     *   不存在"调试退出"——UART 独立会话的恢复意图不被误清；
     * - 候选时间为 0 时**启动**候选计时，而非宣告窗口已满；
     * - 持续 ≥10s 无活动调试才确认退出。
     * 事件顺序（fatal 先 State 后 Disconnected）由两处共用本判定保证一致。
     */
    private fun confirmDebugExited(): Boolean {
        if (org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project) ||
            attachedSessions.any { !it.isStopped }
        ) {
            openOcdExitPendingSince = 0L
            return false
        }
        if (!isAttachedToDebugSession) {
            openOcdExitPendingSince = 0L
            return false
        }
        val now = System.currentTimeMillis()
        if (openOcdExitPendingSince == 0L) openOcdExitPendingSince = now
        return now - openOcdExitPendingSince >= 10_000
    }

    private fun doConnectEngine(supervised: Boolean = false): CompletableFuture<Void> {
        val (revision, scopeSource) = synchronized(scopeConfigLock) {
            if (disposed || !desiredRunning.get()) return CompletableFuture.completedFuture(null)
            // 断点暂停时只读快照，不启动新连接。
            if (org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)) {
                isHaltedByDebug = true
                engineState = "halted"
                watchHalted = true
                cancelConnectWatchdog()
                sampleWatchOnceOnPause()
                return CompletableFuture.completedFuture(null)
            }
            engineState = "connecting"
            lastEngineError = null
            lastStateChangeAt = System.currentTimeMillis()
            // 监督重连不启看门狗；瞬时失败交给监督线程重试。
            if (!supervised) startConnectWatchdog(15)
            ++engineConnectRevision to settings.scopeSource
        }
        val future = ensureAgent().thenComposeAsync({
            val client = clientRef.get()
                ?: return@thenComposeAsync CompletableFuture.failedFuture<Void>(IllegalStateException("agent 未启动"))
            try {
                val eff = determineEffectiveBackend(scopeSource)
                if (eff.reason.isNotBlank()) {
                    logLine(eff.reason)
                }
                if (eff.backend == "probe-rs" && org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project)) {
                    throw IllegalStateException("CLion 正在调试中，硬件探针已被调试器占用，禁止使用 probe-rs！请切换为 openocd 后端。")
                }
                val isDebugging = org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project)

                val p = JsonObject()
                p.addProperty("backend", eff.backend)

                var targetChip = settings.chipTarget.trim()
                if (targetChip.isBlank() && eff.backend == "probe-rs") {
                    targetChip = org.embedded.monitor.cmake.ChipAutoResolver.detectChip(project)
                    if (targetChip.isNotBlank()) {
                        logLine("自动识别目标芯片: $targetChip")
                    }
                }
                if (targetChip.isNotBlank()) {
                    p.addProperty("target", targetChip)
                } else if (eff.backend == "probe-rs") {
                    throw IllegalStateException("使用 probe-rs 后端时需指定芯片型号（例如 STM32G431CB），请在插件设置中填写。")
                }

                settings.openocdPath.takeIf { it.isNotBlank() }?.let { p.addProperty("openocdPath", it) }
                settings.scriptsDir.takeIf { it.isNotBlank() }?.let { p.addProperty("scriptsDir", it) }
                if (eff.backend == "openocd") {
                    // 独立自启模式需要 board config（agent 拉起 OpenOCD 的 -f 参数）
                    org.embedded.monitor.cmake.OpenOcdConfigReader.detectBoardConfig(project)
                        ?.takeIf { it.isNotBlank() }?.let { p.addProperty("cfgFile", it) }
                }
                p.addProperty("speedHz", settings.speedHz)
                p.addProperty("attachOnly", eff.attachOnly)
                // sim 仅作 UART 数据源的引擎载体（对用户不可见）：引擎侧据此
                // 硬门禁仿真假值喂 Watch/示波（覆盖连接竞态与源切换中间态）
                if (eff.backend == "sim" && scopeSource == "uart") {
                    p.addProperty("carrierUart", true)
                }
                p.addProperty("tclPort", settings.tclPort)
                settings.probeSerial.takeIf { it.isNotBlank() }?.let { p.addProperty("probeSerial", it) }
                // 和停止命令共用发送队列，并在发送前复查数据源与连接状态。
                CompletableFuture.completedFuture(null).thenComposeAsync(sendConnect@{
                    synchronized(scopeConfigLock) {
                        if (disposed || !desiredRunning.get() || engineConnectRevision != revision ||
                            clientRef.get() !== client
                        ) {
                            return@sendConnect CompletableFuture.completedFuture<Void>(null)
                        }
                        if (scopeSource != settings.scopeSource) return@sendConnect doConnectEngine(supervised)
                        currentEffectiveBackend = eff.backend
                        currentEffectiveAttachOnly = eff.attachOnly
                        isAttachedToDebugSession = isDebugging || attachedSessions.isNotEmpty()
                        p.addProperty("rttReadLimitBytes", settings.rttReadLimitBytes)
                    }
                    client.request("connect", p, timeoutMs = 12000).thenAccept { resp ->
                        if (resp.get("ok")?.asBoolean != true) {
                            throw IllegalStateException(resp.get("error")?.asString ?: "connect 失败")
                        }
                    }
                }, pushExecutor)
            } catch (t: Throwable) {
                val err = extractError(t) ?: t.message ?: "connect 失败"
                CompletableFuture.failedFuture<Void>(IllegalStateException(err, t))
            }
        }, java.util.concurrent.Executor { ApplicationManager.getApplication().executeOnPooledThread(it) })
            .exceptionallyCompose { error ->
                synchronized(scopeConfigLock) {
                    when {
                        disposed || !desiredRunning.get() || engineConnectRevision != revision ->
                            CompletableFuture.completedFuture(null)
                        scopeSource != settings.scopeSource -> doConnectEngine(supervised)
                        else -> CompletableFuture.failedFuture(error)
                    }
                }
            }
            .whenComplete { _, err ->
                synchronized(scopeConfigLock) {
                    if (disposed || engineConnectRevision != revision) return@whenComplete
                    inFlightConnectFuture = null
                    if (err != null && engineState == "connecting") {
                        // 已恢复的连接和断点暂停状态不受迟到错误影响。
                        cancelConnectWatchdog()
                        engineState = "disconnected"
                        val isOpenOcdDebugExited = isOpenOcdDebugExited()
                        val msg = if (isOpenOcdDebugExited) null else (extractError(err) ?: err.message ?: "连接失败")
                        lastEngineError = msg
                        lastStateChangeAt = System.currentTimeMillis()
                        // 仅用户主动发起的连接失败才放弃期望运行态；监督重连失败交回
                        // 监督线程按退避继续（否则一次瞬时失败就静默放弃重连）
                        if (!supervised) desiredRunning.set(false)
                    }
                }
            }
        synchronized(scopeConfigLock) {
            if (engineConnectRevision == revision && !future.isDone) inFlightConnectFuture = future
        }
        return future
    }

    fun disconnectEngine() {
        synchronized(scopeConfigLock) {
            if (disposed) return
            engineConnectRevision++
            inFlightConnectFuture = null
            cancelConnectWatchdog()
            desiredRunning.set(false)
            hasConnectedOnce.set(false)
            isAttachedToDebugSession = false
            lastStateChangeAt = System.currentTimeMillis()
            engineState = "disconnected"
            lastEngineError = null
            configuredScopeSource = null
            resetRttDiagnostics()
            val client = clientRef.get() ?: return
            pushExecutor.execute {
                if (clientRef.get() === client) client.request("disconnect", timeoutMs = 3000)
            }
        }
    }

    // ================= 事件处理（agent-reader 线程） =================

    private fun onEngineEvent(ev: EngineEvent) {
        when (ev) {
            is EngineEvent.Connected -> {
                val isDebuggerPaused = org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)
                val revision = synchronized(scopeConfigLock) {
                    if (disposed) return
                    if (!desiredRunning.get()) {
                        val client = clientRef.get()
                        pushExecutor.execute {
                            if (!desiredRunning.get() && clientRef.get() === client) {
                                client?.request("disconnect", timeoutMs = 2000)
                            }
                        }
                        return
                    }
                    cancelConnectWatchdog()
                    isHaltedByDebug = isDebuggerPaused
                    engineState = if (isDebuggerPaused) "halted" else "running"
                    watchHalted = isDebuggerPaused
                    hasConnectedOnce.set(true)
                    engineDescription = ev.description
                    lastEngineError = null
                    isNewEngineSession = true
                    synchronized(bufLock) { resetScopeMcpEpoch() }
                    lastScopeDataAt = System.currentTimeMillis()
                    configuredScopeSource = null
                    resetRttDiagnostics()
                    scopeSourceRevision
                }
                logLine("已连接: ${ev.description}" + if (isDebuggerPaused) "（目标当前处于暂停态）" else "")
                // 新 Agent 会话的引擎默认 SWD，连上后重发项目保存的数据源。
                queueScopeSource(revision, userSelection = false)
                pushWatchTargets()
                pushScopeTargets()
                setWatchFreq(settings.watchRefreshFreq.toDouble())
                if (isDebuggerPaused) {
                    sampleWatchOnceOnPause()
                }
                stateListeners.forEach { runCatching { it("connected") } }
            }
            is EngineEvent.Disconnected -> {
                synchronized(bufLock) { observedAgentState = null }
                cancelConnectWatchdog()
                synchronized(scopeConfigLock) {
                    configuredScopeSource = null
                    resetRttDiagnostics()
                }
                // 退出判定统一走 confirmDebugExited；先捕获结果再清 isAttachedToDebugSession，
                // 避免后续判断退化为死代码导致 Rust 引擎持续后台重连
                val debugExited = confirmDebugExited()
                if (!desiredRunning.get() || debugExited) {
                    desiredRunning.set(false)
                    hasConnectedOnce.set(false)
                    isAttachedToDebugSession = false
                    engineState = "disconnected"
                    isHaltedByDebug = false
                    isNewEngineSession = true
                    lastEngineError = null
                    synchronized(this) {
                        _actualWatchRateHz = 0.0
                        edtScopeTargetDrops = null
                        lastScopeDataAt = 0
                        watchRateWindowStart = 0
                        watchRateWindowCount = 0
                        lastWatchFrameTime = 0
                        _actualRateHz = 0.0
                        rateWindowStart = 0
                        rateWindowCount = 0
                        lastScopeFrameTime = 0
                    }
                    logLine("已断开: ${ev.reason}")
                    if (debugExited) {
                        val client = clientRef.get()
                        client?.let {
                            pushExecutor.execute {
                                if (clientRef.get() === it) {
                                    it.request("disconnect", timeoutMs = 2000)
                                }
                            }
                        }
                    }
                } else {
                    logLine("收到底层断开通知（${ev.reason}），保持期望连接态并等待恢复")
                    engineState = "connecting"
                }
                stateListeners.forEach { runCatching { it("disconnected") } }
            }
            is EngineEvent.State -> {
                synchronized(bufLock) {
                    val previous = observedAgentState
                    if (ev.state == "halted" || ev.state == "running") {
                        observedAgentState = ev.state
                        if (desiredRunning.get() && debugElfProcess == null && previous != ev.state) {
                            if (ev.state == "halted") appendScopeEvent(ScopeEventKind.PAUSE, "Agent 观察到目标暂停")
                            else if (previous == "halted") appendScopeEvent(ScopeEventKind.RESUME, "Agent 观察到目标恢复")
                        }
                    } else observedAgentState = null
                }
                val isOpenOcdDebugExited = isOpenOcdDebugExited()
                val isDebugging = org.embedded.monitor.cmake.OpenOcdConfigReader.isDebuggingActive(project)
                val isDebuggerPaused = org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)
                stateListeners.forEach { runCatching { it(ev.state) } }
                if (ev.state == "running") {
                    if (!desiredRunning.get() || (isOpenOcdDebugExited && !isDebugging)) return
                    // 底层单片机正在运行：若 CLion 调试器未命中断点，则绝不可判定为暂停态
                    if (!isDebuggerPaused) {
                        isHaltedByDebug = false
                        watchHalted = false
                        cancelConnectWatchdog()
                        hasConnectedOnce.set(true)
                        desiredRunning.set(true)
                        engineState = "running"
                        lastEngineError = null
                        synchronized(watchItems) {
                            watchItems.forEach { it.halted = false }
                        }
                        pushWatchTargets()
                        pushScopeTargets()
                    }
                } else if (ev.state == "halted") {
                    if (!desiredRunning.get() || (isOpenOcdDebugExited && !isDebugging)) return
                    // 底层单片机暂停（可能命中断点或底层暂停）
                    if (settings.pausePollingOnBreakpoint) {
                        isHaltedByDebug = isDebuggerPaused
                        watchHalted = true
                        cancelConnectWatchdog()
                        if (engineState != "disconnected") {
                            engineState = "halted"
                        }
                        synchronized(watchItems) {
                            watchItems.forEach { it.halted = true }
                        }
                        sampleWatchOnceOnPause()
                    }
                } else if (ev.state == "disconnected") {
                    // State 事件先于 Disconnected 到达：同样必须走统一退出
                    // 判定（含 10s 候选窗口），否则宽限期在先到事件上失效
                    //（审查问题 4）
                    if (!desiredRunning.get() || confirmDebugExited()) {
                        desiredRunning.set(false)
                        hasConnectedOnce.set(false)
                        isAttachedToDebugSession = false
                        engineState = "disconnected"
                        isHaltedByDebug = false
                        lastEngineError = null
                    } else {
                        engineState = "connecting"
                    }
                }
            }
            is EngineEvent.WatchData -> {
                if (!desiredRunning.get()) return
                // 自愈机制：持续收到采样数据即证明通信与引擎正常，彻底自愈修复状态机脱节与未连接假象
                cancelConnectWatchdog()
                hasConnectedOnce.set(true)
                lastEngineError = null
                if (engineDescription.isBlank()) {
                    engineDescription = if (currentEffectiveBackend == "openocd") "OpenOCD" else "probe-rs"
                }
                val isDebuggerPaused = org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)
                if (!isDebuggerPaused && isHaltedByDebug) {
                    isHaltedByDebug = false
                }
                val targetState = if (isDebuggerPaused || ev.halted) "halted" else "running"
                if (engineState != targetState && desiredRunning.get()) {
                    engineState = targetState
                }
                watchHalted = ev.halted || isDebuggerPaused
                synchronized(watchItems) {
                    if (!watchBindingsSuspended) {
                        val currentIds = watchItems.mapTo(HashSet()) { it.id }
                        ev.values.forEach { (id, bytes) ->
                            if (id in currentIds || dynamicWatchTargets[id]?.size == bytes.size) watchValues[id] = bytes
                        }
                    }
                }
                synchronized(watchItems) {
                    watchItems.forEach { it.halted = watchHalted }
                }
                countWatchRate(1)
                watchDataListeners.forEach { runCatching { it() } }
            }
            is EngineEvent.ScopeData -> {
                if (!desiredRunning.get() || watchBindingsSuspended || !scopeTargetState.stamp.accepts(ev.scopeGeneration)) return
                // 自愈机制：持续收到示波数据即证明通信与引擎正常，修复状态机失真错位
                cancelConnectWatchdog()
                hasConnectedOnce.set(true)
                lastEngineError = null
                if (engineDescription.isBlank()) {
                    engineDescription = if (currentEffectiveBackend == "openocd") "OpenOCD" else "probe-rs"
                }
                val isDebuggerPaused = org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)
                if (!isDebuggerPaused && isHaltedByDebug) {
                    isHaltedByDebug = false
                }
                val targetState = if (isDebuggerPaused || isHaltedByDebug) "halted" else "running"
                if (engineState != targetState && desiredRunning.get()) {
                    engineState = targetState
                }
                watchHalted = isDebuggerPaused || isHaltedByDebug
                if (!isScopePaused && !(settings.pausePollingOnBreakpoint && (isDebuggerPaused || isHaltedByDebug))
                ) {
                    synchronized(bufLock) {
                        if (isScopePaused || watchBindingsSuspended || !scopeTargetState.stamp.accepts(ev.scopeGeneration)) return
                        val resolved = scopeVariables.filter { it.resolved }
                        val variables = if (resolved.size > ScopeTargetState.MAX_TARGETS ||
                            resolved.any { !ScopeTargetState.validTarget(it.address, it.size) }) {
                            val active = ScopeTargetState.readSizes(resolved)
                            resolved.filter { it.address in active && ScopeTargetState.validTarget(it.address, it.size) }
                        } else resolved
                        // 空档判定周期优先用本批数据自带的采样间隔——配置切换期间的
                        // 在途帧按其真实节拍判定，不按前端当前配置误判
                        val periodNanos = ((ev.intervalUs ?: (1e6 / currentScopeFreqHz).toLong())
                            .coerceAtLeast(1)) * 1000
                        // 先判定本批首个样本是否开启新世代（重连/时间回退），再计算传输丢帧：
                        // 避免拿新会话的 seq0 与旧会话的 lastScopeSeqNext 误算丢帧，也避免循环内清 -1L 丢掉本批基线
                        val batchStartsNewEpoch = ev.samples.firstOrNull()?.let {
                            isNewEngineSession || (lastRawTimeSec >= 0.0 && it.t < lastRawTimeSec)
                        } == true
                        val transportLoss = ev.seq0?.let { seq0 ->
                            val count = if (!batchStartsNewEpoch && lastScopeSeqNext >= 0 && seq0 > lastScopeSeqNext) {
                                seq0 - lastScopeSeqNext
                            } else 0L
                            if (count > 0) scopeTransportLostCounter.addAndGet(count)
                            lastScopeSeqNext = seq0 + ev.samples.size
                            count
                        }
                        ev.targetDrops?.let { edtScopeTargetDrops = it }
                        lastScopeDataAt = System.currentTimeMillis()
                        wedgeReconnects = 0
                        // 键映射一次构建（引擎键格式 "0x%08x" 恒定）：每样本直接用
                        // 原始 values 查表，免去逐样本 removePrefix/toLongOrNull 的
                        // 字符串分配与重复十六进制解析（1kHz 时 ~3000 次/秒）
                        val keyByAddr = HashMap<Long, String>(variables.size * 2)
                        variables.forEach { keyByAddr[it.address] = String.format("0x%08x", it.address) }
                        var firstMissingNs: Long? = null
                        var missingValues = 0
                        for ((index, sample) in ev.samples.withIndex()) {
                            val rawT = sample.t
                            val isEpochReset = isNewEngineSession || (lastRawTimeSec >= 0.0 && rawT < lastRawTimeSec)
                            if (isEpochReset) {
                                scopeFrames.invalidate()
                                resetScopeMcpEpoch()
                                isNewEngineSession = false
                                // 仅当批次中间发生世代切换或无 seq0 时才重置 seq 基线；首样本已在上方锚定 seq0 + size
                                if (index > 0 || ev.seq0 == null) lastScopeSeqNext = -1L
                                edtScopeTargetDrops = null
                                if (continueScopeHistory) {
                                    val currentMaxNanos = scopeSeries.values.maxOfOrNull { it.lastOrNull()?.timestampNanos ?: 0L } ?: 0L
                                    val currentMaxSec = currentMaxNanos / 1e9
                                    timeOffsetSec = if (currentMaxSec > 0.0) {
                                        (currentMaxSec + 0.033) - rawT
                                    } else {
                                        0.0
                                    }
                                } else {
                                    scopeSeries.clear()
                                    scopeTimeline.removeAll { it.anchorNs != null }
                                    scopeTimelineSequence++
                                    timeOffsetSec = 0.0
                                    lastEmittedTimestampNanos = 0L
                                }
                            }
                            lastRawTimeSec = rawT
                            val adjustedT = rawT + timeOffsetSec
                            var tNanos = (adjustedT * 1e9).toLong()
                            if (tNanos <= lastEmittedTimestampNanos && (lastEmittedTimestampNanos > 0L || scopeMcpFirstNanos != null)) {
                                tNanos = lastEmittedTimestampNanos + 100_000L // 保证至少单调递增 0.1ms
                            }
                            // 仅统计同一采样世代内的真实空档；continueScopeHistory 跨会话衔接的 +33ms 断点已在下发 breakBefore 时标记，不计入缺拍
                            if (!isEpochReset && lastEmittedTimestampNanos > 0L &&
                                ScopeSamples.isLongGap(lastEmittedTimestampNanos, tNanos, periodNanos)) {
                                scopeGapCounter.incrementAndGet()
                                appendScopeEvent(ScopeEventKind.GAP, "相邻采样之间存在空档", tNanos, lastEmittedTimestampNanos)
                            }
                            if (!isEpochReset && index == 0 && transportLoss != null && transportLoss > 0) {
                                appendScopeEvent(ScopeEventKind.TRANSPORT_LOSS, "采样序号跳过 $transportLoss 点", tNanos,
                                    lastEmittedTimestampNanos.takeIf { scopeMcpFirstNanos != null })
                            }
                            lastEmittedTimestampNanos = tNanos
                            if (scopeMcpFirstNanos == null) scopeMcpFirstNanos = tNanos

                            for (variable in variables) {
                                val series = scopeSeries.getOrPut(variable.channelId) { SampleSeries() }
                                val raw = keyByAddr[variable.address]?.let(sample.values::get)
                                val bytes = if (raw != null && raw.size > variable.size) raw.copyOf(variable.size) else raw
                                val newBinding = variable.channelId in scopeGapPending
                                if (newBinding && bytes?.size != variable.size) continue
                                if (bytes?.size != variable.size) {
                                    if (firstMissingNs == null) firstMissingNs = tNanos
                                    missingValues++
                                }
                                if (newBinding) scopeGapPending.remove(variable.channelId)
                                // 返回值=真实缺样周期数（长跳档+显式 NaN）；
                                // 容量淘汰不计入——否则系列填满后缺样按 1024/秒虚增
                                val dropped = series.appendSample(tNanos, bytes, variable,
                                    periodNanos, scopeCapacity, breakBefore = newBinding || isEpochReset)
                                if (dropped > 0) {
                                    scopeDroppedCounter.addAndGet(dropped.toLong())
                                }
                            }
                        }
                        firstMissingNs?.let { appendScopeEvent(ScopeEventKind.MISSING, "本批缺少 $missingValues 个通道值", it) }
                        if (ev.samples.isNotEmpty()) {
                            scopeMcpNominalPeriodNs = ev.intervalUs?.takeIf { it in 1..1_000_000 }?.let { periodNanos }
                            if (ev.seq0 != null) scopeMcpSawSequence = true
                        }
                        scopeFrames.samplesChanged()
                    }
                    scopeSampleCounter.addAndGet(ev.samples.size.toLong())
                }
                countRate(ev.samples.size)
            }
            is EngineEvent.Error -> {
                val isOpenOcdDebugExited = isOpenOcdDebugExited()
                if (!isOpenOcdDebugExited && desiredRunning.get()) {
                    lastEngineError = ev.message
                }
                scopeErrorCounter.incrementAndGet()
                logLine("引擎错误: ${ev.message}")
                // 关键修正：非致命错误（如局部变量地址非法、单次读取越界）绝不破坏主连接状态机；
                // 真正的致命断开由 Rust 引擎发送 Event::Disconnected / Event::State("disconnected") 统一驱动。
            }
            is EngineEvent.Log -> {
                if (ev.message.startsWith("数据观察点命中")) {
                    // 命中通知：地址 → 变量名友好显示
                    val addr = Regex("0x([0-9a-fA-F]+)").find(ev.message)
                        ?.groupValues?.get(1)?.toLongOrNull(16)
                    val label = addr?.let(dwtEdits::label)
                    notify(
                        if (label != null) "DWT 观察点命中「$label」@ 0x${addr?.toString(16)}，目标机已暂停"
                        else ev.message,
                        com.intellij.notification.NotificationType.WARNING,
                    )
                }
                logLine("[引擎] ${ev.message}")
                logListeners.forEach { runCatching { it(ev.message) } }
                val isOpenOcdDebugExited = isOpenOcdDebugExited()
                if (isOpenOcdDebugExited || !desiredRunning.get()) {
                    lastEngineError = null
                } else if (ev.message.contains("连接失败") || ev.message.contains("重试") || ev.message.contains("error", ignoreCase = true)) {
                    lastEngineError = ev.message
                }
            }
            is EngineEvent.Breakpoint -> synchronized(bufLock) {
                if (desiredRunning.get()) appendScopeEvent(ScopeEventKind.BREAKPOINT,
                    "PC 0x${ev.pc.toString(16)}" + ev.conditionError?.let { " · 条件求值失败" }.orEmpty(),
                    pause = activeScopeMcpPause())
            }
            is EngineEvent.Watchpoint -> synchronized(bufLock) {
                if (desiredRunning.get()) appendScopeEvent(ScopeEventKind.WATCHPOINT, listOfNotNull(
                    ev.address?.let { address -> dwtEdits.label(address) ?: "0x${address.toString(16)}" },
                    ev.pc?.let { "PC 0x${it.toString(16)}" },
                ).joinToString(" · ").ifEmpty { "观察点已命中" }, pause = activeScopeMcpPause())
            }
            is EngineEvent.Fault -> {
                synchronized(bufLock) {
                    if (desiredRunning.get()) rememberFault(ev.snapshot, activeScopeMcpPause())
                }
            }
            is EngineEvent.Unknown -> {}
        }
    }

    private fun countRate(n: Int) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            lastScopeFrameTime = now
            if (rateWindowStart == 0L) rateWindowStart = now
            rateWindowCount += n
            val dt = now - rateWindowStart
            if (dt >= 1000) {
                _actualRateHz = rateWindowCount * 1000.0 / dt
                rateWindowStart = now
                rateWindowCount = 0
            }
        }
    }

    private fun countWatchRate(n: Int) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            lastWatchFrameTime = now
            if (watchRateWindowStart == 0L) watchRateWindowStart = now
            watchRateWindowCount += n
            val dt = now - watchRateWindowStart
            if (dt >= 1000) {
                _actualWatchRateHz = watchRateWindowCount * 1000.0 / dt
                watchRateWindowStart = now
                watchRateWindowCount = 0
            }
        }
    }

    // ================= ELF =================

    private fun bindDebugFirmware(process: XDebugProcess, retry: Boolean = false) {
        if (process.session.isStopped || !DebugFirmwareElf.supports(process)) return
        synchronized(elfLoadLock) {
            if (debugElfProcess === process && !retry) return
            if (debugElfProcess !== process) debugFirmwareFrameConfirmed = null
            debugElfProcess = process
            queueElfLoad("调试固件", process) {
                DebugFirmwareElf.resolve(process) ?: configuredElf()
            }
        }
    }

    private fun confirmDebugFirmwareFromFrame(session: com.intellij.xdebugger.XDebugSession) {
        if (!DebugFirmwareElf.hasSuspendedFrame(session)) return
        val process = session.debugProcess
        synchronized(elfLoadLock) {
            if (debugElfProcess !== process || debugFirmwareFrameConfirmed === process) return
            debugFirmwareFrameConfirmed = process
            if (!elfLoaded && elfLoadFuture?.isDone == true) bindDebugFirmware(process, retry = true)
        }
    }

    private fun configuredElf(): File? =
        settings.elfOverride.trim().takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }

    private fun automaticElfAllowed(): Boolean =
        debugElfProcess == null && elfSource != "调试固件" && engineState in listOf("disconnected", "error")

    /** 活动会话持有已经解析的符号文件快照，包括同一路径上尚未烧录的新构建。 */
    fun autoDetectElf(): CompletableFuture<File?> = discoverElf(refresh = false)

    private fun discoverElf(refresh: Boolean): CompletableFuture<File?> {
        val future = CompletableFuture<File?>()
        val request = synchronized(elfLoadLock) {
            if (!refresh && debugElfProcess != null && !elfLoaded && elfLoadFuture?.isDone != false) {
                debugElfProcess?.let { bindDebugFirmware(it, retry = true) }
            }
            val pending = elfLoadFuture
            if (pending != null && !pending.isDone) return pending.thenApply { ok -> elfPath?.takeIf { ok }?.let(::File) }
            if (!automaticElfAllowed()) return CompletableFuture.completedFuture(elfPath?.let(::File))
            elfDiscoveryFuture?.takeUnless { it.isDone }?.let { return it }
            elfDiscoveryFuture = future
            elfRequest
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val configured = configuredElf()
                val current = elfPath?.let(::File)
                val found = configured ?: when {
                    elfSource == "手动切换" -> current?.takeIf { it.isFile }
                    settings.elfAuto -> ElfAutoResolver.autoDetect(project)
                    else -> current?.takeIf { refresh && it.isFile }
                }
                val load = synchronized(elfLoadLock) {
                    if (found == null || request != elfRequest || !automaticElfAllowed()) {
                        future.complete(null)
                        return@executeOnPooledThread
                    }
                    val path = found.canonicalFile
                    if (elfLoaded && path.path == elfPath && path.lastModified() == elfMtime) {
                        future.complete(path)
                        return@executeOnPooledThread
                    }
                    val source = when {
                        configured != null -> "手动指定"
                        elfSource == "手动切换" -> "手动切换"
                        refresh -> "构建更新"
                        else -> "自动探测"
                    }
                    queueElfLoad(source) { path }
                }
                load.whenComplete { ok, err ->
                    if (err != null) future.completeExceptionally(err)
                    else future.complete(found.takeIf { ok })
                }
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    fun listElfCandidates(): List<ElfAutoResolver.Candidate> =
        runCatching { ElfAutoResolver.candidates(project) }.getOrElse { emptyList() }

    fun loadElf(file: File, source: String): CompletableFuture<Boolean> = synchronized(elfLoadLock) {
        val debug = debugElfProcess
        if (debug != null) {
            if (elfLoaded) {
                val matches = runCatching { file.canonicalPath == elfPath }.getOrDefault(false)
                if (!matches) notify("当前调试会话使用已烧录固件的符号，请结束调试后切换 ELF。")
                return@synchronized CompletableFuture.completedFuture(matches)
            }
            if (elfLoadFuture?.isDone != false) bindDebugFirmware(debug, retry = true)
            return@synchronized elfLoadFuture ?: CompletableFuture.completedFuture(false)
        }
        val label = if (source == "手动重载" && elfSource == "手动切换") elfSource else source
        queueElfLoad(label, removeMissing = true) { file }
    }

    /** 调用方持有 elfLoadLock。串行下发加载，过期任务无法发布变量或恢复旧监视目标。 */
    private fun queueElfLoad(
        source: String,
        debug: XDebugProcess? = null,
        removeMissing: Boolean = debug != null,
        locate: () -> File?,
    ): CompletableFuture<Boolean> {
        if (disposed) return CompletableFuture.completedFuture(false)
        val request = ++elfRequest
        val future = CompletableFuture<Boolean>()
        elfLoadFuture = future
        watchBindingsSuspended = true
        elfLoaded = false
        watchBindingEpoch++
        synchronized(bufLock) {
            advanceScopeGeneration()
            scopeGapPending.addAll(scopeVariables.map { it.channelId })
        }
        watchValues.clear()
        clearDynamicWatchTargets()
        pushWatchTargets()
        pushScopeTargets()
        if (debug != null) {
            elfPath = null
            elfSource = source
        }
        watchDataListeners.forEach { runCatching { it() } }
        elfLoadExecutor.execute {
            fun current() = !disposed && request == elfRequest && (debug == null || !debug.session.isStopped)
            var readinessUnknownAtTimeout = false
            try {
                if (!current()) {
                    future.complete(false)
                    return@execute
                }
                val observedFirmware = debug?.let { process ->
                    clientRef.get()?.let(::clearAgentElf)
                    val original = DebugFirmwareElf.resolve(process)?.canonicalFile
                    val stamp = original?.let { Files.readAttributes(it.toPath(), BasicFileAttributes::class.java) }
                    val ready = DebugFirmwareElf.awaitReadiness(::current, {
                        DebugFirmwareElf.readiness(process, debugFirmwareFrameConfirmed === process)
                    })
                    if (!current() || ready == DebugFirmwareElf.Readiness.STOPPED) {
                        future.complete(false)
                        return@execute
                    }
                    readinessUnknownAtTimeout = ready == DebugFirmwareElf.Readiness.UNKNOWN
                    check(!readinessUnknownAtTimeout) {
                        "无法确认 CLion 已完成烧录。等调试器停到有效堆栈帧后将自动重试"
                    }
                    check(ready == DebugFirmwareElf.Readiness.READY) { "等待 CLion 完成固件加载超时" }
                    if (original != null && stamp != null) original to stamp else null
                }
                val file = locate()?.canonicalFile
                    ?: throw IllegalStateException("无法确定调试会话使用的 ELF，请在设置中指定符号文件")
                val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                if (observedFirmware != null) {
                    val (original, originalAttributes) = observedFirmware
                    check(file == original && sameElfFile(originalAttributes, attributes)) {
                        "等待烧录期间调试固件文件发生变化，请重新启动调试"
                    }
                }
                if (!current()) {
                    future.complete(false)
                    return@execute
                }
                ensureAgent().get(30, java.util.concurrent.TimeUnit.SECONDS)
                val client = clientRef.get() ?: throw IllegalStateException("agent 已关闭，无法加载 ELF")
                if (!current()) {
                    future.complete(false)
                    return@execute
                }
                val p = JsonObject().apply { addProperty("path", file.path) }
                val resp = client.requestSync("elf_load", p, timeoutMs = 60_000)
                check(resp.get("ok")?.asBoolean == true) { resp.get("error")?.asString ?: "elf_load 失败" }
                val firmware = ScopeMcpFirmware(file.path, file.inputStream().use { input ->
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                    java.util.HexFormat.of().formatHex(digest.digest())
                })
                val indexedAttributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
                check(sameElfFile(attributes, indexedAttributes)) { "加载期间 ELF 已被重新构建，请重新加载或调试" }
                val variables = resp.getAsJsonObject("result")?.getAsJsonArray("variables")
                    ?: throw IllegalStateException("elf_load 响应缺少 variables")
                val raw = variables.map { gson.fromJson(it, SymbolNode::class.java) }
                val sourceIndex = if (raw.any { SymtabSourceTypeResolver.isSymtabFallback(it) }) {
                    runCatching { SymtabSourceTypeResolver.buildIndex(ElfAutoResolver.projectRoots(project)) }.getOrNull()
                } else null
                val symbols = if (sourceIndex == null) raw else raw.map { SymtabSourceTypeResolver.enrichNode(it, sourceIndex) }
                val incompleteLayouts = raw.filter { SymtabSourceTypeResolver.isSymtabFallback(it) }.mapTo(HashSet()) { it.name }
                val scopeSymbols = ScopeTargetResolver.indexSymbols(symbols)
                val watchSnapshot = synchronized(watchItems) { watchItems.toList() }
                val resolved = watchSnapshot.associate { item ->
                    if (!current()) {
                        future.complete(false)
                        return@execute
                    }
                    val rebound = try {
                        item.rebind(removeMissing) { expr ->
                            try {
                                resolveWatchBlocking(expr, item.declarationFile, scopeSymbols, incompleteLayouts, sourceIndex)
                            } catch (_: WatchSymbolMissing) {
                                null
                            }
                        }
                    } catch (e: WatchSymbolUncertain) {
                        WatchItem.unbound(item.expr, item.autoRefresh, false, item.declarationFile)
                            .apply {
                                bindingIssue = e.message
                                typeName = "待选择声明"
                            }
                    }
                    item.id to rebound
                }
                synchronized(elfLoadLock) {
                    if (!current() || clientRef.get() !== client) {
                        future.complete(false)
                        return@execute
                    }
                    synchronized(watchItems) {
                        // Remove vanished expressions, then publish new bindings in the surviving order.
                        var settingsChanged = watchItems.removeIf { resolved[it.id] == null }
                        watchItems.replaceAll { item ->
                            checkNotNull(resolved.getValue(item.id)).apply {
                                autoRefresh = item.autoRefresh
                                settingsChanged = settingsChanged || evalOnly != item.evalOnly ||
                                    declarationFile != item.declarationFile
                            }
                        }
                        if (settingsChanged) persistWatches()
                    }
                    watchValues.clear()
                    watchFormatOverrides.clear()
                    synchronized(scopeVariables) {
                        val updates = scopeVariables.filter { it.expression != null }.associate { channel ->
                            val layout = ScopeTargetResolver.layout(checkNotNull(channel.expression),
                                scopeSymbols, incompleteLayouts, channel.declarationFile)
                            val address = (layout as? ScopeTargetResolver.Layout.Found)?.address { null }
                            channel.channelId to ScopeTargetResolver.rebind(channel, layout, removeMissing, address)
                        }
                        publishScopeBindings(updates)
                    }
                    incompleteScopeRoots = incompleteLayouts
                    elfSymbolsByName = scopeSymbols
                    cachedSourceTypeIndex = sourceIndex
                    elfVariables = symbols
                    elfPath = file.path
                    elfMtime = attributes.lastModifiedTime().toMillis()
                    scopeMcpFirmware = firmware
                    elfSource = source
                    elfLoaded = true
                    watchBindingsSuspended = false
                    watchStructureRevisionCounter.incrementAndGet()
                    lastAgentError = null
                    logLine("ELF 已加载: ${file.name}（${symbols.size} 个全局变量）")
                }
                pushWatchTargets()
                pushScopeTargets()
                if (isHaltedByDebug) {
                    sampleWatchOnceOnPause()
                    refreshEvalOnlyItems()
                }
                debug?.session?.let(::requestPausedFault)
                watchDataListeners.forEach { runCatching { it() } }
                future.complete(true)
            } catch (e: Exception) {
                if (current()) {
                    clientRef.get()?.let(::clearAgentElf)
                    lastAgentError = "ELF 加载失败: ${e.message}"
                    logLine(lastAgentError!!)
                    if (debug != null) notify(lastAgentError!!)
                }
                future.completeExceptionally(e)
                if (readinessUnknownAtTimeout && debug != null) synchronized(elfLoadLock) {
                    if (current() && debugFirmwareFrameConfirmed === debug) bindDebugFirmware(debug, retry = true)
                }
            }
        }
        return future
    }

    private fun sameElfFile(first: BasicFileAttributes, second: BasicFileAttributes): Boolean =
        first.lastModifiedTime() == second.lastModifiedTime() && first.size() == second.size() &&
            first.fileKey() == second.fileKey()

    private fun clearAgentElf(client: AgentClient) {
        runCatching { client.requestSync("elf_clear", timeoutMs = 3000) }
            .onFailure { log.debug("清除 Agent ELF 失败", it) }
    }

    fun checkElfRefresh(): Boolean {
        if (!automaticElfAllowed() || elfLoadFuture?.isDone == false) return false
        discoverElf(refresh = true)
        return true
    }

    // ================= 监视项 =================

    /** 检查某表达式是否已存在于实时变量监视列表中。 */
    fun isWatchItemAdded(expr: String, declarationFile: String? = null): Boolean {
        val trimmed = expr.trim()
        return watchItems.any { it.expr == trimmed && !canSelectWatchDeclaration(it, declarationFile) }
    }

    private fun canSelectWatchDeclaration(item: WatchItem, declarationFile: String?): Boolean =
        declarationFile != null && item.address < 0x1000L &&
            (item.bindingIssue != null || !ScopeTargetResolver.sameDeclarationFile(item.declarationFile, declarationFile))

    /** 仅只读解析表达式（不改动 watchItems、不持久化、不推送监视目标），
     *  专供「添加到示波器」等路径避免污染或误删用户已有的 LiveWatch 条目。 */
    fun resolveExpressionForScope(expr: String, declarationFile: String? = null): CompletableFuture<WatchItem> {
        val trimmed = expr.trim()
        val future = CompletableFuture<WatchItem>()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (disposed || project.isDisposed) {
                    future.completeExceptionally(IllegalStateException("工程已关闭"))
                    return@executeOnPooledThread
                }
                ensureAgent().get(20, java.util.concurrent.TimeUnit.SECONDS)
                if (!elfLoaded) {
                    autoDetectElf().get(120, java.util.concurrent.TimeUnit.SECONDS)
                }
                if (!elfLoaded || watchBindingsSuspended) {
                    throw IllegalStateException(
                        "未能自动加载 ELF：请打开「实时变量监视」窗口检查符号表下拉框，" +
                            "或在设置 → Embedded Monitor 中指定 ELF 路径（工程构建一次后重试）。",
                    )
                }
                val item = resolveWatchBlocking(trimmed, declarationFile)
                future.complete(item)
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    /** 添加监视（解析表达式 → agent 解析 → 目标推送）。在后台线程完成，回调在 EDT。
     *  已存在的变量自动拦截不重复添加。ELF 未加载时先自动探测加载。 */
    fun addWatch(expr: String, autoRefresh: Boolean = true, declarationFile: String? = null): CompletableFuture<WatchItem> {
        val trimmed = expr.trim()
        val existing = watchItems.firstOrNull { it.expr == trimmed && !canSelectWatchDeclaration(it, declarationFile) }
        if (existing != null) {
            notify("变量「${existing.expr}」已在实时变量监视列表中", com.intellij.notification.NotificationType.INFORMATION)
            return CompletableFuture.completedFuture(existing)
        }

        val future = CompletableFuture<WatchItem>()
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                // 无超时 get() 会在 agent 启动挂死时永久占用 pooled 线程
                ensureAgent().get(20, java.util.concurrent.TimeUnit.SECONDS)
                if (!elfLoaded) {
                    autoDetectElf().get(120, java.util.concurrent.TimeUnit.SECONDS)
                }
                val bindingEpoch = watchBindingEpoch
                if (!elfLoaded || watchBindingsSuspended) {
                    throw IllegalStateException(
                        "未能自动加载 ELF：请打开「实时变量监视」窗口检查符号表下拉框，" +
                            "或在设置 → Embedded Monitor 中指定 ELF 路径（工程构建一次后重试）。",
                    )
                }
                val item = try {
                    resolveWatchBlocking(trimmed, declarationFile)
                } catch (e: Exception) {
                    if (e is WatchSymbolUncertain || declarationFile != null) throw e
                    // ELF 已加载仍无法解析为内存地址（强转/函数调用等复杂 C 表达式）
                    // 且 agent 与 CLion 调试会话均在线：回退为 CLion 求值型监视，
                    // 断点暂停时由 IDE 原生 GDB 求值。ELF 未加载 / agent 掉线等
                    // 环境性问题不回退，保持原始报错（否则故障根因被静默掩盖）
                    if (elfLoaded && agentRunning && clientRef.get() != null && clionEvalAvailable()) {
                        notify(
                            "「$trimmed」无法解析为内存地址，已添加为 CLion 求值型监视（断点暂停时刷新）",
                            com.intellij.notification.NotificationType.INFORMATION,
                        )
                        WatchItem(
                            id = WatchValueFormatter.nextWatchId(),
                            expr = trimmed,
                            address = 0,
                            size = 0,
                            encoding = "eval",
                            typeName = "CLion eval",
                        ).apply { evalOnly = true }
                    } else if (elfLoaded && agentRunning && clientRef.get() != null && attachedSessions.isNotEmpty()) {
                        // 有调试会话但求值器仍不可用：给出可行动的诊断而非裸解析错误
                        throw IllegalStateException(
                            "「$trimmed」无法解析为内存地址，且 CLion 原生求值器不可用" +
                                "（调试器初始化中或未暴露求值器；请稍后重试或重启调试会话）", e,
                        )
                    } else {
                        throw e
                    }
                }
                item.autoRefresh = autoRefresh
                synchronized(watchItems) {
                    check(bindingEpoch == watchBindingEpoch && !watchBindingsSuspended) { "固件已切换，请重新添加监视" }
                    val existingIndex = watchItems.indexOfFirst { it.expr == item.expr }
                    val dup = watchItems.getOrNull(existingIndex)
                    if (dup != null && !canSelectWatchDeclaration(dup, declarationFile)) {
                        notify("变量「${dup.expr}」已在实时变量监视列表中", com.intellij.notification.NotificationType.INFORMATION)
                        future.complete(dup)
                        return@executeOnPooledThread
                    }
                    if (dup == null) {
                        watchItems.add(item)
                    } else {
                        item.autoRefresh = dup.autoRefresh
                        watchValues.remove(dup.id)
                        watchItems[existingIndex] = item
                    }
                    persistWatches()
                }
                pushWatchTargets()
                // 已处于断点暂停态时，求值型监视项立即出值（否则要等下一次断点）
                if (item.evalOnly && isHaltedByDebug) {
                    refreshEvalOnlyItems()
                }
                future.complete(item)
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    fun removeWatch(id: String) {
        synchronized(watchItems) {
            watchItems.removeIf { it.id == id }
            watchValues.remove(id)
            persistWatches()
        }
        pushWatchTargets()
    }

    fun setWatchAutoRefresh(id: String, value: Boolean) {
        synchronized(watchItems) {
            watchItems.firstOrNull { it.id == id }?.let { item ->
                item.autoRefresh = value
                persistWatches()
            }
        }
        pushWatchTargets()
    }

    fun clearWatches() {
        synchronized(watchItems) {
            watchItems.clear()
            watchValues.clear()
            clearDynamicWatchTargets()
            persistWatches()
        }
        pushWatchTargets()
    }

    fun visibleWatchItems(): List<WatchItem> =
        synchronized(watchItems) { watchItems.toList() }

    fun hasCurrentWatchItem(item: WatchItem): Boolean =
        !watchBindingsSuspended && watchItems.any { it === item }

    fun watchValue(id: String): ByteArray? = if (watchBindingsSuspended) null else watchValues[id]

    internal fun watchMcpFrame(offset: Int, limit: Int): WatchMcpFrame = synchronized(watchItems) {
        val epoch = watchBindingEpoch
        val values = watchItems.subList(offset.coerceAtMost(watchItems.size), (offset + limit).coerceAtMost(watchItems.size))
            .map { item ->
                val format = ValueFormat.fromEncoding(item.encoding, item.size)
                val bytes = if (!watchBindingsSuspended && !item.evalOnly && item.encoding != "composite" &&
                    item.size == format.byteSize) watchValues[item.id]?.takeIf { it.size == item.size } else null
                WatchMcpValue(item.id, item.expr, item.typeName, item.autoRefresh,
                    bytes?.let { ScopeMcpData.value(format.rawBits(it), format) })
            }
        val valid = !watchBindingsSuspended && epoch == watchBindingEpoch
        WatchMcpFrame(engineState, valid, values.takeIf { valid }.orEmpty(),
            (offset + limit).takeIf { valid && it < watchItems.size })
    }

    fun addWatchItemDirectly(item: WatchItem, parent: WatchItem): Boolean {
        synchronized(watchItems) {
            if (!hasCurrentWatchItem(parent)) return false
            val dup = watchItems.firstOrNull { it.expr == item.expr }
            if (dup != null) {
                notify("变量「${dup.expr}」已在实时变量监视列表中", com.intellij.notification.NotificationType.INFORMATION)
                return false
            }
            watchItems.add(item)
            persistWatches()
        }
        pushWatchTargets()
        return true
    }

    private class WatchSymbolMissing(message: String) : IllegalArgumentException(message)
    private class WatchSymbolUncertain(message: String) : IllegalArgumentException(message)

    private fun resolveWatchBlocking(
        expr: String,
        declarationFile: String? = null,
        variables: ElfSymbolsByName = elfSymbolsByName,
        incompleteRoots: Set<String> = incompleteScopeRoots,
        sourceIndex: SymtabSourceTypeResolver.SourceTypeIndex? = cachedSourceTypeIndex,
    ): WatchItem {
        val parsed = WatchExpressionParser.parse(expr.replace("->", "."))
            ?: throw WatchSymbolMissing("无法解析表达式 '$expr'")
        val client = clientRef.get()
        return when (parsed.kind) {
            WatchExpressionParser.Kind.MEMBER_CHAIN -> {
                val layout = ScopeTargetResolver.layout(expr, variables, incompleteRoots, declarationFile)
                if (layout is ScopeTargetResolver.Layout.Ambiguous) throw WatchSymbolUncertain(layout.message)
                if (declarationFile != null && layout == ScopeTargetResolver.Layout.Unknown) {
                    throw WatchSymbolUncertain("当前 ELF 无法确认「$expr」的原始声明")
                }
                if (declarationFile != null && layout == ScopeTargetResolver.Layout.Missing) {
                    throw WatchSymbolMissing("当前 ELF 中未找到「$expr」的原始声明")
                }
                val found = layout as? ScopeTargetResolver.Layout.Found
                val node = found?.symbol ?: run {
                    val normalized = WatchExpressionParser.normalizeForElf(expr)
                    val resp = client?.requestSync("elf_resolve", JsonObject().apply { addProperty("expr", normalized) }, 15_000)
                        ?: throw IllegalStateException("agent 未启动")
                    if (resp.get("ok")?.asBoolean != true) throw IllegalStateException(resp.get("error")?.asString ?: "解析失败")
                    val rawNode = resp.get("result")?.takeIf { !it.isJsonNull }?.let { gson.fromJson(it, SymbolNode::class.java) }
                        ?: throw WatchSymbolMissing("未找到符号 '$expr'（ELF 是否已加载？）")
                    sourceIndex?.let { SymtabSourceTypeResolver.enrichNode(rawNode, it) } ?: rawNode
                }
                val effectiveAddress = if (found != null) {
                    found.address { address -> client?.let { readPointerAddress(it, address) } } ?: 0L
                } else node.address
                WatchItem(
                    id = WatchValueFormatter.nextWatchId(),
                    expr = expr,
                    address = effectiveAddress,
                    size = if (node.size > 0) node.size else 4,
                    encoding = node.encoding,
                    typeName = node.typeName.ifEmpty { node.name },
                    node = node,
                ).apply {
                    this.declarationFile = declarationFile?.let { found?.declarationFile ?: it }
                }
            }
            else -> {
                var size = parsed.size ?: 4
                var encoding = encodingOf(ValueFormat.valueOf(parsed.format ?: "U32"))
                var typeName = parsed.typeName ?: "uint32_t"
                if (parsed.needsTypeLookup || parsed.format == null) {
                    // 裸地址：用 ELF 反查成员叶子类型
                    runCatching {
                        val resp = client?.requestSync(
                            "elf_type_at_addr",
                            JsonObject().apply { addProperty("addr", parsed.address!!) },
                            10_000,
                        )
                        if (resp?.get("ok")?.asBoolean == true) {
                            val o = resp.get("result")?.takeIf { !it.isJsonNull }?.asJsonObject
                            if (o != null) {
                                typeName = o.get("typeName")?.asString ?: typeName
                                size = o.get("size")?.asInt ?: size
                                encoding = o.get("encoding")?.asString ?: encoding
                            }
                        }
                    }
                    if (typeName.endsWith(" (sym)") || typeName.startsWith("sym (")) {
                        val enriched = variables.values.asSequence().flatten().firstOrNull { it.address == parsed.address }
                        if (enriched != null && !SymtabSourceTypeResolver.isSymtabFallback(enriched)) {
                            typeName = enriched.typeName.ifEmpty { typeName }
                            if (enriched.size > 0) size = enriched.size
                            encoding = enriched.encoding
                        }
                    }
                }
                val bareNode = SymbolNode(
                    name = expr,
                    typeName = typeName,
                    address = parsed.address!!,
                    size = size,
                    encoding = encoding,
                )
                WatchItem(
                    id = WatchValueFormatter.nextWatchId(),
                    expr = expr,
                    address = parsed.address,
                    size = size,
                    encoding = encoding,
                    typeName = typeName,
                    node = bareNode,
                )
            }
        }
    }

    // ================= 示波通道 =================

    fun addScopeVariable(
        name: String, address: Long, size: Int, encoding: String,
        fixedAddress: Boolean = false, formatOverride: Boolean = false,
        declarationFile: String? = null,
    ): ScopeVariable? {
        if (!ScopeTargetState.validTarget(address, size)) {
            notify("无法添加「$name」：地址或采样大小超出 Agent 支持的范围。")
            return null
        }
        val expression = ScopeTargetResolver.binding(name, address, fixedAddress = fixedAddress)
        val proposed = ScopeVariable(
            name = name,
            address = address,
            size = size,
            format = ValueFormat.fromEncoding(encoding, size),
            colorIndex = colorSeq.getAndIncrement(),
            expression = expression,
            resolved = expression == null,
            channelId = scopeChannelSequence.incrementAndGet(),
            formatOverride = formatOverride,
            declarationFile = declarationFile,
        )
        val channel = synchronized(elfLoadLock) {
            synchronized(scopeVariables) {
                val existing = expression?.let { expr -> scopeVariables.firstOrNull { it.expression == expr } }
                if (existing != null &&
                    (existing.resolved || declarationFile == null || existing.bindingIssue == null)
                ) {
                    notify("该变量已在示波通道列表中。", com.intellij.notification.NotificationType.INFORMATION)
                    return null
                }

                val candidate = existing?.copy(declarationFile = declarationFile, bindingIssue = null) ?: proposed
                val rebound = if (expression != null && elfLoaded && !watchBindingsSuspended) {
                    val layout = scopeLayout(candidate)
                    val target = (layout as? ScopeTargetResolver.Layout.Found)?.address { null }
                    checkNotNull(ScopeTargetResolver.rebind(candidate, layout, false, target))
                } else candidate
                if (existing == null) {
                    if (scopeVariables.any { it.resolved && it.address == rebound.address }) {
                        notify("该地址已在示波通道列表中。", com.intellij.notification.NotificationType.INFORMATION)
                        return null
                    }
                    if (scopeVariables.size >= ScopeTargetState.MAX_TARGETS) {
                        notify("示波通道已达 ${ScopeTargetState.MAX_TARGETS} 个，无法添加「$name」。")
                        return null
                    }
                    synchronized(bufLock) {
                        scopeVariables.add(rebound)
                        advanceScopeGeneration()
                    }
                    persistScope()
                } else {
                    publishScopeBindings(mapOf(existing.channelId to rebound))
                }
                rebound
            }
        }
        pushScopeTargets()
        return channel
    }

    fun removeScopeVariable(channelId: Long) {
        synchronized(elfLoadLock) {
            synchronized(scopeVariables) { publishScopeBindings(mapOf(channelId to null)) }
        }
        pushScopeTargets()
    }

    fun clearScopeVariables() {
        synchronized(elfLoadLock) {
            synchronized(scopeVariables) { publishScopeBindings(scopeVariables.associate { it.channelId to null }) }
        }
        pushScopeTargets()
    }

    fun setScopeVariableVisible(channelId: Long, visible: Boolean) {
        synchronized(scopeVariables) {
            val channel = scopeVariables.firstOrNull { it.channelId == channelId } ?: return
            synchronized(bufLock) {
                if (channel.visible == visible) return
                channel.visible = visible
                scopeFrames.invalidate()
            }
            persistScope()
        }
    }

    internal fun setScopeDisplayLane(channelId: Long, lane: Int) {
        synchronized(scopeVariables) {
            val channel = scopeVariables.firstOrNull { it.channelId == channelId } ?: return
            publishScopeBindings(mapOf(channelId to channel.copy(
                displayLane = lane.coerceIn(1, org.embedded.monitor.core.SCOPE_LANE_COUNT),
            )))
        }
    }

    fun setScopeVariableFormat(channelId: Long, format: ValueFormat?) {
        synchronized(elfLoadLock) {
            synchronized(scopeVariables) {
                val channel = scopeVariables.firstOrNull { it.channelId == channelId } ?: return
                if (channel.expression == null && format == null) return
                if (channel.expression != null && format != null && format.byteSize != channel.size) return
                val requested = channel.copy(format = format ?: channel.format, formatOverride = format != null)
                val replacement = if (format == null && elfLoaded && !watchBindingsSuspended) {
                    ScopeTargetResolver.rebind(requested, scopeLayout(requested), false,
                        channel.address.takeIf { channel.resolved })
                } else requested
                publishScopeBindings(mapOf(channelId to replacement))
            }
        }
        pushScopeTargets()
    }

    fun setScopeVariableColor(channelId: Long, color: java.awt.Color) {
        synchronized(scopeVariables) {
            val channel = scopeVariables.firstOrNull { it.channelId == channelId } ?: return
            synchronized(bufLock) {
                if (channel.customColor == color) return
                channel.customColor = color
                scopeFrames.invalidate()
            }
            persistScope()
        }
    }

    val currentScopeFreqHz: Double get() = settings.scopeFrequency()

    internal fun pushRttReadLimit() {
        synchronized(scopeConfigLock) {
            if (disposed) return
            pushExecutor.execute {
                if (disposed) return@execute
                val client = clientRef.get() ?: return@execute
                val limit = settings.rttReadLimitBytes
                val params = JsonObject().apply { addProperty("rttReadLimitBytes", limit) }
                client.request("set_rtt_read_limit", params, 5000).whenComplete { reply, error ->
                    if (disposed || clientRef.get() !== client || settings.rttReadLimitBytes != limit) return@whenComplete
                    if (error != null || reply?.get("ok")?.asBoolean != true) {
                        val detail = error?.let(::extractError) ?: reply?.get("error")?.asString ?: "Agent 未确认设置"
                        notify("RTT 单次读取上限更新失败：$detail")
                    }
                }
            }
        }
    }

    fun setScopeFreq(freq: Double, source: String = settings.scopeSource) {
        if (disposed) return
        synchronized(scopeConfigLock) {
            val before = settings.scopeFrequency(source)
            settings.setScopeFrequency(source, freq)
            if (source != settings.scopeSource || before == settings.scopeFrequency(source)) return
            resetRttDiagnostics()
            scopeBandwidthWarned.set(false)
        }
        pushScopeFrequency(source)
    }

    private fun pushScopeFrequency(source: String, expectedRequest: ScopeSourceRequest? = null) {
        synchronized(scopeConfigLock) {
            if (disposed) return
            pushExecutor.execute {
                val (client, rate) = synchronized(scopeConfigLock) {
                    val request = configuredScopeSource ?: return@execute
                    if (disposed || clientRef.get() !== request.client || request.kind != source ||
                        (expectedRequest != null && expectedRequest !== request)
                    ) return@execute
                    request.client to settings.scopeFrequency(source)
                }
                val params = JsonObject().apply { addProperty("freq", rate) }
                client.request("set_scope_freq", params, 5000).whenComplete { reply, error ->
                    if (error != null) log.warn("set_scope_freq 失败", error)
                    else if (reply.get("ok")?.asBoolean != true) {
                        log.warn("set_scope_freq: " + reply.get("error")?.asString)
                    }
                }
            }
        }
    }

    private val rttDiagnosticsInFlight = java.util.concurrent.atomic.AtomicBoolean()
    private var nextRttDiagnosticsNanos = 0L
    @Volatile private var rttDiagnostics: Pair<Long, RttScopeDiagnostics>? = null
    internal val rttScopeDiagnostics: RttScopeDiagnostics?
        get() = rttDiagnostics?.takeIf { it.first == scopeTargetState.stamp.generation }?.second

    /** Caller holds scopeConfigLock. */
    private fun resetRttDiagnostics() {
        scopeConfigRevision++
        rttDiagnostics = null
        nextRttDiagnosticsNanos = 0
    }

    internal fun refreshRttScopeDiagnostics() {
        val client = clientRef.get() ?: return
        synchronized(scopeConfigLock) {
            val now = System.nanoTime()
            if (disposed || engineState != "running" || settings.scopeSource != "rtt" ||
                configuredScopeSource?.client !== client || configuredScopeSource?.kind != "rtt" ||
                (nextRttDiagnosticsNanos != 0L && now - nextRttDiagnosticsNanos < 0) ||
                !rttDiagnosticsInFlight.compareAndSet(false, true)
            ) return
            nextRttDiagnosticsNanos = now + 1_000_000_000L
            val revision = scopeConfigRevision
            val generation = scopeTargetState.stamp.generation
            val rate = settings.scopeFrequency("rtt")
            pushExecutor.execute { requestRttScopeDiagnostics(client, revision, generation, rate) }
        }
    }

    private fun requestRttScopeDiagnostics(client: AgentClient, revision: Long, generation: Long, rate: Double) {
        val stillCurrent = synchronized(scopeConfigLock) {
            !disposed && engineState == "running" && clientRef.get() === client &&
                scopeConfigRevision == revision && scopeTargetState.stamp.generation == generation
        }
        if (!stillCurrent) {
            rttDiagnosticsInFlight.set(false)
            return
        }
        client.request("scope_perf", timeoutMs = 2500).whenComplete { reply, error ->
            try {
                val report = if (error == null && reply.get("ok")?.asBoolean == true) {
                    reply.get("result")?.takeIf { it.isJsonObject }?.asJsonObject?.let {
                        RttScopeDiagnostics.from(it, rate, generation)
                    }
                } else null
                synchronized(scopeConfigLock) {
                    if (!disposed && engineState == "running" && clientRef.get() === client &&
                        scopeConfigRevision == revision && scopeTargetState.stamp.generation == generation
                    ) {
                        rttDiagnostics = report?.let { generation to it }
                        nextRttDiagnosticsNanos = System.nanoTime() +
                            if (report != null) 1_000_000_000L else 3_000_000_000L
                    }
                }
            } finally {
                rttDiagnosticsInFlight.set(false)
            }
        }
    }

    fun setWatchFreq(freq: Double) {
        val client = clientRef.get() ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                val resp = client.requestSync("set_watch_freq", JsonObject().apply { addProperty("freq", freq) }, 5000)
                val ok = resp.get("ok")?.asBoolean ?: false
                if (!ok) {
                    val err = resp.get("error")?.asString ?: "未知错误"
                    log.warn("set_watch_freq 失败: $err")
                } else {
                    log.info("set_watch_freq 成功设置采样频率为 ${freq}Hz")
                }
            }.onFailure {
                log.warn("set_watch_freq 通信异常", it)
            }
        }
    }

    fun clearScopeData() {
        synchronized(bufLock) {
            scopeSeries.clear()
            timeOffsetSec = 0.0
            lastRawTimeSec = -1.0
            isNewEngineSession = true
            lastEmittedTimestampNanos = 0L
            scopeFrames.invalidate()
            resetScopeMcpEpoch()
            scopeTimeline.clear()
            scopeTimelineSequence++
        }
        scopeSampleCounter.set(0)
        scopeErrorCounter.set(0)
        scopeDroppedCounter.set(0)
        scopeGapCounter.set(0)
        scopeTransportLostCounter.set(0)
        lastScopeSeqNext = -1L
    }

    internal data class ScopeSnapshot(
        val channels: List<ScopeVariable>,
        val samples: Map<Long, List<ScopeSample>>,
        val xAxis: ScopeXAxis?,
        val stamp: ScopeFrameState.Stamp,
        val streamId: String,
    )

    internal fun selectScopeXAxis(channelId: Long?): Boolean = synchronized(scopeVariables) {
        synchronized(bufLock) {
            val selected = channelId?.takeIf { id -> scopeVariables.any { it.channelId == id } }
            if (scopeXAxisChannelId == selected) return false
            scopeXAxisChannelId = selected
            if (selected != null) scopeSelection = null
            scopeFrames.invalidate()
        }
        persistScope()
        true
    }

    internal fun scopeSnapshot(projector: ScopeXAxis.Projector? = null): ScopeSnapshot {
        val samples = LinkedHashMap<Long, List<ScopeSample>>()
        val (snapshot, xChannelId) = synchronized(bufLock) {
            for ((id, series) in scopeSeries) samples[id] = series.freeze()
            ScopeSnapshot(scopeVariables.map { it.copy() }, samples, null, scopeFrames.stamp, scopeMcpStreamId()) to scopeXAxisChannelId
        }
        val xChannel = snapshot.channels.firstOrNull { it.channelId == xChannelId }
        if (xChannel == null) {
            projector?.clear()
            return snapshot
        }
        val xAxis = projector?.project(samples, xChannel) ?: ScopeXAxis.project(samples, xChannel)
        return snapshot.copy(channels = snapshot.channels.filter { it.channelId != xChannel.channelId }, xAxis = xAxis)
    }

    /** The MCP reader sees only the current binding epoch. Freezing copies tail blocks under the
     * acquisition lock. Searching, statistics and serialization run after the lock is released. */
    private fun scopeMcpStreamId() = "live-$scopeMcpRunId-$scopeMcpEpoch"

    internal fun selectionState(): ScopeSelectionState = synchronized(bufLock) {
        ScopeSelectionState(scopeMcpStreamId(), selectionBounds(), scopeSelection)
    }

    private fun selectionBounds(): ScopeMcpBounds? {
        val first = scopeMcpFirstNanos ?: return null
        if (scopeXAxisChannelId != null || watchBindingsSuspended) return null
        val ranges = scopeVariables.filter { it.visible && it.resolved }.mapNotNull { channel ->
            val series = scopeSeries[channel.channelId] ?: return@mapNotNull null
            val oldest = series.getOrNull(ScopeSamples.firstAtOrAfter(series, first)) ?: return@mapNotNull null
            oldest.timestampNanos to checkNotNull(series.lastSample()).timestampNanos
        }
        val start = ranges.maxOfOrNull { it.first } ?: return null
        val end = ranges.minOf { it.second }
        return ScopeMcpBounds(start, end).takeIf { start <= end }
    }

    internal fun setScopeSelection(streamId: String, fromNs: Long, toNs: Long, clamp: Boolean = false) = synchronized(bufLock) {
        require(streamId == scopeMcpStreamId()) { "采样流已更新，请重新选择区间。" }
        val retained = requireNotNull(selectionBounds()) { "当前没有可选的时间范围。" }
        val from = if (clamp) maxOf(fromNs, retained.fromNs) else fromNs
        val to = if (clamp) minOf(toNs, retained.toNs) else toNs
        require(from >= retained.fromNs && to <= retained.toNs && from < to) { "请选择仍保留的时间范围，结束时间须晚于起点。" }
        scopeSelection = ScopeSelection(streamId, ScopeMcpBounds(from, to))
    }

    internal fun clearScopeSelection() = synchronized(bufLock) { scopeSelection = null }

    private fun scopeMcpSessionKey(session: com.intellij.xdebugger.XDebugSession): String =
        scopeDebugKeys.getOrPut(session) { java.util.UUID.randomUUID().toString() }

    private fun scopeMcpContext() = ScopeMcpContext(project.name, project.basePath,
        scopeMcpFirmware?.takeIf { elfLoaded && !watchBindingsSuspended },
        debugElfProcess?.session?.takeUnless { it.isStopped }?.let(::scopeMcpSessionKey))

    /** Caller holds bufLock. Host notifications are anchored to receipt order, not converted to a device clock. */
    private fun appendScopeEvent(
        kind: ScopeEventKind, detail: String, sampleNs: Long? = null, previousNs: Long? = null,
        pause: ScopeMcpDebugPause? = null, fault: CortexFault? = null,
    ) {
        val anchor = sampleNs ?: if (pause != null) pause.lastScopeSampleNs else
            lastEmittedTimestampNanos.takeIf { scopeMcpFirstNanos != null && !watchBindingsSuspended }
        scopeTimeline.addLast(ScopeTimelineEvent(++scopeTimelineSequence, pause?.streamId ?: scopeMcpStreamId(), kind,
            if (sampleNs != null) ScopeEventClock.SAMPLE_TIMELINE else ScopeEventClock.HOST_OBSERVED,
            System.currentTimeMillis(), anchor, detail, previousNs, pause?.pauseId, fault))
        if (scopeTimeline.size > SCOPE_TIMELINE_CAPACITY) {
            val sampleEvent = scopeTimeline.indexOfFirst { it.clock == ScopeEventClock.SAMPLE_TIMELINE }
            if (sampleEvent >= 0) scopeTimeline.removeAt(sampleEvent) else scopeTimeline.removeFirst()
        }
    }

    internal fun scopeTimelineSnapshot(after: Long): Pair<Long, List<ScopeTimelineEvent>>? = synchronized(bufLock) {
        if (scopeTimelineSequence == after) null else scopeTimelineSequence to scopeTimeline.toList()
    }

    internal fun scopePauseEvidence(pause: ScopeMcpDebugPause): List<ScopeTimelineEvent> = synchronized(bufLock) {
        scopeTimeline.filter { it.pauseId == pause.pauseId && it.streamId == pause.streamId }
    }

    private fun rememberFault(snapshot: CortexFault, pause: ScopeMcpDebugPause?) {
        val firmware = pause?.context?.firmware ?: scopeMcpContext().firmware
        val source = snapshot.source?.takeIf { it.elfPath == firmware?.path && it.line > 0 }
        val fault = snapshot.copy(source = source)
        if (pause != null && scopeTimeline.any { it.pauseId == pause.pauseId && it.fault == fault }) return
        val context = when (fault.exception) {
            3 -> "HardFault"
            4 -> "MemManage"
            5 -> "BusFault"
            6 -> "UsageFault"
            7 -> "SecureFault"
            else -> "检测到粘滞故障标志"
        }
        val reason = fault.reasons.orEmpty().joinToString(" / ")
        val detail = listOf(context, reason).filter(String::isNotEmpty).joinToString(" · ")
        appendScopeEvent(ScopeEventKind.FAULT, detail, pause = pause, fault = fault)
        logLine("〖故障分析〗$detail")
    }

    private fun requestPausedFault(session: com.intellij.xdebugger.XDebugSession) {
        if (currentEffectiveBackend != "openocd" || !currentEffectiveAttachOnly || debugElfProcess?.session !== session) return
        val client = clientRef.get() ?: return
        val paused = synchronized(bufLock) { activeScopeMcpPause() } ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (synchronized(bufLock) { activeScopeMcpPause()?.pauseId } != paused.pauseId) return@executeOnPooledThread
            val result = runCatching { client.requestSync("read_fault", JsonObject(), timeoutMs = 2500) }.getOrNull()
                ?: return@executeOnPooledThread
            val snapshot = CortexFault.parse(result.get("result")) ?: return@executeOnPooledThread
            synchronized(bufLock) {
                val current = activeScopeMcpPause()?.takeIf { it.pauseId == paused.pauseId && clientRef.get() === client }
                    ?: return@synchronized
                rememberFault(snapshot, current)
            }
        }
    }

    private fun markScopeMcpPause(session: com.intellij.xdebugger.XDebugSession) = synchronized(bufLock) {
        if (debugElfProcess?.session?.let { it !== session } == true) return@synchronized
        scopeMcpPause = session to ScopeMcpDebugPause(
            java.util.UUID.randomUUID().toString(), scopeMcpStreamId(), System.currentTimeMillis(),
            lastEmittedTimestampNanos.takeIf { scopeMcpFirstNanos != null && !watchBindingsSuspended },
            session.sessionName,
            scopeMcpSessionKey(session),
            scopeMcpContext(),
        )
        val pause = checkNotNull(scopeMcpPause).second
        val position = runCatching { session.topFramePosition }.getOrNull()
        val location = position?.let { " · ${it.file.name}:${it.line + 1}" }.orEmpty()
        val matchesBreakpoint = position != null && runCatching {
            XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints.any { bp ->
                bp is XLineBreakpoint<*> && bp.isEnabled && bp.fileUrl == position.file.url && bp.line == position.line
            }
        }.getOrDefault(false)
        val detail = "CLion · ${session.sessionName}$location"
        if (matchesBreakpoint) appendScopeEvent(ScopeEventKind.BREAKPOINT, "$detail · 暂停位置与启用的断点重合", pause = pause)
        else appendScopeEvent(ScopeEventKind.PAUSE, detail, pause = pause)
    }

    private fun clearScopeMcpPause(session: com.intellij.xdebugger.XDebugSession) = synchronized(bufLock) {
        if (scopeMcpPause?.first === session) scopeMcpPause = null
    }

    private fun activeScopeMcpPause(): ScopeMcpDebugPause? {
        val (session, pause) = scopeMcpPause ?: return null
        if (!session.isPaused && !session.isSuspended || debugElfProcess?.session?.let { it !== session } == true) return null
        val context = scopeMcpContext()
        if (pause.streamId == scopeMcpStreamId() && pause.context == context) return pause
        val updated = pause.copy(pauseId = java.util.UUID.randomUUID().toString(), streamId = scopeMcpStreamId(),
            lastScopeSampleNs = null, context = context)
        scopeMcpPause = session to updated
        return updated
    }

    internal fun <T> withScopeMcpPause(pauseId: String, action: (ScopeMcpDebugPause) -> T): T = synchronized(bufLock) {
        val pause = requireNotNull(activeScopeMcpPause()?.takeIf { it.pauseId == pauseId }) {
            "The requested CLion pause is no longer active. Get the current debugPause from embedded_scope_status."
        }
        action(pause)
    }

    internal fun isScopeMcpPauseSessionUnique(pauseId: String): Boolean {
        val paused = scopePausedSession(pauseId) ?: return false
        val sessions = com.intellij.xdebugger.XDebuggerManager.getInstance(project).debugSessions
        return sessions.any { it === paused } && sessions.count { it.sessionName == paused.sessionName } == 1
    }

    internal fun scopePausedSession(pauseId: String): com.intellij.xdebugger.XDebugSession? = synchronized(bufLock) {
        scopeMcpPause?.takeIf { !it.first.isStopped && activeScopeMcpPause()?.pauseId == pauseId }?.first
    }

    internal fun monitoredDebugSession(): com.intellij.xdebugger.XDebugSession? =
        debugElfProcess?.session?.takeUnless { it.isStopped }

    internal fun scopeMcpFrame(ids: Set<String>? = null): ScopeMcpFrame = synchronized(bufLock) {
        val firstNs = scopeMcpFirstNanos.takeUnless { watchBindingsSuspended }
        val channels = scopeVariables.asSequence()
            .filter { ids == null || it.channelId.toString() in ids }
            .map { channel ->
                val series = scopeSeries[channel.channelId]?.takeIf { channel.resolved && firstNs != null }
                val first = series?.getOrNull(ScopeSamples.firstAtOrAfter(series, checkNotNull(firstNs)))
                val samples = if (ids != null && first != null) {
                    val frozen = checkNotNull(series).freeze()
                    frozen.subList(ScopeSamples.firstAtOrAfter(frozen, first.timestampNanos), frozen.size)
                } else emptyList()
                ScopeMcpChannel(channel.channelId.toString(), channel.name, channel.format,
                    scopeXAxisChannelId == channel.channelId, channel.resolved, first?.timestampNanos,
                    first?.let { series.lastSample()?.timestampNanos }, samples,
                    series?.evictedThroughNs?.takeIf { it >= checkNotNull(firstNs) })
            }.toList()
        ScopeMcpFrame(scopeMcpStreamId(), engineState, isScopePaused, settings.scopeSource,
            currentScopeFreqHz, scopeDroppedCounter.get(), scopeTransportLostCounter.get(), edtScopeTargetDrops,
            channels, epochStartNs = firstNs, nominalPeriodNs = scopeMcpNominalPeriodNs,
            transportSequenceObserved = scopeMcpSawSequence, debugPause = activeScopeMcpPause(), context = scopeMcpContext(),
            timeline = scopeTimeline.filter { it.streamId == scopeMcpStreamId() }, selection = scopeSelection)
    }

    /** Install an immutable frame only if no invalidation can race its delivery to the panel. */
    internal fun applyScopeFrame(frame: ScopeSnapshot, displayed: ScopeFrameState.Stamp?, render: () -> Unit): Boolean {
        val eligible = synchronized(bufLock) {
            frame.stamp.canReplace(displayed, scopeFrames.stamp)
        }
        if (!eligible) return false
        // 在 bufLock 外执行 Swing 渲染与分栏重建，避免 EDT 布局阻塞高频 agent-reader 采样线程；
        // 渲染完成后复检 epoch，若期间发生失效则返回 false 促使下一帧立即覆盖。
        render()
        return synchronized(bufLock) {
            frame.stamp.canReplace(displayed, scopeFrames.stamp)
        }
    }

    /** 单通道冻结快照：在 bufLock 内调用 freeze() 共享不可变满块并仅复制当前尾块，
     *  避免直接暴露可变 SampleSeries 引发块旋转期无锁读竞态。 */
    fun scopeSeriesSnapshot(channelId: Long): List<ScopeSample>? = synchronized(bufLock) {
        scopeSeries[channelId]?.freeze()
    }

    /** 获取各通道最新有效末值（O(1) 快速查询，供表格刷新，绝不克隆全量历史数据）。 */
    fun scopeLastValues(): Map<Long, Float> = synchronized(bufLock) {
        if (watchBindingsSuspended) return@synchronized emptyMap()
        val map = LinkedHashMap<Long, Float>(scopeSeries.size)
        for (channel in scopeVariables) {
            if (channel.resolved && channel.channelId !in scopeGapPending) {
                scopeSeries[channel.channelId]?.lastValidValue()?.let { map[channel.channelId] = it }
            }
        }
        map
    }

    fun scopeSampleCount(): Long = scopeSampleCounter.get()
    fun scopeErrorCount(): Long = scopeErrorCounter.get()
    fun scopeDroppedCount(): Long = scopeDroppedCounter.get()
    fun scopeGapCount(): Long = scopeGapCounter.get()

    /** 传输丢帧计数（seq 跳变量）——与引擎缺拍（时间线空档）分列 */
    fun scopeTransportLostCount(): Long = scopeTransportLostCounter.get()

    private fun scopeBufferSpanSecInternal(): Double {
        var minNanos = Long.MAX_VALUE
        var maxNanos = Long.MIN_VALUE
        for (deque in scopeSeries.values) {
            if (deque.isNotEmpty()) {
                val first = deque.first().timestampNanos
                val last = deque.last().timestampNanos
                if (first < minNanos) minNanos = first
                if (last > maxNanos) maxNanos = last
            }
        }
        return if (maxNanos > minNanos && minNanos != Long.MAX_VALUE) (maxNanos - minNanos) / 1e9 else 0.0
    }

    /** 缓冲覆盖的时间跨度（秒）。 */
    fun scopeBufferSpanSec(): Double = synchronized(bufLock) {
        scopeBufferSpanSecInternal()
    }

    /** 缓冲口径采样率（点数 - 1）/ 跨度（秒）。 */
    fun scopeBufferRateHz(): Double = synchronized(bufLock) {
        val maxCount = scopeSeries.values.maxOfOrNull { it.size } ?: 0
        val span = scopeBufferSpanSecInternal()
        if (span > 0.0 && maxCount > 1) (maxCount - 1) / span else 0.0
    }

    /** 带宽预检：(fits, bytesPerSecond)。 */
    fun checkBandwidth(freq: Double): CompletableFuture<Pair<Boolean, Long>> {
        val future = CompletableFuture<Pair<Boolean, Long>>()
        val targets = if (watchBindingsSuspended) emptyMap() else ScopeTargetState.readSizes(scopeVariables)
        val client = clientRef.get()
        if (targets.isEmpty()) {
            future.complete(true to 0L)
            return future
        }
        if (client == null) {
            future.completeExceptionally(IllegalStateException("agent 未启动"))
            return future
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val arr = JsonArray()
                targets.forEach { (address, size) ->
                    val pair = JsonArray()
                    pair.add(address)
                    pair.add(size)
                    arr.add(pair)
                }
                val p = JsonObject()
                p.add("targets", arr)
                p.addProperty("freq", freq)
                val resp = client.requestSync("check_bandwidth", p, 5000)
                val ok = resp.get("ok")?.asBoolean ?: false
                if (!ok) {
                    val err = resp.get("error")?.asString ?: "check_bandwidth 失败"
                    throw IllegalStateException(err)
                }
                val o = resp.getAsJsonObject("result")
                val fits = o?.get("fits")?.asBoolean ?: false
                val bytesPerSecond = o?.get("bytesPerSecond")?.asLong ?: 0L
                future.complete(fits to bytesPerSecond)
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    fun readMem(addr: Long, size: Int): CompletableFuture<ByteArray> {
        if (addr < 0x1000L) {
            return CompletableFuture.completedFuture(ByteArray(0))
        }
        val future = CompletableFuture<ByteArray>()
        val client = clientRef.get()
        if (client == null) {
            future.completeExceptionally(IllegalStateException("agent 未启动"))
            return future
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val p = JsonObject()
                p.addProperty("addr", addr)
                p.addProperty("size", size)
                val resp = client.requestSync("read_mem", p, 5000)
                val ok = resp.get("ok")?.asBoolean ?: false
                if (!ok) {
                    val err = resp.get("error")?.asString ?: "read_mem 失败"
                    throw IllegalStateException(err)
                }
                val res = resp.get("result")
                val bytes = if (res != null && res.isJsonArray) {
                    val arr = res.asJsonArray
                    ByteArray(arr.size()) { arr[it].asByte }
                } else {
                    ByteArray(0)
                }
                future.complete(bytes)
            } catch (e: Exception) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    internal fun readMmio(addr: Long, width: Int, count: Int): CompletableFuture<ByteArray> =
        requestMmio("read_mmio", JsonObject().apply {
            addProperty("addr", addr)
            addProperty("width", width)
            addProperty("count", count)
        }).thenApply { result ->
            val values = result.getAsJsonArray("result") ?: error("Agent 未返回寄存器数据")
            check(values.size() == width * count) { "寄存器读取长度不符" }
            ByteArray(values.size()) { values[it].asByte }
        }

    private fun requestMmio(method: String, params: JsonObject): CompletableFuture<JsonObject> {
        val client = clientRef.get() ?: return CompletableFuture.failedFuture(IllegalStateException("Agent 未启动"))
        return CompletableFuture.supplyAsync({
            check(!disposed && clientRef.get() === client) { "Agent 会话已切换" }
            checkedTargetResponse(client.requestSync(method, params, 4000), method)
        }, java.util.concurrent.Executor { ApplicationManager.getApplication().executeOnPooledThread(it) })
    }

    private fun checkedTargetResponse(response: JsonObject, method: String): JsonObject {
        check(response.get("ok")?.asBoolean == true) {
            val message = response.get("error")?.asString.orEmpty()
            if (method.endsWith("_mmio") && message.contains("未知方法"))
                "当前 Agent 不支持按宽度访问寄存器，请使用随插件构建的 Agent"
            else message.ifBlank { "$method 失败" }
        }
        return response
    }

    private val targetWriteLock = Any()

    private fun <T> targetAccess(
        epoch: Long, current: () -> Boolean, work: ((String, JsonObject) -> JsonObject) -> T,
    ): CompletableFuture<T> {
        val client = clientRef.get() ?: return CompletableFuture.failedFuture(IllegalStateException("Agent 未启动"))
        val revision = engineConnectRevision
        val debug = debugElfProcess
        return CompletableFuture.supplyAsync({
            synchronized(targetWriteLock) {
                work { method, params ->
                    val response = synchronized(elfLoadLock) {
                        check(!disposed && clientRef.get() === client && engineConnectRevision == revision &&
                            debugElfProcess === debug && debug?.session?.isStopped != true &&
                            watchBindingEpoch == epoch && !watchBindingsSuspended &&
                            (engineState == "running" || engineState == "halted") && current()) {
                            "连接、固件或监视项已切换，请重新确认目标"
                        }
                        client.request(method, params, 4000)
                    }
                    checkedTargetResponse(response.join(), method)
                }
            }
        }, java.util.concurrent.Executor { ApplicationManager.getApplication().executeOnPooledThread(it) })
    }

    private fun JsonObject.targetBytes(): ByteArray {
        val values = getAsJsonArray("result") ?: error("Agent 未返回数据")
        return ByteArray(values.size()) { values[it].asByte }
    }

    internal fun writeMmio(
        addr: Long, width: Int, mask: ULong, needsCurrent: Boolean, epoch: Long,
        current: () -> Boolean, word: (ULong?) -> ULong,
    ): CompletableFuture<TargetWriteVerification> = targetAccess(epoch, current) { request ->
        val access = JsonObject().apply {
            addProperty("addr", addr)
            addProperty("width", width)
        }
        val read = {
            request("read_mmio", access.deepCopy().apply { addProperty("count", 1) }).targetBytes()
                .also { check(it.size == width) { "寄存器读取长度不符" } }
        }
        val value = word(if (needsCurrent) read().registerWord() else null)
        request("write_mmio", access.deepCopy().apply { addProperty("value", value.toString(16)) })
        if (mask == 0UL) TargetWriteVerification(VerificationState.SKIPPED, detail = "SVD 定义中无可安全校验的位")
        else TargetWriteVerification.readback(width, read) { TargetWriteVerification.register(value, mask, it) }
    }

    internal fun tuningSymbol(item: PersistedTuningItem): SymbolNode? = synchronized(elfLoadLock) {
        if (!elfLoaded || watchBindingsSuspended) return@synchronized null
        staticTuningSymbol(item.expression, item.declarationFile.ifBlank { null })?.takeIf {
            it.size == item.size && it.encoding == item.encoding && it.typeName == item.typeName
        }
    }

    internal fun staticTuningSymbol(expression: String, declarationFile: String?): SymbolNode? = synchronized(elfLoadLock) {
        if (!elfLoaded || watchBindingsSuspended) return@synchronized null
        val layout = ScopeTargetResolver.layout(expression, elfSymbolsByName, incompleteScopeRoots, declarationFile)
            as? ScopeTargetResolver.Layout.Found ?: return@synchronized null
        if (!layout.isSampleable || layout.pointerOffsets.isNotEmpty() ||
            layout.symbol.encoding !in setOf("unsigned", "signed", "float", "bool") || layout.symbol.isPointer) return@synchronized null
        val address = layout.address { null } ?: return@synchronized null
        if (isKnownMmio(address)) return@synchronized null
        layout.symbol.copy(address = address, declFile = layout.declarationFile)
    }

    internal fun writeMem(
        addr: Long, data: ByteArray, epoch: Long, verify: Boolean, current: () -> Boolean,
    ): CompletableFuture<TargetWriteVerification> = targetAccess(epoch, current) { request ->
        require(data.size in listOf(1, 2, 4, 8) && addr in 0x1000L..(0x1_0000_0000L - data.size)) { "无效的内存写入范围" }
        request("write_mem", JsonObject().apply {
            addProperty("addr", addr)
            add("data", JsonArray().apply { data.forEach { add(it.toInt() and 255) } })
        })
        if (!verify || isKnownMmio(addr)) {
            TargetWriteVerification(VerificationState.SKIPPED, detail = "未确认是可安全回读的 ELF 标量")
        } else TargetWriteVerification.readback(data.size, {
            request("read_mem", memoryReadParams(addr, data.size)).targetBytes()
        }) { TargetWriteVerification.memory(data, it) }
    }

    internal fun readTuningValue(item: PersistedTuningItem, symbol: SymbolNode, epoch: Long): CompletableFuture<ByteArray> =
        targetAccess(epoch, { tuningSymbol(item) == symbol }) { request ->
            request("read_mem", memoryReadParams(symbol.address, symbol.size)).targetBytes()
                .also { check(it.size == symbol.size) { "读取长度不符" } }
        }

    private fun memoryReadParams(address: Long, size: Int) = JsonObject().apply {
        addProperty("addr", address)
        addProperty("size", size)
    }

    private fun isKnownMmio(address: Long): Boolean =
        address in 0x4000_0000L..0x5FFF_FFFFL || address >= 0xE000_0000L

    // ================= 目标推送（防抖合并，符号树批量添加只产生一次请求） =================

    fun pushWatchTargets() = synchronized(elfLoadLock) {
        if (disposed || !watchPushPending.compareAndSet(false, true)) return@synchronized
        pushExecutor.schedule({
            watchPushPending.set(false)
            doPushWatchTargets()
        }, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
        Unit
    }

    private fun doPushWatchTargets() {
        synchronized(elfLoadLock) {
            val client = clientRef.get() ?: return
            if (disposed) return
            val targets = JsonArray()
            if (!watchBindingsSuspended) {
                fun addTarget(id: String, address: Long, size: Int, autoRefresh: Boolean) {
                    if (address < 0x1000L) return
                    targets.add(JsonObject().apply {
                        addProperty("id", id)
                        addProperty("addr", address)
                        addProperty("size", size.coerceIn(1, 4096))
                        addProperty("autoRefresh", autoRefresh)
                    })
                }
                watchItems.forEach { addTarget(it.id, it.address, it.size, it.autoRefresh) }
                synchronized(dynamicWatchTargets) {
                    dynamicWatchTargets.values.forEach { addTarget(it.id, it.address, it.size, it.autoRefresh) }
                }
            }
            client.request("set_watch_targets", JsonObject().apply { add("targets", targets) }, 5000)
                .whenComplete { reply, error ->
                    if (error != null) log.warn("set_watch_targets 失败", error)
                    else if (reply.get("ok")?.asBoolean != true) {
                        log.warn("set_watch_targets: " + reply.get("error")?.asString)
                    }
                }
        }
        val isDebuggerPaused = org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project)
        if (isDebuggerPaused && settings.pausePollingOnBreakpoint) {
            ApplicationManager.getApplication().executeOnPooledThread { sampleWatchOnceOnPause() }
        }
    }

    fun pushScopeTargets() = synchronized(elfLoadLock) {
        if (disposed || !scopePushPending.compareAndSet(false, true)) return@synchronized
        pushExecutor.schedule({
            scopePushPending.set(false)
            doPushScopeTargets()
        }, 150, java.util.concurrent.TimeUnit.MILLISECONDS)
        Unit
    }

    private var omittedScopeChannels = 0

    private fun doPushScopeTargets() {
        val (arr, response) = synchronized(elfLoadLock) {
            val client = clientRef.get() ?: return
            if (disposed) return
            // Decide when this request is sent. A delayed pause task must observe a later resume.
            val suppress = watchBindingsSuspended || (settings.pausePollingOnBreakpoint &&
                org.embedded.monitor.cmake.OpenOcdConfigReader.isAnySessionPaused(project))
            val (generation, targets) = synchronized(bufLock) {
                if (scopeTargetState.setSuspended(suppress)) {
                    scopeFrames.invalidate()
                    lastScopeSeqNext = -1L
                    if (suppress) scopeGapPending.addAll(scopeVariables.map { it.channelId })
                }
                val targets = if (suppress) emptyMap() else ScopeTargetState.readSizes(scopeVariables)
                scopeTargetState.stamp.generation to targets
            }
            if (!suppress) {
                // Older project files can contain more targets than the current Agent permits.
                val omitted = scopeVariables.count {
                    it.resolved && (it.address !in targets || !ScopeTargetState.validTarget(it.address, it.size))
                }
                if (omitted > 0 && omitted != omittedScopeChannels) {
                    notify("有 $omitted 个示波通道超出 Agent 支持范围，其他通道继续采样。")
                }
                omittedScopeChannels = omitted
            }
            val arr = JsonArray()
            for ((address, size) in targets) {
                arr.add(JsonObject().apply {
                    addProperty("addr", address)
                    addProperty("size", size)
                })
            }
            arr to client.request("set_scope_targets", JsonObject().apply {
                add("targets", arr)
                addProperty("generation", generation)
            }, 5000)
        }
        response.whenComplete { reply, error ->
            if (error != null) log.warn("set_scope_targets 失败", error)
            else if (reply.get("ok")?.asBoolean != true) {
                log.warn("set_scope_targets: " + reply.get("error")?.asString)
                notify("Agent 拒绝了示波通道配置：${reply.get("error")?.asString ?: "未知错误"}")
            }
        }
        checkScopeBandwidth(arr)
    }

    private fun canRefreshScopePointers(): Boolean =
        !disposed && elfLoaded && !watchBindingsSuspended && !scopeTargetState.stamp.suspended &&
            desiredRunning.get() && engineState == "running" && !isHaltedByDebug

    private fun readPointerAddress(client: AgentClient, address: Long): Long? = runCatching {
        val response = client.requestSync("read_mem", JsonObject().apply {
            addProperty("addr", address)
            addProperty("size", 4)
        }, 2500)
        if (response.get("ok")?.asBoolean != true) return null
        val bytes = response.getAsJsonArray("result")
        if (bytes.size() != 4) return null
        (0 until 4).fold(0L) { value, index ->
            value or ((bytes[index].asLong and 0xffL) shl (index * 8))
        }
    }.getOrNull()

    private fun scopeLayout(channel: ScopeVariable): ScopeTargetResolver.Layout =
        ScopeTargetResolver.layout(checkNotNull(channel.expression), elfSymbolsByName, incompleteScopeRoots,
            channel.declarationFile)

    /** Pointer reads run separately from configuration pushes and share reads of the same pointer. */
    private fun refreshScopePointers() {
        if (!canRefreshScopePointers()) return
        val client = clientRef.get() ?: return
        val (epoch, channels) = synchronized(elfLoadLock) {
            if (!canRefreshScopePointers()) return
            watchBindingEpoch to scopeVariables.mapNotNull { channel ->
                if (channel.expression == null) return@mapNotNull null
                val layout = scopeLayout(channel) as? ScopeTargetResolver.Layout.Found ?: return@mapNotNull null
                if (layout.pointerOffsets.isEmpty() || !layout.isSampleable) {
                    return@mapNotNull null
                }
                channel to layout
            }
        }
        if (channels.isEmpty()) return
        val addresses = ScopeTargetResolver.resolvePointerPass(channels.map { it.second }) { address ->
            if (epoch == watchBindingEpoch && canRefreshScopePointers()) readPointerAddress(client, address)
            else null
        }
        val updated = synchronized(elfLoadLock) {
            if (epoch != watchBindingEpoch || clientRef.get() !== client || !canRefreshScopePointers()) return
            synchronized(scopeVariables) {
                val current = scopeVariables.associateBy { it.channelId }
                val updates = buildMap {
                    for ((index, binding) in channels.withIndex()) {
                        val (old, layout) = binding
                        val channel = current[old.channelId] ?: continue
                        if (old.expression != channel.expression || old.declarationFile != channel.declarationFile) continue
                        put(channel.channelId, ScopeTargetResolver.rebind(channel, layout, false, addresses[index]))
                    }
                }
                publishScopeBindings(updates, persist = false)
            }
        }
        if (updated) pushScopeTargets()
    }

    /** The caller holds scopeVariables. Update the bindings and their sample history together. */
    private fun publishScopeBindings(updates: Map<Long, ScopeVariable?>, persist: Boolean = true): Boolean {
        var changed = false
        var targetsChanged = false
        var formatChanged = false
        synchronized(bufLock) {
            for (previous in scopeVariables.toList()) {
                val id = previous.channelId
                if (!updates.containsKey(id)) continue
                val next = updates[id]
                if (next == previous) continue
                changed = true
                formatChanged = formatChanged || (next != null && previous.format != next.format)
                if (next == null || previous.format != next.format || previous.size != next.size) {
                    scopeSeries.remove(id)
                }
                if (next == null) {
                    scopeGapPending.remove(id)
                    if (scopeXAxisChannelId == id) scopeXAxisChannelId = null
                    scopeVariables.remove(previous)
                } else {
                    if (previous.address != next.address || previous.resolved != next.resolved) scopeGapPending.add(id)
                    scopeVariables[scopeVariables.indexOf(previous)] = next
                }
                targetsChanged = targetsChanged || next == null || previous.address != next.address ||
                    previous.size != next.size || previous.resolved != next.resolved
            }
            if (targetsChanged) advanceScopeGeneration()
            else if (changed) {
                scopeFrames.invalidate()
                if (formatChanged) resetScopeMcpEpoch()
            }
        }
        if (changed && persist) persistScope()
        return changed
    }

    /** The caller holds bufLock. Discard older batches without counting the change as lost IPC. */
    private fun advanceScopeGeneration() {
        scopeTargetState.invalidate()
        scopeFrames.invalidate()
        resetScopeMcpEpoch()
        lastScopeSeqNext = -1L
    }

    private fun resetScopeMcpEpoch() {
        scopeMcpEpoch++
        scopeSelection = null
        scopeMcpFirstNanos = null
        scopeMcpNominalPeriodNs = null
        scopeMcpSawSequence = false
    }

    /** 带宽预警标志：目标/频率变化时重置，同类告警只提示一次 */
    private val scopeBandwidthWarned = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 示波速率可行性预警：连接目标/频率后询问 agent 的 check_bandwidth，
     * 超出链路带宽时告知用户实际采样率达不到设定值（UI 已显示 actualRateHz，
     * 此处补一个主动提示——之前用户设 10000Hz 实测只有 ~2700Hz 且无任何预警）。
     */
    private fun checkScopeBandwidth(arr: JsonArray) {
        val client = clientRef.get() ?: return
        if (arr.size() == 0) {
            scopeBandwidthWarned.set(false)
            return
        }
        val freq = currentScopeFreqHz
        val targets = JsonArray().apply {
            arr.forEach { target ->
                add(JsonArray().apply {
                    add(target.asJsonObject.get("addr"))
                    add(target.asJsonObject.get("size"))
                })
            }
        }
        val generation = scopeTargetState.stamp.generation
        client.request("check_bandwidth", JsonObject().apply {
            add("targets", targets)
            addProperty("freq", freq)
        }, 5000).thenAccept { resp ->
            if (clientRef.get() !== client || scopeTargetState.stamp.generation != generation ||
                currentScopeFreqHz != freq
            ) return@thenAccept
            val o = resp.get("result")?.takeIf { !it.isJsonNull }?.asJsonObject
            val fits = o?.get("fits")?.asBoolean
            if (fits == false && scopeBandwidthWarned.compareAndSet(false, true)) {
                val bps = o.get("bytesPerSecond")?.asLong ?: -1L
                notify(
                    "示波器：当前 ${arr.size()} 通道 × ${freq.toInt()}Hz 超出探针链路带宽" +
                        (if (bps > 0) "（预计占用 ${"%.0f".format(bps / 1000.0)}KB/s）" else "") +
                        "，实际采样率将低于设定值。可降低采样频率或减少通道。",
                    com.intellij.notification.NotificationType.WARNING,
                )
            }
        }.exceptionally { null }
    }

    // ================= 持久化同步 =================

    private fun persistWatches() {
        settings.update { s ->
            s.watchItems = watchItems.map {
                org.embedded.monitor.settings.PersistedWatchItem(it.expr, it.autoRefresh, it.evalOnly, it.declarationFile.orEmpty())
            }.toMutableList()
        }
    }

    private fun persistScope() {
        settings.update { s ->
            s.scopeChannels = scopeVariables.map {
                org.embedded.monitor.settings.PersistedScopeChannel(
                    it.name, it.address, it.size,
                    encodingOf(it.format), it.format.name, it.colorIndex, it.visible,
                    it.customColor?.rgb ?: -1,
                    it.expression ?: "", it.expression == null, it.formatOverride, it.declarationFile.orEmpty(),
                    useAsXAxis = it.channelId == scopeXAxisChannelId,
                    displayLane = it.displayLane,
                )
            }.toMutableList()
        }
    }

    fun elfVariableCount(): Int = elfVariables.size

    fun elfVariables(): List<SymbolNode> = if (watchBindingsSuspended) emptyList() else elfVariables



    override fun dispose() {
        synchronized(elfLoadLock) {
            disposed = true
            elfRequest++
            elfLoadFuture?.complete(false)
        }
        closeAgent()
        // 监督/推送调度器若不关闭，项目关闭后仍会周期性访问已 dispose 的 project
        supervisor.shutdownNow()
        synchronized(scopeConfigLock) {
            scopeSourceListeners.clear()
            pushExecutor.shutdownNow()
        }
        scopePointerExecutor.shutdownNow()
        elfLoadExecutor.shutdownNow()
    }
}
