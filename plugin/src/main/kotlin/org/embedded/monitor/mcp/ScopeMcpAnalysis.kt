package org.embedded.monitor.mcp

import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ValueFormat
import kotlin.math.abs
import kotlin.math.sqrt

internal data class ScopeMcpStatistics(
    val finitePoints: Int,
    val mean: Double?,
    val populationStdDev: Double?,
    val driftPerSecond: Double?,
)

internal data class ScopeMcpLag(
    val referenceChannelId: String,
    val delayedChannelId: String,
    val lagNs: Long? = null,
    val correlation: Double? = null,
    val overlappingPoints: Int? = null,
    val searchedLagSamples: Int? = null,
    val fromNs: Long? = null,
    val toNs: Long? = null,
    val unavailableReason: String? = null,
)

internal object ScopeMcpAnalysis {
    fun numeric(sample: ScopeSample, format: ValueFormat): Double? = when (val value = sample.rawBits?.let { ScopeMcpData.value(it, format) }) {
        is Number -> value.toDouble()
        is String -> value.toDouble()
        else -> null
    }

    fun statistics(channel: ScopeMcpChannel): ScopeMcpStatistics {
        val scale = channel.samples.maxOfOrNull { abs(numeric(it, channel.format) ?: 0.0) } ?: 0.0
        val origin = channel.samples.firstOrNull()?.timestampNanos ?: 0
        val moments = Moments()
        for (sample in channel.samples) {
            val value = numeric(sample, channel.format) ?: continue
            val seconds = (sample.timestampNanos - origin) / 1_000_000_000.0
            moments.add(seconds, if (scale == 0.0) 0.0 else value / scale)
        }
        if (moments.count == 0) return ScopeMcpStatistics(0, null, null, null)
        return ScopeMcpStatistics(
            moments.count, (moments.meanY.coerceIn(-1.0, 1.0) * scale),
            sqrt((moments.sumYY / moments.count).coerceIn(0.0, 1.0)) * scale,
            if (moments.sumXX > 0) (moments.sumXY / moments.sumXX * scale).takeIf(Double::isFinite) else null,
        )
    }

    fun preview(channel: ScopeMcpChannel, bounds: ScopeMcpBounds, buckets: Int, nominalPeriodNs: Long? = null): List<ScopeMcpPoint> {
        val samples = channel.samples
        val format = channel.format
        val span = (bounds.toNs - bounds.fromNs).coerceAtLeast(1).toDouble()
        val result = mutableListOf<ScopeMcpPoint>()
        var cursor = 0
        var scannedThrough = -1
        fun bucket(sample: ScopeSample) =
            (((sample.timestampNanos - bounds.fromNs) / span * buckets).toInt()).coerceIn(0, buckets - 1)
        while (cursor < samples.size) {
            val currentBucket = bucket(samples[cursor])
            var lowest = -1
            var highest = -1
            while (cursor < samples.size && bucket(samples[cursor]) == currentBucket) {
                val bits = samples[cursor].rawBits
                if (bits != null && ScopeMcpData.value(bits, format) != null) {
                    if (lowest == -1 || ScopeMcpData.compare(bits, checkNotNull(samples[lowest].rawBits), format) < 0) lowest = cursor
                    if (highest == -1 || ScopeMcpData.compare(bits, checkNotNull(samples[highest].rawBits), format) >= 0) highest = cursor
                }
                cursor++
            }
            if (lowest < 0) continue
            for (index in listOf(minOf(lowest, highest), maxOf(lowest, highest)).distinct()) {
                val sample = samples[index]
                val gap = (scannedThrough + 1..index).any { i ->
                    val next = samples[i]
                    next.gapBefore || numeric(next, format) == null ||
                        i > 0 && scopeMcpHasGap(samples[i - 1].timestampNanos, next.timestampNanos, nominalPeriodNs)
                }
                result += ScopeMcpData.point(sample, format).copy(gapBefore = gap)
                scannedThrough = index
            }
        }
        return result
    }

