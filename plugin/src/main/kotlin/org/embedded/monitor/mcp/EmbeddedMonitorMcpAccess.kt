package org.embedded.monitor.mcp

import com.google.gson.JsonObject
import org.embedded.monitor.core.SCOPE_TIMELINE_CAPACITY
import org.embedded.monitor.core.ScopeTimelineEvent
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

@Service(Service.Level.PROJECT)
internal class EmbeddedMonitorMcpAccess(project: Project) : Disposable {
    private val properties = PropertiesComponent.getInstance(project)
    private var enabled = properties.getBoolean(ACCESS_PROPERTY, DEFAULT_ENABLED)
    private val captures = LinkedHashMap<String, ScopeMcpFrame>()
    private val captureCsvPaths = LinkedHashMap<String, Path>()
    private val timedCaptureRunning = AtomicBoolean()
    private val recordingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recordings = LinkedHashMap<String, ScopeMcpRecording>()
    private val triggers = LinkedHashMap<String, ScopeMcpTriggeredCapture>()
    private var activeRecording: ScopeMcpRecording? = null
    private var activeRecordingJob: Job? = null
    private var activeTrigger: ScopeMcpTriggeredCapture? = null
    private var activeTriggerJob: Job? = null

    @Synchronized
    fun isEnabled(): Boolean = enabled

    @Synchronized
    fun setEnabled(value: Boolean) {
        if (value == enabled) return
        enabled = value
        if (!value) clearCaptures()
        properties.setValue(ACCESS_PROPERTY, value, DEFAULT_ENABLED)
    }

    @Synchronized
    fun requireEnabled() {
        require(enabled) { "Enable read-only MCP access in Settings | Tools | Embedded Monitor for this project." }
    }

    @Synchronized
    fun keep(frame: ScopeMcpFrame, csvPath: Path? = null) {
        requireEnabled()
        if (captures.size >= MAX_CAPTURES) {
            val evicted = captures.keys.first()
            captures.remove(evicted)
            captureCsvPaths.remove(evicted)?.let { runCatching { Files.deleteIfExists(it) } }
        }
        captures[frame.id] = frame
        if (csvPath != null) captureCsvPaths[frame.id] = csvPath
    }

    @Synchronized
    fun capture(id: String): ScopeMcpFrame {
        requireEnabled()
        return requireNotNull(captures[id]) {
            "Capture is unavailable. This project keeps the latest $MAX_CAPTURES MCP captures until closed or access is disabled."
        }
    }

    @Synchronized
    fun latestCapture(): ScopeMcpFrame? = captures.values.lastOrNull()

    @Synchronized
    fun attachSnapshot(id: String, pause: ScopeMcpDebugPause, tool: String, result: JsonObject, debuggerSessionId: String?,
                       events: List<ScopeTimelineEvent> = emptyList()): ScopeMcpIncident {
        val updated = ScopeMcpIncidents.attach(capture(id), pause, tool, result, debuggerSessionId)
        captures[id] = updated.withTimeline(events)
        return checkNotNull(updated.incident)
    }

    @Synchronized
    fun attachCollectedSnapshot(id: String, snapshot: ScopeMcpDebuggerSnapshot): ScopeMcpDebuggerSnapshot {
        val frame = capture(id)
        val offset = ScopeMcpIncidents.verify(frame, snapshot.pause)
        val incident = ScopeMcpIncident(snapshot.pause, offset.takeIf { frame.crossing != null },
            frame.incident?.clientSuppliedResults.orEmpty(), snapshot.debuggerSessionId, snapshot.sections,
            snapshot.pause.lastScopeSampleNs?.minus(offset), offset)
        captures[id] = frame.copy(incident = incident).withTimeline(snapshot.timeline.orEmpty())
        return snapshot.copy(incident = incident)
    }

    private fun ScopeMcpFrame.withTimeline(events: List<ScopeTimelineEvent>): ScopeMcpFrame =
        if (events.isEmpty()) this else copy(timeline = (timeline.orEmpty() + events).distinctBy { it.id }.takeLast(SCOPE_TIMELINE_CAPACITY))

    @Synchronized
    fun startRecording(
        initial: ScopeMcpFrame, ids: List<String>, seconds: Int, snapshot: () -> ScopeMcpFrame,
    ): ScopeMcpRecordingStatus {
        requireEnabled()
        requireCaptureSlot()
        val recording = ScopeMcpRecording(initial, ids, seconds)
        if (recordings.size >= MAX_CAPTURES) {
            val evicted = recordings.remove(recordings.keys.first())
            evicted?.deleteTempFile()
        }
        val started = recording.status
        recordings[started.recordingId] = recording
        activeRecording = recording
        val guardedSnapshot = {
            synchronized(this@EmbeddedMonitorMcpAccess) {
                if (!enabled || recordings[started.recordingId] !== recording) {
                    throw CancellationException("Recording access revoked")
                }
            }
            snapshot()
        }
        val job = recordingScope.launch { recording.record(guardedSnapshot) }
        activeRecordingJob = job
        job.invokeOnCompletion { error ->
            synchronized(this@EmbeddedMonitorMcpAccess) {
                if (activeRecording === recording) {
                    activeRecording = null
                    activeRecordingJob = null
                }
            }
            if (error != null) {
                if (error !is CancellationException) LOG.warn("Background scope recording failed", error)
                recording.fail("Background recording ended unexpectedly.")
            }
        }
        return started
    }

