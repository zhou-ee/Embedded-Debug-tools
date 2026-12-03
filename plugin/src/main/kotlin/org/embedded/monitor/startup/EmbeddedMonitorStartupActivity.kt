package org.embedded.monitor.startup

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.embedded.monitor.agent.AgentService
import org.embedded.monitor.cmake.ElfAutoResolver
import org.embedded.monitor.settings.EmbeddedMonitorSettings
import java.io.File
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 工程打开后的无感预热：探测到 ELF（识别为嵌入式工程）才预加载符号表；
 * 普通工程零开销（不拉起 agent、不弹任何 UI）。
 */
class EmbeddedMonitorStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (project.isDisposed) return
        val shouldPreload = withContext(Dispatchers.IO) {
            if (project.isDisposed) return@withContext false
            val hasOverride = EmbeddedMonitorSettings.getInstance(project)
                .elfOverride.trim().let { it.isNotEmpty() && File(it).isFile }
            if (hasOverride) return@withContext true
            runCatching { ElfAutoResolver.candidates(project) }
                .getOrDefault(emptyList())
                .isNotEmpty()
        }
        if (!shouldPreload || project.isDisposed) return
        // 嵌入式工程：预拉起 agent 并加载最优 ELF（随项目协程生命周期自动取消）
        val service = AgentService.getInstance(project)
        val future = service.autoDetectElf()
        try {
            withTimeoutOrNull(90_000L) {
                suspendCancellableCoroutine<File?> { cont ->
                    future.whenComplete { file, err ->
                        if (!cont.isActive) return@whenComplete
                        if (err != null) cont.resumeWithException(err) else cont.resume(file)
                    }
                }
                true
            } ?: throw TimeoutException("ELF 自动加载超时（90s）")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!project.isDisposed) {
                service.notify("ELF 自动加载失败: ${e.message}")
            }
        }
    }
}
