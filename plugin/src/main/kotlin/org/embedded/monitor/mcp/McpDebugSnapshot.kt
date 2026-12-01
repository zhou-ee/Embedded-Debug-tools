package org.embedded.monitor.mcp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpSessionInvocationMode
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolFilterProvider
import com.intellij.mcpserver.McpToolInvocationMode
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.mcpserver.mcpCallInfo
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject as McpJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.embedded.monitor.registers.SvdAutoLocator
import org.embedded.monitor.registers.SvdParser
import org.embedded.monitor.registers.SvdRegisterReadPolicy
import java.nio.file.Files
import java.nio.file.Path

internal data class ScopeMcpSnapshotSection(val state: String, val result: JsonObject? = null, val message: String? = null)

internal data class ScopeMcpDebuggerSnapshot(
    val pause: ScopeMcpDebugPause,
    val debuggerSessionId: String,
    val sections: Map<String, ScopeMcpSnapshotSection>,
    val incident: ScopeMcpIncident? = null,
)

/** Narrow delegation to the IDE's own filtered debugger tools, in the original MCP project context. */
internal class McpDebugSnapshot(private val tools: Map<String, McpTool>) {
    fun capabilities() = namesBySection.mapValues { (_, tool) -> tool in tools }

    suspend fun resolveSession(pause: ScopeMcpDebugPause): String {
        val status = read("xdebug_get_debugger_status", McpJsonObject(emptyMap()), 4000)
        val sessions = status.result?.get("sessions")?.takeIf { it.isJsonArray }?.asJsonArray
        val matches = sessions?.mapNotNull { it.takeIf { it.isJsonObject }?.asJsonObject }.orEmpty().filter {
            it.string("name") == pause.debugSessionName && it.string("state").equals("paused", true)
        }
        return requireNotNull(matches.singleOrNull()?.string("sessionId")?.takeIf { it.isNotBlank() }) {
            status.message ?: "Could not resolve a unique paused CLion debugger session."
        }
    }

    suspend fun collect(
        project: Project, pause: ScopeMcpDebugPause, registers: List<String>, ensureCurrent: () -> Unit,
    ): ScopeMcpDebuggerSnapshot {
        ensureCurrent()
        val session = resolveSession(pause)
        ensureCurrent()
        val sections = linkedMapOf<String, ScopeMcpSnapshotSection>()
        for ((section, tool) in namesBySection) {
            if (section == "session") continue
            ensureCurrent()
            val response = if (section == "svd") {
                if (registers.isEmpty()) ScopeMcpSnapshotSection("skipped", message = "No SVD registers selected.")
                else if (tool !in tools) unavailable(tool)
                else readSvd(project, session, registers, ensureCurrent)
            } else {
                read(tool, buildJsonObject {
                    put("sessionId", session)
                    if (section == "stack") put("limit", 24)
                }, if (section == "freertos") 9000 else 5000)
            }
            ensureCurrent()
            val resultId = response.result?.string("sessionId")
            sections[section] = if (resultId != null && resultId != session)
                ScopeMcpSnapshotSection("error", message = "CLion returned a different debugger session.") else response
        }
        return ScopeMcpDebuggerSnapshot(pause, session, sections)
    }

