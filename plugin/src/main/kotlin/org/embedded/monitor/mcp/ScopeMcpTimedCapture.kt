package org.embedded.monitor.mcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.embedded.monitor.core.ScopeSample

/** Saves the requested interval independently of the oscilloscope's rolling display buffer. */
internal class ScopeMcpTimedCapture(initial: ScopeMcpFrame, private val ids: List<String>, seconds: Int) {
    private val streamId = initial.id
    private val startExclusiveNs: Long
    private val bounds: ScopeMcpBounds
    private val samples: Map<String, MutableList<ScopeSample>>
    private val completedChannels = mutableSetOf<String>()

    init {
        require(seconds in 1..ScopeMcpData.MAX_CAPTURE_SECONDS) {
            "durationSeconds must be between 1 and ${ScopeMcpData.MAX_CAPTURE_SECONDS}."
        }
        requireSampling(initial)
        val channels = ScopeMcpData.selectChannels(initial, ids)
        val latest = channels.map { it.latestNs }
        require(latest.none { it == null }) { "Start scope sampling and wait for data on all selected channels." }
        startExclusiveNs = latest.filterNotNull().max()
        val durationNs = seconds * 1_000_000_000L
        require(startExclusiveNs in 0..(Long.MAX_VALUE - durationNs)) { "The scope timeline cannot represent this capture interval." }
        bounds = ScopeMcpBounds(startExclusiveNs + 1, startExclusiveNs + durationNs)
        samples = ids.associateWith { ArrayList() }
    }

    /** Consume the points only once, and wait for each channel to reach the end before completing. */
    fun append(frame: ScopeMcpFrame): ScopeMcpFrame? {
        require(frame.id == streamId) { "The scope stream changed during capture. Restart with the current stream ID." }
        requireSampling(frame)
        val channels = ScopeMcpData.selectChannels(frame, ids)
        val range = ScopeMcpRange(bounds.fromNs, bounds.toNs)
        for (channel in channels) {
            if (channel.id in completedChannels) continue
            val target = samples.getValue(channel.id)
            val afterNs = target.lastOrNull()?.timestampNanos ?: startExclusiveNs
            require(channel.evictedThroughNs?.let { it > afterNs } != true) {
                "The scope buffer rolled past unread samples on channel ${channel.id}. Restart the capture."
            }
            val batch = range.select(channel.samples, afterNs + 1, bounds.toNs)
            ScopeMcpData.checkCaptureSize(target.size + batch.size)
            target.addAll(batch)
            if (channel.latestNs?.let { it >= bounds.toNs } == true) completedChannels.add(channel.id)
        }
        if (completedChannels.size != channels.size) return null
        require(samples.values.all { it.isNotEmpty() }) { "No samples for one or more selected channels in the capture." }
        return ScopeMcpData.freezeCapture(frame, channels.map { it.copy(samples = samples.getValue(it.id)) }, bounds)
    }

    private fun requireSampling(frame: ScopeMcpFrame) {
        require(frame.state in ACTIVE_STATES && !frame.paused) {
            "Scope sampling is paused or disconnected. Start or resume sampling before capturing."
        }
    }

    companion object {
        private val ACTIVE_STATES = setOf("running", "halted")
        private const val POLL_MS = 200L
        private const val EXTRA_WAIT_MS = 5_000L

        suspend fun collect(initial: ScopeMcpFrame, ids: List<String>, seconds: Int, snapshot: () -> ScopeMcpFrame): ScopeMcpFrame {
            val recorder = ScopeMcpTimedCapture(initial, ids, seconds)
            val capture = withTimeoutOrNull(seconds * 1_000L + EXTRA_WAIT_MS) {
                var done: ScopeMcpFrame? = null
                while (done == null) {
                    delay(POLL_MS)
                    done = recorder.append(snapshot())
                }
                done
            }
            return requireNotNull(capture) {
                "Timed capture did not receive the full duration on all selected channels. Check sampling and retry."
            }
        }
    }
}
