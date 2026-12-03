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
        val format = channel.format
        val origin = channel.samples.firstOrNull()?.timestampNanos ?: 0
        val wideInteger = format == ValueFormat.I64 || format == ValueFormat.U64
        if (wideInteger) {
            // 64 位整数先按精确整数做首值偏移，再转 Double 计算均值/方差/漂移，避免大基线下的精度灾难性抵消
            val firstSample = channel.samples.firstOrNull { it.rawBits != null }
                ?: return ScopeMcpStatistics(0, null, null, null)
            val refBits = checkNotNull(firstSample.rawBits)
            val baseDouble = numeric(firstSample, format) ?: return ScopeMcpStatistics(0, null, null, null)
            fun exactDelta(bits: Long): Double {
                val above = if (format.isUnsigned) bits.toULong() >= refBits.toULong() else bits >= refBits
                return if (above) (bits.toULong() - refBits.toULong()).toDouble()
                else -(refBits.toULong() - bits.toULong()).toDouble()
            }
            var scale = 0.0
            for (sample in channel.samples) {
                val bits = sample.rawBits ?: continue
                scale = maxOf(scale, abs(exactDelta(bits)))
            }
            val moments = Moments()
            for (sample in channel.samples) {
                val bits = sample.rawBits ?: continue
                val seconds = (sample.timestampNanos - origin) / 1_000_000_000.0
                val delta = exactDelta(bits)
                moments.add(seconds, if (scale == 0.0) 0.0 else delta / scale)
            }
            if (moments.count == 0) return ScopeMcpStatistics(0, null, null, null)
            return ScopeMcpStatistics(
                moments.count,
                baseDouble + moments.meanY.coerceIn(-1.0, 1.0) * scale,
                sqrt((moments.sumYY / moments.count).coerceIn(0.0, 1.0)) * scale,
                if (moments.sumXX > 0) (moments.sumXY / moments.sumXX * scale).takeIf(Double::isFinite) else null,
            )
        }
        val firstValue = channel.samples.firstNotNullOfOrNull { numeric(it, format) }
            ?: return ScopeMcpStatistics(0, null, null, null)
        // 若所有样本相对首值差值均有限，则按首值中心化再缩放，消除高直流偏置下的方差/漂移抵消
        var shiftedScale = 0.0
        var canShift = true
        for (sample in channel.samples) {
            val value = numeric(sample, format) ?: continue
            val delta = value - firstValue
            if (!delta.isFinite()) {
                canShift = false
                break
            }
            shiftedScale = maxOf(shiftedScale, abs(delta))
        }
        val moments = Moments()
        if (canShift) {
            for (sample in channel.samples) {
                val value = numeric(sample, format) ?: continue
                val seconds = (sample.timestampNanos - origin) / 1_000_000_000.0
                val delta = value - firstValue
                moments.add(seconds, if (shiftedScale == 0.0) 0.0 else delta / shiftedScale)
            }
            if (moments.count == 0) return ScopeMcpStatistics(0, null, null, null)
            return ScopeMcpStatistics(
                moments.count,
                firstValue + moments.meanY.coerceIn(-1.0, 1.0) * shiftedScale,
                sqrt((moments.sumYY / moments.count).coerceIn(0.0, 1.0)) * shiftedScale,
                if (moments.sumXX > 0) (moments.sumXY / moments.sumXX * shiftedScale).takeIf(Double::isFinite) else null,
            )
        }
        val scale = channel.samples.maxOfOrNull { abs(numeric(it, format) ?: 0.0) } ?: 0.0
        for (sample in channel.samples) {
            val value = numeric(sample, format) ?: continue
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
        val period = (common.last().timeNs - common.first().timeNs) / (common.size - 1)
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
        // 先收集同步有效点序列并按显式缺口/无效值切分，再基于中位周期与 ±20% 抖动容差切出最长准等间隔段，
        // 兼容常规 SWD/USB 采样抖动（与 ScopeSpectrum 保持一致）同时仍拒绝真实空档或乱序流。
        val synced = ArrayList<SyncedPoint>()
        var i = 0
        var j = 0
        var broke = false
        while (i < a.samples.size && j < b.samples.size) {
            val x = a.samples[i]
            val y = b.samples[j]
            if (x.timestampNanos != y.timestampNanos) {
                if (x.timestampNanos < y.timestampNanos) i++ else j++
                broke = true
                continue
            }
            i++
            j++
            val vx = numeric(x, a.format)
            val vy = numeric(y, b.format)
            if (vx == null || vy == null) {
                broke = true
                continue
            }
            synced.add(SyncedPoint(x.timestampNanos, vx, vy, broke || x.gapBefore || y.gapBefore))
            broke = false
        }
        if (synced.size < MIN_LAG_POINTS) return emptyList()
        val intervals = LongArray(synced.size - 1)
        var intervalCount = 0
        for (k in 1 until synced.size) {
            if (!synced[k].gapBefore) {
                val delta = synced[k].timeNs - synced[k - 1].timeNs
                if (delta > 0) intervals[intervalCount++] = delta
            }
        }
        if (intervalCount == 0) return emptyList()
        intervals.sort(0, intervalCount)
        val medianPeriod = intervals[(intervalCount - 1) / 2]
        val tolerance = maxOf(1L, medianPeriod / 5)

        var best = emptyList<CommonPoint>()
        var segment = ArrayDeque<CommonPoint>()
        var bestLength = 0
        var length = 0
        fun reset() {
            if (length >= bestLength && segment.isNotEmpty()) {
                best = segment.toList()
                bestLength = length
            }
            segment = ArrayDeque()
            length = 0
        }
        for (pt in synced) {
            val delta = segment.lastOrNull()?.let { pt.timeNs - it.timeNs }
            if (pt.gapBefore || (delta != null && (delta <= 0 || abs(delta - medianPeriod) > tolerance))) {
                reset()
            }
            if (segment.size == MAX_LAG_POINTS) segment.removeFirst()
            segment.addLast(CommonPoint(pt.timeNs, pt.x, pt.y))
            length++
        }
        reset()
        return best
    }

    private data class SyncedPoint(val timeNs: Long, val x: Double, val y: Double, val gapBefore: Boolean)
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