    /**
     * Estimate a delay on the longest contiguous common regularly sampled segment. Positive lag
     * means the second channel follows the first. Never interpolate missing or disjoint points.
     */
    fun lag(reference: ScopeMcpChannel, delayed: ScopeMcpChannel, maxLagSamples: Int): ScopeMcpLag {
        val result = ScopeMcpLag(reference.id, delayed.id)
        val common = longestCommonSegment(reference, delayed)
        if (common.size < MIN_LAG_POINTS) {
            return result.copy(unavailableReason = "Need at least $MIN_LAG_POINTS contiguous synchronized samples.")
        }
        val period = common[1].timeNs - common[0].timeNs
        val bound = minOf(maxLagSamples, common.size / 4)
        // Each candidate compares the same number of points.
        val xScale = common.maxOf { abs(it.x) }
        val yScale = common.maxOf { abs(it.y) }
        if (xScale == 0.0 || yScale == 0.0) return result.copy(unavailableReason = "A channel has no variation.")
        var best: Pair<Int, Double>? = null
        for (shift in -bound..bound) {
            val moments = Moments()
            for (i in bound until common.size - bound) moments.add(common[i].x / xScale, common[i + shift].y / yScale)
            val denominator = sqrt(moments.sumXX) * sqrt(moments.sumYY)
            if (denominator <= 0.0) continue
            val score = (moments.sumXY / denominator).coerceIn(-1.0, 1.0)
            val previous = best
            if (previous == null || score > previous.second + 1e-12 ||
                abs(score - previous.second) <= 1e-12 && abs(shift) < abs(previous.first)) best = shift to score
        }
        return if (best == null) result.copy(unavailableReason = "A channel has no variation.")
        else result.copy(lagNs = best.first * period, correlation = best.second, searchedLagSamples = bound,
            overlappingPoints = common.size - 2 * bound, fromNs = common.first().timeNs, toNs = common.last().timeNs)
    }

    private fun longestCommonSegment(a: ScopeMcpChannel, b: ScopeMcpChannel): List<CommonPoint> {
        var best = emptyList<CommonPoint>()
        var segment = ArrayDeque<CommonPoint>()
        var bestLength = 0
        var length = 0
        var period = 0L
        fun reset() {
            if (length >= bestLength && segment.isNotEmpty()) {
                best = segment.toList()
                bestLength = length
            }
            segment = ArrayDeque()
            length = 0
            period = 0
        }
        var i = 0
        var j = 0
        while (i < a.samples.size && j < b.samples.size) {
            val x = a.samples[i]
            val y = b.samples[j]
            if (x.timestampNanos != y.timestampNanos) {
                if (x.timestampNanos < y.timestampNanos) i++ else j++
                reset()
                continue
            }
            i++
            j++
            val vx = numeric(x, a.format)
            val vy = numeric(y, b.format)
            if (vx == null || vy == null) {
                reset()
                continue
            }
            val delta = segment.lastOrNull()?.let { x.timestampNanos - it.timeNs }
            if (x.gapBefore || y.gapBefore || delta != null && (delta <= 0 || period > 0 && abs(delta - period) > maxOf(1L, period / 100))) reset()
            if (period == 0L && segment.isNotEmpty()) period = checkNotNull(delta)
            if (segment.size == MAX_LAG_POINTS) segment.removeFirst()
            segment.addLast(CommonPoint(x.timestampNanos, vx, vy))
            length++
        }
        reset()
        return best
    }

    private data class CommonPoint(val timeNs: Long, val x: Double, val y: Double)

    private class Moments {
        var count = 0
            private set
        private var meanX = 0.0
        var meanY = 0.0
            private set
        var sumXX = 0.0
            private set
        var sumYY = 0.0
            private set
        var sumXY = 0.0
            private set

        fun add(x: Double, y: Double) {
            count++
            val dx = x - meanX
            val dy = y - meanY
            meanX += dx / count
            meanY += dy / count
            sumXX += dx * (x - meanX)
            sumYY += dy * (y - meanY)
            sumXY += dx * (y - meanY)
        }
    }

    private const val MIN_LAG_POINTS = 16
    private const val MAX_LAG_POINTS = 4096
}
