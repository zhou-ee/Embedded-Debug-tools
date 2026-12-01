package org.embedded.monitor.mcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Shared cursor for timed captures. The slowest channel determines which rows can be finalized. */
internal class ScopeMcpCaptureWindow(initial: ScopeMcpFrame, private val ids: List<String>, seconds: Int) {
    private val streamId = initial.id
    private val context = initial.context
    val channels = ScopeMcpData.selectChannels(initial, ids).map { it.copy(samples = emptyList()) }
    val bounds: ScopeMcpBounds
    var coveredThroughNs: Long
        private set
    val complete get() = coveredThroughNs == bounds.toNs

    init {
        requireSampling(initial)
        val latest = channels.map { it.latestNs }
        require(latest.none { it == null }) { "Start scope sampling and wait for data on all selected channels." }
        coveredThroughNs = latest.filterNotNull().max()
        val durationNs = seconds * 1_000_000_000L
        require(coveredThroughNs in 0..(Long.MAX_VALUE - durationNs)) {
            "The scope timeline cannot represent this capture interval."
        }
        bounds = ScopeMcpBounds(coveredThroughNs + 1, coveredThroughNs + durationNs)
    }

    fun consume(frame: ScopeMcpFrame, append: (List<ScopeMcpChannel>) -> Unit) {
        require(frame.id == streamId) { "The scope stream changed during capture. Restart with the current stream ID." }
        require(frame.context == context) { "The project, firmware or debugger session changed during capture." }
        requireSampling(frame)
        if (complete) return
        val selected = ScopeMcpData.selectChannels(frame, ids)
        val end = minOf(bounds.toNs, selected.minOf { it.latestNs ?: Long.MIN_VALUE })
        // Detect an overrun even if a stalled channel is holding back the watermark.
        require(selected.none { channel -> channel.evictedThroughNs?.let { it > coveredThroughNs } == true }) {
            "The scope buffer rolled past unread samples. Restart the capture."
        }
        if (end <= coveredThroughNs) return
        val range = ScopeMcpRange(coveredThroughNs + 1, end)
        append(selected.map { channel ->
            channel.copy(samples = range.select(channel.samples, coveredThroughNs + 1, end))
        })
        coveredThroughNs = end
    }

    private fun requireSampling(frame: ScopeMcpFrame) {
        require((frame.state == "running" || frame.state == "halted") && !frame.paused) {
            "Scope sampling is paused or disconnected. Start or resume sampling before capturing."
        }
    }

    companion object {
        private const val POLL_MS = 200L
        private const val EXTRA_WAIT_MS = 5_000L

        suspend fun poll(seconds: Int, step: () -> Boolean) {
            withTimeoutOrNull(seconds * 1_000L + EXTRA_WAIT_MS) {
                while (!step()) delay(POLL_MS)
            }
        }
    }
}