    @Synchronized
    fun listRecordings(): List<ScopeMcpRecordingOverview> {
        requireEnabled()
        val rows = recordings.values.toList().asReversed().map {
            val status = it.status
            ScopeMcpRecordingOverview(status.recordingId, status.state)
        }
        return triggers.values.toList().asReversed().map {
            val status = it.status
            ScopeMcpRecordingOverview(status.recordingId, status.state)
        } + rows
    }

    @Synchronized
    fun recordingStatus(id: String): Any = if (id.startsWith("trigger-")) trigger(id).status else recording(id).status

    @Synchronized
    fun cancelRecording(id: String): Any = if (id.startsWith("trigger-")) trigger(id).cancel() else recording(id).cancel()

    @Synchronized
    fun armTrigger(
        initial: ScopeMcpFrame, ids: List<String>, request: ScopeMcpTriggerRequest,
        exportCsv: Boolean, snapshot: () -> ScopeMcpFrame,
    ): ScopeMcpTriggerStatus {
        requireEnabled()
        requireCaptureSlot()
        val trigger = ScopeMcpTriggeredCapture(initial, ids, request, exportCsv)
        val started = trigger.status
        if (triggers.size >= MAX_CAPTURES) {
            val evicted = triggers.remove(triggers.keys.first())
            evicted?.deleteTempFile()
        }
        triggers[started.recordingId] = trigger
        activeTrigger = trigger
        val guardedSnapshot = {
            synchronized(this@EmbeddedMonitorMcpAccess) {
                if (!enabled || triggers[started.recordingId] !== trigger) {
                    throw CancellationException("Trigger access revoked")
                }
            }
            snapshot()
        }
        val job = recordingScope.launch {
            trigger.record(guardedSnapshot) { capture ->
                synchronized(this@EmbeddedMonitorMcpAccess) {
                    if (!enabled || triggers[started.recordingId] !== trigger) throw CancellationException("Trigger access revoked")
                    keep(capture)
                }
            }
        }
        activeTriggerJob = job
        job.invokeOnCompletion { error ->
            synchronized(this@EmbeddedMonitorMcpAccess) {
                if (activeTrigger === trigger) {
                    activeTrigger = null
                    activeTriggerJob = null
                }
            }
            if (error != null) {
                if (error !is CancellationException) LOG.warn("Background scope trigger failed", error)
                trigger.fail()
            }
        }
        return started
    }

    private fun trigger(id: String): ScopeMcpTriggeredCapture {
        requireEnabled()
        return requireNotNull(triggers[id]) { "Trigger is unavailable. Use embedded_scope_status to list recent recordings." }
    }

    private fun recording(id: String): ScopeMcpRecording {
        requireEnabled()
        return requireNotNull(recordings[id]) { "Recording is unavailable. Use embedded_scope_status to list recent recordings." }
    }

    suspend fun collectTimedCapture(block: suspend () -> ScopeMcpFrame): ScopeMcpFrame {
        acquireCapture()
        try {
            return block()
        } finally {
            timedCaptureRunning.set(false)
        }
    }

    @Synchronized
    private fun acquireCapture() {
        requireEnabled()
        requireCaptureSlot()
        timedCaptureRunning.set(true)
    }

    private fun requireCaptureSlot() {
        require(!timedCaptureRunning.get() && activeRecording?.active != true && activeTrigger?.active != true) {
            "A timed scope capture is already running in this project."
        }
    }

    private fun clearCaptures() {
        captures.clear()
        captureCsvPaths.values.forEach { runCatching { Files.deleteIfExists(it) } }
        captureCsvPaths.clear()
        activeRecordingJob?.cancel()
        activeRecordingJob = null
        activeRecording?.abortForRevocation()
        activeRecording = null
        recordings.values.forEach { it.deleteTempFile() }
        recordings.clear()
        activeTriggerJob?.cancel()
        activeTriggerJob = null
        activeTrigger?.abortForRevocation()
        activeTrigger = null
        triggers.values.forEach { it.deleteTempFile() }
        triggers.clear()
    }

    @Synchronized
    override fun dispose() {
        enabled = false
        clearCaptures()
        recordingScope.cancel()
    }

    companion object {
        private val LOG = Logger.getInstance(EmbeddedMonitorMcpAccess::class.java)
        private const val ACCESS_PROPERTY = "embedded.monitor.mcp.read.enabled"
        private const val DEFAULT_ENABLED = true
        private const val MAX_CAPTURES = 3

        fun getInstance(project: Project): EmbeddedMonitorMcpAccess = project.service()
    }
}
