package org.embedded.monitor.cmake

import com.intellij.xdebugger.XDebugProcess
import java.io.File

/** Resolve the binary chosen by this launch, including CLion embedded targets with no local inferior. */
internal object DebugFirmwareElf {
    private const val CIDR_PROCESS = "com.jetbrains.cidr.execution.debugger.CidrDebugProcess"

    fun supports(process: XDebugProcess): Boolean = hierarchy(process).any { it.name == CIDR_PROCESS }

    fun resolve(process: XDebugProcess): File? {
        // The embedded launcher uses DebugTargetData.binaryFile when loading the GDB target.
        val embeddedData = member(process, "getDebugTargetData")
        (embeddedData?.let { member(it, "getBinaryFile") } as? File)?.let { return it.takeIf(::isElf) }

        // Other CIDR launchers resolve the run file through their own execution environment.
        val state = runCatching { process.session.executionEnvironment?.state }.getOrNull()
        val launcher = state?.let { member(it, "getLauncher") }
        val runFile = (launcher?.let { member(it, "getRunFileAndEnvironment") } as? Pair<*, *>)?.first
        (runFile as? File)?.let { return it.takeIf(::isElf) }

        val params = member(process, "getRunParameters")
        val installer = params?.let { member(it, "getInstaller") }
        return (installer?.let { member(it, "getExecutableFile") } as? File)?.takeIf(::isElf)
    }

    fun ready(process: XDebugProcess): Boolean? = runCatching {
        val owner = hierarchy(process).first { it.name == CIDR_PROCESS }
        val state = owner.getDeclaredField("myState")
        if (!state.trySetAccessible()) return null
        (state.get(process) as? Enum<*>)?.name?.let { it == "STARTED" }
    }.getOrNull()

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
    }.getOrNull()
}
