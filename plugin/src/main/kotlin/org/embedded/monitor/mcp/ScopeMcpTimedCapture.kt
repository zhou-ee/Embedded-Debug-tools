package org.embedded.monitor.mcp

import org.embedded.monitor.core.ScopeSample

/** Saves the requested interval independently of the oscilloscope's rolling display buffer. */
internal class ScopeMcpTimedCapture(private val initial: ScopeMcpFrame, ids: List<String>, seconds: Int) {
    private val window = run {
        require(seconds in 1..ScopeMcpData.MAX_CAPTURE_SECONDS) {
            "durationSeconds must be between 1 and ${ScopeMcpData.MAX_CAPTURE_SECONDS}."
        }
        ScopeMcpCaptureWindow(initial, ids, seconds)
    }
    private val samples = ids.associateWith { ArrayList<ScopeSample>() }
    private val quality = ScopeMcpQualityAccumulator(window.channels)

    fun append(frame: ScopeMcpFrame): ScopeMcpFrame? {
        window.consume(frame) { batch ->
            for (channel in batch) {
                val target = samples.getValue(channel.id)
                ScopeMcpData.checkCaptureSize(target.size + channel.samples.size)
                target.addAll(channel.samples)
            }
            quality.append(batch, frame.nominalPeriodNs)
        }
        if (!window.complete) return null
        require(samples.values.all { it.isNotEmpty() }) { "No samples for one or more selected channels in the capture." }
        val channels = window.channels.map { it.copy(samples = samples.getValue(it.id)) }
        return ScopeMcpData.freezeCapture(frame, channels, window.bounds)
            .copy(quality = quality.report(ScopeMcpLossObservation.between(initial, frame)))
    }

    companion object {
        suspend fun collect(initial: ScopeMcpFrame, ids: List<String>, seconds: Int, snapshot: () -> ScopeMcpFrame): ScopeMcpFrame {
            val recorder = ScopeMcpTimedCapture(initial, ids, seconds)
            var capture: ScopeMcpFrame? = null
            ScopeMcpCaptureWindow.poll(seconds) {
                capture = recorder.append(snapshot())
                capture != null
            }
            return requireNotNull(capture) {
                "Timed capture did not receive the full duration on all selected channels. Check sampling and retry."
            }
        }
    }
}
