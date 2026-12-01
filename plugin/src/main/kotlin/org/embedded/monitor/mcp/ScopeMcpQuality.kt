package org.embedded.monitor.mcp

import org.embedded.monitor.core.ValueFormat

internal fun scopeMcpHasGap(previousNs: Long, nextNs: Long, nominalPeriodNs: Long?): Boolean =
    nominalPeriodNs != null && nextNs - previousNs > nominalPeriodNs + nominalPeriodNs / 2

internal data class ScopeMcpQuality(
    val channels: List<ScopeMcpChannelQuality>,
    val observedCounterDeltas: ScopeMcpLossObservation?,
)

internal data class ScopeMcpChannelQuality(
    val channelId: String,
    val sampleCount: Int,
    val validSamples: Int,
    val missingValues: Int,
    val nonFiniteValues: Int,
    val firstNs: Long?,
    val lastNs: Long?,
    val observedRateHz: Double?,
    val maxIntervalNs: Long?,
    val gapCount: Int,
    val firstGaps: List<ScopeMcpGap>,
)

internal data class ScopeMcpGap(val previousNs: Long, val nextNs: Long)

/** Engine counters cover all scope channels and are observed at poll boundaries. */
internal data class ScopeMcpLossObservation(
    val observedFromNs: Long?,
    val observedThroughNs: Long?,
    val engineMissingChannelSamples: Long?,
    val transportLostSamples: Long?,
    val targetDroppedFrames: Long?,
) {
    companion object {
        fun between(initial: ScopeMcpFrame, last: ScopeMcpFrame): ScopeMcpLossObservation? {
            if (last.id != initial.id) return null
            return ScopeMcpLossObservation(
                initial.channels.mapNotNull { it.latestNs }.maxOrNull(),
                last.channels.mapNotNull { it.latestNs }.maxOrNull(),
                delta(initial.missingChannelSamples, last.missingChannelSamples),
                delta(initial.transportLostSamples, last.transportLostSamples)
                    .takeIf { initial.transportSequenceObserved && last.transportSequenceObserved },
                delta(initial.targetDroppedFrames, last.targetDroppedFrames),
            )
        }

        private fun delta(start: Long?, end: Long?): Long? =
            if (start != null && end != null && end >= start) end - start else null
    }
}

internal class ScopeMcpQualityAccumulator(channels: List<ScopeMcpChannel>) {
    private val stats = channels.associate { it.id to ChannelStats() }

    /** No nominal period is used for historical captures, which may cross rate changes. */
    fun append(channels: List<ScopeMcpChannel>, nominalPeriodNs: Long? = null) {
        for (channel in channels) stats.getValue(channel.id).append(channel, nominalPeriodNs)
    }

    fun report(counters: ScopeMcpLossObservation? = null): ScopeMcpQuality =
        ScopeMcpQuality(stats.map { (id, stat) -> stat.report(id) }, counters)

    private class ChannelStats {
        private var count = 0
        private var missing = 0
        private var nonFinite = 0
        private var gapCount = 0
        private var firstNs: Long? = null
        private var lastNs: Long? = null
        private var maxIntervalNs: Long? = null
        private val gaps = ArrayList<ScopeMcpGap>()

        fun append(channel: ScopeMcpChannel, nominalPeriodNs: Long?) {
            for (sample in channel.samples) {
                val time = sample.timestampNanos
                val previous = lastNs
                if (firstNs == null) firstNs = time
                if (previous != null) {
                    val interval = time - previous
                    maxIntervalNs = maxOf(maxIntervalNs ?: 0L, interval)
                    if (sample.gapBefore || scopeMcpHasGap(previous, time, nominalPeriodNs)) {
                        gapCount++
                        if (gaps.size < 16) gaps.add(ScopeMcpGap(previous, time))
                    }
                }
                lastNs = time
                count++
                val bits = sample.rawBits
                when {
                    bits == null -> missing++
                    channel.format == ValueFormat.F32 && !Float.fromBits(bits.toInt()).isFinite() -> nonFinite++
                    channel.format == ValueFormat.F64 && !Double.fromBits(bits).isFinite() -> nonFinite++
                }
            }
        }

        fun report(id: String): ScopeMcpChannelQuality {
            val span = (lastNs ?: 0L) - (firstNs ?: 0L)
            val rate = if (span > 0L) (count - 1) * 1e9 / span else null
            return ScopeMcpChannelQuality(id, count, count - missing - nonFinite, missing, nonFinite,
                firstNs, lastNs, rate, maxIntervalNs, gapCount, gaps.toList())
        }
    }
}