    private suspend fun readSvd(
        project: Project, session: String, selected: List<String>, ensureCurrent: () -> Unit,
    ): ScopeMcpSnapshotSection = withContext(Dispatchers.IO) {
        val file = SvdAutoLocator.locateSvdFile(project)
            ?: return@withContext ScopeMcpSnapshotSection("unavailable", message = "Select a CMSIS-SVD file in the register view.")
        var pending: Path? = null
        try {
            require(file.length() in 1..32_000_000) { "The selected SVD file is empty or exceeds 32 MB." }
            val copy = Files.createTempFile("embedded-monitor-snapshot-", ".svd")
            pending = copy
            Files.newOutputStream(copy).use { output -> file.inputStream().use { it.copyTo(output) } }
            val device = SvdParser.parse(copy.toFile())
            val registers = device.peripherals.flatMap { it.registers }
            val byPath = registers.groupBy { it.path.replace('/', '.') }
            val policy = SvdRegisterReadPolicy(registers)
            val blocked = selected.filter { name -> byPath[name]?.singleOrNull()?.let(policy::mayPoll) != true }
            val safe = selected - blocked.toSet()
            if (safe.isEmpty()) return@withContext ScopeMcpSnapshotSection("unavailable",
                message = "Unavailable or has SVD read side effects: ${blocked.joinToString()}")
            ensureCurrent()
            val response = read(namesBySection.getValue("svd"), buildJsonObject {
                put("sessionId", session)
                put("svdPath", copy.toString())
                put("registers", JsonArray(safe.map(::JsonPrimitive)))
            }, 5000)
            if (blocked.isEmpty() || response.result == null) response else response.copy(
                state = "partial", message = "Skipped unavailable registers or registers with SVD read side effects: ${blocked.joinToString()}",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An invalidated pause is checked again by the caller after this section.
            ScopeMcpSnapshotSection("error", message = e.message?.take(512) ?: "Could not prepare the selected SVD registers.")
        } finally {
            pending?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private suspend fun read(toolName: String, args: McpJsonObject, timeout: Long): ScopeMcpSnapshotSection {
        val tool = tools[toolName] ?: return unavailable(toolName)
        return try {
            val result = withTimeoutOrNull(timeout) { tool.call(args) }
                ?: return ScopeMcpSnapshotSection("timeout", message = "CLion did not finish in ${timeout / 1000} seconds.")
            if (result.isError) {
                val message = result.content.firstOrNull()?.let { content ->
                    (content as? com.intellij.mcpserver.McpToolCallResultContent.Text)?.text
                }
                return ScopeMcpSnapshotSection("error", message = message?.take(512) ?: "CLion rejected the request.")
            }
            val json = result.structuredContent?.toString() ?: result.content.singleOrNull()?.let { content ->
                (content as? com.intellij.mcpserver.McpToolCallResultContent.Text)?.text
            }
                ?: return ScopeMcpSnapshotSection("error", message = "CLion did not return a structured result.")
            if (json.length > 131_072) return ScopeMcpSnapshotSection("too_large", message = "Result exceeded 131072 characters.")
            ScopeMcpSnapshotSection("ok", JsonParser.parseString(json).asJsonObject)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpExpectedError) {
            ScopeMcpSnapshotSection("error", message = e.message?.take(512) ?: "CLion rejected the request.")
        } catch (e: Exception) {
            ScopeMcpSnapshotSection("error", message = e.message?.take(512) ?: "CLion could not read the requested section.")
        }
    }

    private fun unavailable(tool: String) = ScopeMcpSnapshotSection("unavailable",
        message = "$tool is unavailable for this CLion MCP connection.")

    companion object {
        val namesBySection = linkedMapOf(
            "session" to "xdebug_get_debugger_status",
            "stack" to "xdebug_get_stack",
            "registers" to "xdebug_get_registers",
            "svd" to "xdebug_read_svd_registers",
            "freertos" to "xdebug_read_freertos_objects",
        )

        suspend fun current(): McpDebugSnapshot {
            val options = currentCoroutineContext().mcpCallInfo.mcpSessionOptions
            val routed = options.invocationMode == McpSessionInvocationMode.VIA_ROUTER
            val mode = if (routed) McpToolInvocationMode.VIA_ROUTER else McpToolInvocationMode.DIRECT
            val candidates = McpToolsProvider.EP.extensionList.flatMap { it.getTools() }
                .filter { it.descriptor.name in namesBySection.values && options.toolFilter?.shouldInclude(it) != false }
            val context = McpToolFilterProvider.McpToolFilterContext(candidates)
            McpToolFilterProvider.EP.extensionList.forEach { it.applyFilters(context, null, options, mode) }
            val exposed = if (routed) context.onTools + context.routerOnlyTools else context.onTools
            return McpDebugSnapshot(exposed.associateBy { it.descriptor.name })
        }

        private fun JsonObject.string(name: String): String? =
            get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    }
}
