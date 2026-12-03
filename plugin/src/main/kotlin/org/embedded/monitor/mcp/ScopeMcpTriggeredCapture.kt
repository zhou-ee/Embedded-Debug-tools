package org.embedded.monitor.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ScopeSamples
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class ScopeMcpTriggerStatus(
    val recordingId: String,
    val streamId: String,
    val state: String,
    val trigger: ScopeMcpTriggerRequest,
    val crossing: ScopeMcpCrossing? = null,
    val captureId: String? = null,
    val captureBounds: ScopeMcpBounds? = null,
    val csv: ScopeMcpCsvExport? = null,
    val csvError: String? = null,
    val interruption: String? = null,
)

internal class ScopeMcpTriggeredCapture(
    initial: ScopeMcpFrame,
    private val ids: List<String>,
    private val request: ScopeMcpTriggerRequest,
    private val exportCsv: Boolean,
) {
    private val streamId = initial.id
    private val context = initial.context
    private val channels = ScopeMcpData.selectChannels(initial, ids).map { it.copy(samples = emptyList()) }
    private val triggerChannel = requireNotNull(channels.firstOrNull { it.id == request.channelId }) {
        "The trigger channel must be in channelIds."
    }
    private val cancelled = AtomicBoolean()
    private val revoked = AtomicBoolean()
    private var previous = initial.channels.first { it.id == request.channelId }.samples.lastOrNull()
    private var inspectedThrough = requireNotNull(previous?.timestampNanos) { "The trigger channel needs at least one retained sample." }
    private val retained = channels.associate { it.id to mutableListOf<ScopeSample>() }
    private val quality = ScopeMcpQualityAccumulator(channels)
    private var captureFromNs = 0L
    private var captureThroughNs = 0L
    // 保留通道元信息（含 latestNs），仅丢弃 samples 列表，确保 ScopeMcpLossObservation 计算有效观测起止时间
    private var crossingFrame = initial.copy(channels = initial.channels.map { it.copy(samples = emptyList()) })
    private var latestFrame = crossingFrame
    private val recordingId = "trigger-${UUID.randomUUID()}"
    @Volatile
    private var tempCsvPath: Path? = null

    @Volatile
    var status = ScopeMcpTriggerStatus(recordingId, initial.id, "armed", request)
        private set
    val active get() = status.state == "armed" || status.state == "triggered" || status.state == "cancelling"

    init {
        require(request.threshold.isFinite() && request.beforeMs in 0..15_000 && request.afterMs in 0..15_000 &&
            request.waitSeconds in 1..300) {
            "Use a finite threshold, beforeMs/afterMs between 0 and 15000 and waitSeconds between 1 and 300."
        }
        requireSampling(initial)
        require(channels.all { it.latestNs != null }) { "Wait for samples on all selected channels before arming." }
    }

    @Synchronized
    fun cancel(): ScopeMcpTriggerStatus {
        cancelled.set(true)
        if (status.state == "armed" || status.state == "triggered") {
            status = status.copy(state = "cancelling")
        }
        return status
    }

    @Synchronized
    internal fun abortForRevocation() {
        revoked.set(true)
        cancelled.set(true)
        if (active) {
            status = status.copy(state = "cancelled", csv = null, interruption = "MCP access disabled.")
        }
        deleteTempFile()
    }

    internal fun deleteTempFile() {
        val path = tempCsvPath
        tempCsvPath = null
        if (path != null) runCatching { Files.deleteIfExists(path) }
    }

    suspend fun record(snapshot: () -> ScopeMcpFrame, publish: (ScopeMcpFrame) -> Unit) {
        var interruption: String? = null
        var timedOut = false
        try {
            val detected = withTimeoutOrNull(request.waitSeconds * 1000L) {
                while (!cancelled.get() && !revoked.get() && status.crossing == null) {
                    inspect(snapshot())
                    if (status.crossing == null) delay(POLL_MS)
                }
                status.crossing != null
            }
            if (detected == null) timedOut = true
            val crossing = status.crossing
            if (crossing != null && !cancelled.get() && !revoked.get() && captureThroughNs < crossing.requestedBounds.toNs) {
                val ended = withTimeoutOrNull(request.afterMs + 5000L) {
                    while (!cancelled.get() && !revoked.get() && captureThroughNs < crossing.requestedBounds.toNs) {
                        delay(POLL_MS)
                        collectTail(snapshot(), crossing)
                    }
                    true
                }
                if (ended == null) interruption = "The post-trigger samples did not reach the requested end."
            }
        } catch (ce: CancellationException) {
            retained.values.forEach { it.clear() }
            throw ce
        } catch (error: IllegalArgumentException) {
            interruption = error.message ?: "Scope trigger was interrupted."
        }
        if (revoked.get()) {
            retained.values.forEach { it.clear() }
            return
        }
        val current = status
        val crossing = current.crossing
        if (crossing == null) {
            finishWithoutCrossing(timedOut, interruption)
            return
        }
        val bounds = ScopeMcpBounds(captureFromNs, captureThroughNs)
        val captured = ScopeMcpData.freezeCapture(latestFrame,
            channels.map { it.copy(samples = retained.getValue(it.id)) }, bounds).copy(
            crossing = crossing, triggerRequest = request,
            quality = quality.report(ScopeMcpLossObservation.between(crossingFrame, latestFrame)),
        )
        retained.values.forEach { it.clear() }
        publish(captured)
        if (revoked.get()) return
        var csvError: String? = null
        val csv = if (exportCsv && !revoked.get()) try {
            ScopeMcpCsv.export(captured).also { tempCsvPath = Path.of(it.path) }
        } catch (_: IOException) {
            csvError = "Could not write the trigger CSV to the local temporary directory."
            null
        } else null
        if (!finishWithCrossing(captured.id, bounds, crossing, csv, csvError, interruption)) {
            csv?.let { runCatching { Files.deleteIfExists(Path.of(it.path)) } }
            tempCsvPath = null
        }
    }

    @Synchronized
    private fun finishWithoutCrossing(timedOut: Boolean, interruption: String?) {
        if (revoked.get()) return
        status = status.copy(
            state = if (cancelled.get()) "cancelled" else if (timedOut) "timed_out" else "failed",
            interruption = interruption,
        )
    }

    @Synchronized
    private fun finishWithCrossing(
        captureId: String,
        bounds: ScopeMcpBounds,
        crossing: ScopeMcpCrossing,
        csv: ScopeMcpCsvExport?,
        csvError: String?,
        interruption: String?,
    ): Boolean {
        if (revoked.get()) return false
        status = status.copy(
            state = if (captureThroughNs == crossing.requestedBounds.toNs && !crossing.preTriggerClipped) "completed" else "partial",
            captureId = captureId,
            captureBounds = bounds,
            csv = csv,
            csvError = csvError,
            interruption = interruption ?: when {
                cancelled.get() && captureThroughNs < crossing.requestedBounds.toNs -> "Trigger recording cancelled after crossing."
                crossing.preTriggerClipped -> "Part of the requested pre-trigger interval was not retained."
                else -> null
            },
        )
        return true
    }

    @Synchronized
    fun fail() {
        if (revoked.get()) return
        if (active) status = status.copy(state = "failed", interruption = "Background trigger ended unexpectedly.")
    }

    private fun inspect(frame: ScopeMcpFrame) {
        requireSampling(frame)
        val live = ScopeMcpData.selectChannels(frame, ids)
        val channel = live.first { it.id == triggerChannel.id }
        require(channel.evictedThroughNs?.let { it > inspectedThrough } != true) {
            "The scope buffer rolled past an unread trigger sample."
        }
        if (inspectedThrough == Long.MAX_VALUE) return
        val commonThrough = live.minOf { it.latestNs ?: Long.MIN_VALUE }
        val unread = ScopeSamples.firstAtOrAfter(channel.samples, inspectedThrough + 1)
        for (i in unread until channel.samples.size) {
            val next = channel.samples[i]
            if (next.timestampNanos > commonThrough) break
            val prior = previous
            previous = next
            inspectedThrough = next.timestampNanos
            if (prior == null || next.gapBefore || scopeMcpHasGap(prior.timestampNanos, next.timestampNanos, frame.nominalPeriodNs)) continue
            val a = ScopeMcpAnalysis.numeric(prior, channel.format) ?: continue
            val b = ScopeMcpAnalysis.numeric(next, channel.format) ?: continue
            val rising = a < request.threshold && b >= request.threshold
            val falling = a > request.threshold && b <= request.threshold
            if (rising && request.edge != ScopeMcpTriggerEdge.FALLING || falling && request.edge != ScopeMcpTriggerEdge.RISING) {
                startCapture(frame, live, prior, next, if (rising) ScopeMcpTriggerEdge.RISING else ScopeMcpTriggerEdge.FALLING)
                return
            }
        }
    }

    private fun startCapture(
        frame: ScopeMcpFrame, live: List<ScopeMcpChannel>, prior: ScopeSample, next: ScopeSample, edge: ScopeMcpTriggerEdge,
    ) {
        val timestamp = next.timestampNanos
        val after = request.afterMs * NS_PER_MS
        require(timestamp <= Long.MAX_VALUE - after) { "The trigger window exceeds the scope timeline." }
        val requested = ScopeMcpBounds(timestamp - request.beforeMs * NS_PER_MS, timestamp + after)
        val oldest = maxOf(frame.epochStartNs ?: 0L,
            live.mapNotNull { it.evictedThroughNs?.let { through -> through + 1 } }.maxOrNull() ?: 0L)
        captureFromNs = maxOf(requested.fromNs, oldest).coerceAtMost(timestamp)
        append(frame, live, captureFromNs, timestamp)
        val crossing = ScopeMcpCrossing(streamId, triggerChannel.id, request.threshold, edge,
            ScopeMcpData.point(prior, triggerChannel.format), ScopeMcpData.point(next, triggerChannel.format), requested,
            requested.fromNs < oldest)
        crossingFrame = latestFrame
        status = status.copy(state = "triggered", crossing = crossing)
        if (timestamp < requested.toNs) collectTail(frame, crossing)
    }

    private fun collectTail(frame: ScopeMcpFrame, crossing: ScopeMcpCrossing) {
        requireSampling(frame)
        val live = ScopeMcpData.selectChannels(frame, ids)
        require(live.none { it.evictedThroughNs?.let { through -> through > captureThroughNs } == true }) {
            "The scope buffer rolled past unread post-trigger samples."
        }
        val end = minOf(crossing.requestedBounds.toNs, live.minOf { it.latestNs ?: Long.MIN_VALUE })
        if (end > captureThroughNs) append(frame, live, captureThroughNs + 1, end)
        require(captureThroughNs == crossing.requestedBounds.toNs || frame.state != "halted" || frame.debugPause == null) {
            "The CLion debugger paused before the requested post-trigger window ended."
        }
    }

    private fun append(frame: ScopeMcpFrame, live: List<ScopeMcpChannel>, from: Long, to: Long) {
        val range = ScopeMcpRange(from, to)
        val batch = live.map { channel -> channel.copy(samples = range.select(channel.samples, from, to)) }
        batch.forEach { ScopeMcpData.checkCaptureSize(retained.getValue(it.id).size + it.samples.size) }
        batch.forEach { retained.getValue(it.id).addAll(it.samples) }
        quality.append(batch, frame.nominalPeriodNs)
        captureThroughNs = to
        latestFrame = frame.copy(channels = frame.channels.map { it.copy(samples = emptyList()) })
    }

    private fun requireSampling(frame: ScopeMcpFrame) {
        require(frame.id == streamId) { "The scope stream changed after the trigger was armed." }
        require(frame.context == context) { "The project, firmware or debugger session changed after the trigger was armed." }
        require((frame.state == "running" || frame.state == "halted") && !frame.paused) {
            "Scope sampling is paused or disconnected."
        }
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
        const val POLL_MS = 100L
    }
}
