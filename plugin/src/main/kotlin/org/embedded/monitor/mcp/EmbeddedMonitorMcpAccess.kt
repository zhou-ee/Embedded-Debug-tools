package org.embedded.monitor.mcp

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.util.concurrent.atomic.AtomicBoolean

@Service(Service.Level.PROJECT)
internal class EmbeddedMonitorMcpAccess(project: Project) {
    private val properties = PropertiesComponent.getInstance(project)
    private var enabled = properties.getBoolean(ACCESS_PROPERTY, DEFAULT_ENABLED)
    private val captures = LinkedHashMap<String, ScopeMcpFrame>()
    private val timedCaptureRunning = AtomicBoolean()

    @Synchronized
    fun isEnabled(): Boolean = enabled

    @Synchronized
    fun setEnabled(value: Boolean) {
        if (value == enabled) return
        enabled = value
        if (!value) captures.clear()
        properties.setValue(ACCESS_PROPERTY, value, DEFAULT_ENABLED)
    }

    @Synchronized
    fun requireEnabled() {
        require(enabled) { "Enable read-only MCP access in Settings | Tools | Embedded Monitor for this project." }
    }

    @Synchronized
    fun keep(frame: ScopeMcpFrame) {
        requireEnabled()
        if (captures.size >= MAX_CAPTURES) captures.remove(captures.keys.first())
        captures[frame.id] = frame
    }

    @Synchronized
    fun capture(id: String): ScopeMcpFrame {
        requireEnabled()
        return requireNotNull(captures[id]) {
            "Capture is unavailable. This project keeps the latest $MAX_CAPTURES MCP captures until closed or access is disabled."
        }
    }

    suspend fun collectTimedCapture(block: suspend () -> ScopeMcpFrame): ScopeMcpFrame {
        require(timedCaptureRunning.compareAndSet(false, true)) { "A timed scope capture is already running in this project." }
        try {
            return block()
        } finally {
            timedCaptureRunning.set(false)
        }
    }

    companion object {
        private const val ACCESS_PROPERTY = "embedded.monitor.mcp.read.enabled"
        private const val DEFAULT_ENABLED = true
        private const val MAX_CAPTURES = 3

        fun getInstance(project: Project): EmbeddedMonitorMcpAccess = project.service()
    }
}
