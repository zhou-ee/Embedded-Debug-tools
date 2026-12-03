package org.embedded.monitor.cmake

import com.intellij.openapi.diagnostic.Logger
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import java.io.File
import java.util.concurrent.TimeUnit

/** Resolve the binary chosen by this launch, including CLion embedded targets with no local inferior. */
internal object DebugFirmwareElf {
    private val log = Logger.getInstance(DebugFirmwareElf::class.java)
    private const val CIDR_PROCESS = "com.jetbrains.cidr.execution.debugger.CidrDebugProcess"
    enum class Readiness { LOADING, READY, UNKNOWN, STOPPED }

    fun supports(process: XDebugProcess): Boolean = hierarchy(process).any { it.name == CIDR_PROCESS }

    fun resolve(process: XDebugProcess): File? {
        // The embedded launcher uses DebugTargetData.binaryFile when loading the GDB target.
        val embeddedData = member(process, "getDebugTargetData")
        (embeddedData?.let { member(it, "getBinaryFile") } as? File)?.let { return it.takeIf(::isElf) }

        // Other CIDR launchers resolve the run file through their own execution environment.
        val state = runCatching { process.session.executionEnvironment?.state }.getOrNull()
        val launcher = state?.let { member(it, "getLauncher") }
        val runFilePair = launcher?.let { member(it, "getRunFileAndEnvironment") }
        val runFile = when (runFilePair) {
            is com.intellij.openapi.util.Pair<*, *> -> runFilePair.first
            is Pair<*, *> -> runFilePair.first
            else -> null
        }
        (runFile as? File)?.let { return it.takeIf(::isElf) }

        val params = member(process, "getRunParameters")
        val installer = params?.let { member(it, "getInstaller") }
        return (installer?.let { member(it, "getExecutableFile") } as? File)?.takeIf(::isElf)
    }

    fun hasSuspendedFrame(session: XDebugSession): Boolean = runCatching {
        !session.isStopped && (session.isPaused || session.isSuspended) && session.currentStackFrame != null
    }.getOrDefault(false)

    fun readiness(process: XDebugProcess, sawSuspendedFrame: Boolean): Readiness {
        val session = process.session
        if (session.isStopped) return Readiness.STOPPED
        val state = runCatching {
            val owner = hierarchy(process).first { it.name == CIDR_PROCESS }
            val field = owner.getDeclaredField("myState")
            if (field.trySetAccessible()) (field.get(process) as? Enum<*>)?.name else null
        }.onFailure { e ->
            log.debug("读取 CidrDebugProcess.myState 失败", e)
        }.getOrNull()
        return classify(state, sawSuspendedFrame || hasSuspendedFrame(session))
    }

    internal fun classify(cidrState: String?, hasSuspendedFrame: Boolean): Readiness = when (cidrState) {
        "INITIALIZED", "STARTING" -> Readiness.LOADING
        "STARTED" -> Readiness.READY
        "FINISHED" -> Readiness.STOPPED
        else -> if (hasSuspendedFrame) Readiness.READY else Readiness.UNKNOWN
    }

    /** On timeout return the last observation. Only READY authorizes opening the ELF. */
    internal fun awaitReadiness(
        current: () -> Boolean,
        probe: () -> Readiness,
        timeoutNanos: Long = TimeUnit.SECONDS.toNanos(90),
        nanoTime: () -> Long = System::nanoTime,
        pause: () -> Unit = { Thread.sleep(100) },
    ): Readiness {
        val startedAt = nanoTime()
        while (current()) {
            val readiness = probe()
            if (readiness == Readiness.READY || readiness == Readiness.STOPPED ||
                nanoTime() - startedAt >= timeoutNanos
            ) return readiness
            pause()
        }
        return Readiness.STOPPED
    }

    private fun isElf(file: File): Boolean = runCatching {
        file.inputStream().use { it.readNBytes(4).contentEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46)) }
    }.getOrDefault(false)

    private fun hierarchy(instance: Any): Sequence<Class<*>> =
        generateSequence<Class<*>>(instance.javaClass) { it.superclass }

    private fun member(instance: Any, name: String): Any? = runCatching {
        val method = hierarchy(instance).firstNotNullOfOrNull { type ->
            runCatching { type.getDeclaredMethod(name) }.getOrNull()
        } ?: return null
        if (!method.trySetAccessible()) return null
        method.invoke(instance)
    }.onFailure { e ->
        log.debug("反射调用 ${instance.javaClass.simpleName}.$name 失败", e)
    }.getOrNull()
}
