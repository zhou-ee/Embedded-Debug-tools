package org.embedded.monitor.mcp

import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class ScopeMcpRecordingStatus(
    val recordingId: String,
    val streamId: String,
    val state: String,
    val captureBounds: ScopeMcpBounds,
    val channelIds: List<String>,
    val coveredThroughNs: Long,
    val rowsWritten: Int = 0,
    val csv: ScopeMcpCsvExport? = null,
    val quality: ScopeMcpQuality? = null,
    val reason: String? = null,
)

internal data class ScopeMcpRecordingOverview(val recordingId: String, val state: String)

/** Runs in the project service's scope. MCP sessions may come and go while the file is written. */
internal class ScopeMcpRecording(initial: ScopeMcpFrame, ids: List<String>, private val seconds: Int) {
    private val start = initial.copy(channels = initial.channels.map { it.copy(samples = emptyList()) })
    private val window = run {
        require(seconds in 1..MAX_SECONDS) { "Background durationSeconds must be between 1 and $MAX_SECONDS." }
        ScopeMcpCaptureWindow(start, ids, seconds)
    }
    @Volatile
    var status = ScopeMcpRecordingStatus("recording-${UUID.randomUUID()}", start.id, "recording",
        window.bounds, ids.toList(), window.coveredThroughNs)
        private set
    val active get() = status.state == "recording" || status.state == "cancelling"
    private val revoked = AtomicBoolean(false)
    @Volatile
    private var tempCsvPath: Path? = null

    @Synchronized
    fun cancel(): ScopeMcpRecordingStatus {
        if (status.state == "recording") status = status.copy(state = "cancelling")
        return status
    }

    @Synchronized
    internal fun abortForRevocation() {
        revoked.set(true)
        if (status.state == "recording" || status.state == "cancelling") {
            status = status.copy(state = "cancelled", csv = null, reason = "MCP access disabled.")
        }
        deleteTempFile()
    }

    internal fun deleteTempFile() {
        val path = tempCsvPath
        tempCsvPath = null
        if (path != null) runCatching { Files.deleteIfExists(path) }
    }

    suspend fun record(snapshot: () -> ScopeMcpFrame) {
        var path: Path? = null
        var keepFile = false
        val quality = ScopeMcpQualityAccumulator(window.channels)
        var last = start
        var interruption: String? = null
        try {
            if (revoked.get()) return
            val file = Files.createTempFile("embedded-scope-recording-", ".csv")
            path = file
            tempCsvPath = file
            val csv = Files.newBufferedWriter(file).use { writer ->
                val output = ScopeMcpCsv.Stream(writer, window.channels)
                try {
                    ScopeMcpCaptureWindow.poll(seconds) {
                        if (revoked.get() || status.state == "cancelling") return@poll true
                        val frame = snapshot()
                        window.consume(frame) { batch ->
                            output.append(batch)
                            writer.flush()
                            quality.append(batch, frame.nominalPeriodNs)
                            last = frame.copy(channels = frame.channels.map { it.copy(samples = emptyList()) })
                        }
                        updateProgress(output.rowCount, window.coveredThroughNs)
                        if (Files.size(file) >= MAX_CSV_BYTES) {
                            interruption = "Recording CSV reached the ${MAX_CSV_BYTES / (1024 * 1024)} MiB disk limit."
                            return@poll true
                        }
                        window.complete
                    }
                } catch (error: IllegalArgumentException) {
                    interruption = error.message ?: "Scope capture interrupted."
                }
                if (revoked.get()) null
                else output.originNs?.let { ScopeMcpCsvExport(file.toAbsolutePath().toString(), output.rowCount, it) }
            }
            if (revoked.get()) {
                keepFile = false
                return
            }
            val report = quality.report(csv?.let { ScopeMcpLossObservation.between(start, last) })
            keepFile = finish(csv, report, interruption)
        } catch (ce: CancellationException) {
            keepFile = false
            throw ce
        } catch (_: IOException) {
            fail("Could not write the recording CSV to the local temporary directory.")
        } finally {
            if (!keepFile || revoked.get()) {
                path?.let { runCatching { Files.deleteIfExists(it) } }
                if (tempCsvPath == path) tempCsvPath = null
            }
        }
    }

    @Synchronized
    private fun updateProgress(rows: Int, throughNs: Long) {
        if (revoked.get()) return
        if (status.coveredThroughNs != throughNs) status = status.copy(rowsWritten = rows, coveredThroughNs = throughNs)
    }

    @Synchronized
    private fun finish(csv: ScopeMcpCsvExport?, quality: ScopeMcpQuality, interruption: String?): Boolean {
        if (revoked.get()) return false
        val (state, reason) = when {
            window.complete && csv != null -> "completed" to null
            status.state == "cancelling" -> "cancelled" to "Recording cancelled."
            interruption != null -> "interrupted" to interruption
            window.complete -> "interrupted" to "The scope timeline reached the end without samples in the requested interval."
            else -> "interrupted" to "The requested scope interval was not reached before the recording timed out."
        }
        status = status.copy(state = state, csv = csv, quality = quality, reason = reason)
        return csv != null
    }

    @Synchronized
    internal fun fail(reason: String) {
        if (revoked.get()) return
        if (status.state == "recording" || status.state == "cancelling") {
            status = status.copy(state = "failed", reason = reason)
        }
    }

    companion object {
        const val MAX_SECONDS = 300
        const val MAX_CSV_BYTES = 128L * 1024 * 1024
    }
}
