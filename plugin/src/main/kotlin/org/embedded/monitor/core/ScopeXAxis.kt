package org.embedded.monitor.core

import java.math.BigDecimal
import java.math.BigInteger
import kotlin.math.abs

/** A variable's original values, aligned to other channels by acquisition timestamp. */
internal class ScopeXAxis private constructor(
    val channel: ScopeVariable,
    private val source: List<ScopeSample>,
    val origin: BigDecimal,
    val min: Double,
    val max: Double,
) {
    fun absolute(x: Double): BigDecimal = origin + BigDecimal.valueOf(x)

    fun valueAt(timestampNanos: Long): String? {
        val index = source.binarySearchBy(timestampNanos) { it.timestampNanos }
        return if (index >= 0) source[index].rawValue(channel.format)?.stripTrailingZeros()?.toPlainString() else null
    }

    /** One worker owns this cache. Returned frames contain only immutable sample views. */
    internal class Projector(private val indexCurves: Boolean = true) {
        private class ChannelProjection(val points: SampleSeries = SampleSeries()) {
            var processed: ScopeSample? = null
            var missingX = false

            fun resumeAt(source: List<ScopeSample>): Int {
                val previous = processed ?: return 0
                val index = ScopeSamples.firstAtOrAfter(source, previous.timestampNanos)
                return if (source.getOrNull(index) === previous) index + 1 else -1
            }

            fun retainedFrom(timestampNanos: Long): List<ScopeSample> {
                points.dropFrozenBefore(timestampNanos)
                val frozen = points.freeze()
                val start = ScopeSamples.firstAtOrAfter(frozen, timestampNanos)
                return if (start == 0) frozen else frozen.subList(start, frozen.size)
            }
        }

        private var key: Pair<Long, ValueFormat>? = null
        private var origin: BigDecimal? = null
        private var originTime = Long.MAX_VALUE
        private var coordinates = ChannelProjection()
        private val curves = mutableMapOf<Long, ChannelProjection>()
        private val minima = ArrayDeque<ScopeSample>()
        private val maxima = ArrayDeque<ScopeSample>()

        private fun newCurve(): ChannelProjection = if (indexCurves) {
            ChannelProjection(SampleSeries(ScopeXYSeries.BLOCK_SIZE))
        } else ChannelProjection()

        fun clear() {
            key = null
            origin = null
            originTime = Long.MAX_VALUE
            coordinates = ChannelProjection()
            curves.clear()
            minima.clear()
            maxima.clear()
        }

        fun project(samples: MutableMap<Long, List<ScopeSample>>, channel: ScopeVariable): ScopeXAxis {
            val source = samples.remove(channel.channelId).orEmpty()
            val selected = channel.channelId to channel.format
            var start = coordinates.resumeAt(source)
            if (key != selected || start < 0) {
                clear()
                key = selected
                start = 0
            }

            val firstTime = source.firstOrNull()?.timestampNanos ?: Long.MAX_VALUE
            while (minima.firstOrNull()?.let { it.timestampNanos < firstTime } == true) minima.removeFirst()
            while (maxima.firstOrNull()?.let { it.timestampNanos < firstTime } == true) maxima.removeFirst()
            for (i in start until source.size) {
                val sample = source[i]
                val value = sample.rawValue(channel.format) ?: continue
                val base = origin ?: value.also {
                    origin = it
                    originTime = sample.timestampNanos
                }
                val x = (value - base).toDouble()
                if (!x.isFinite()) continue
                val point = sample.copy(plotX = x)
                coordinates.points.append(point, Int.MAX_VALUE)
                while (minima.lastOrNull()?.let { it.plotX >= x } == true) minima.removeLast()
                while (maxima.lastOrNull()?.let { it.plotX <= x } == true) maxima.removeLast()
                minima.addLast(point)
                maxima.addLast(point)
            }
            coordinates.processed = source.lastOrNull()
            val retained = coordinates.retainedFrom(firstTime)
            val min = minima.firstOrNull()?.plotX ?: 0.0
            val max = maxima.firstOrNull()?.plotX ?: 0.0
            // Keep the viewport origin stable on ordinary eviction. Rebase if an expired
            // origin would collapse distinguishable values in the retained window.
            val resolution = if (channel.format.isInteger) 1.0 else (max - min) * 1e-6
            val magnitude = maxOf(abs(min), abs(max))
            val losesPrecision = magnitude > 0 && Math.ulp(magnitude) > resolution
            if (originTime < firstTime && (retained.isEmpty() || losesPrecision)) {
                clear()
                samples[channel.channelId] = source
                return project(samples, channel)
            }
            val through = source.lastOrNull()?.timestampNanos
            curves.keys.retainAll(samples.keys)
            samples.replaceAll { id, series ->
                var curve = curves.getOrPut(id, ::newCurve)
                var from = curve.resumeAt(series)
                if (from < 0) {
                    curve = newCurve()
                    curves[id] = curve
                    from = 0
                }
                if (through != null) appendCurve(curve, series, from, retained, through)
                val retainFrom = maxOf(firstTime, series.firstOrNull()?.timestampNanos ?: Long.MAX_VALUE)
                if (indexCurves) curve.points.freezeXYFrom(retainFrom) else curve.retainedFrom(retainFrom)
            }
            return ScopeXAxis(channel, source, origin ?: BigDecimal.ZERO, min, max)
        }

        private fun appendCurve(
            curve: ChannelProjection, series: List<ScopeSample>, from: Int,
            xPoints: List<ScopeSample>, through: Long,
        ) {
            val first = series.getOrNull(from) ?: return
            var xIndex = ScopeSamples.firstAtOrAfter(xPoints, first.timestampNanos)
            for (i in from until series.size) {
                val sample = series[i]
                if (sample.timestampNanos > through) break
                curve.processed = sample
                while (xIndex < xPoints.size && xPoints[xIndex].timestampNanos < sample.timestampNanos) xIndex++
                val point = xPoints.getOrNull(xIndex)
                if (point == null || point.timestampNanos != sample.timestampNanos) {
                    curve.missingX = true
                    continue
                }
                curve.points.append(sample.copy(plotX = point.plotX,
                    gapBefore = sample.gapBefore || point.gapBefore || curve.missingX), Int.MAX_VALUE)
                curve.missingX = false
            }
        }
    }

    companion object {
        fun project(samples: MutableMap<Long, List<ScopeSample>>, channel: ScopeVariable): ScopeXAxis =
            Projector(indexCurves = false).project(samples, channel)

        private fun ScopeSample.rawValue(format: ValueFormat): BigDecimal? {
            val bits = rawBits ?: return null
            return when (format) {
                ValueFormat.F32 -> Float.fromBits(bits.toInt()).takeIf(Float::isFinite)?.toString()?.toBigDecimal()
                ValueFormat.F64 -> Double.fromBits(bits).takeIf(Double::isFinite)?.let(BigDecimal::valueOf)
                ValueFormat.I8 -> BigDecimal.valueOf(bits.toByte().toLong())
                ValueFormat.I16 -> BigDecimal.valueOf(bits.toShort().toLong())
                ValueFormat.I32 -> BigDecimal.valueOf(bits.toInt().toLong())
                ValueFormat.I64 -> BigDecimal.valueOf(bits)
                ValueFormat.U8, ValueFormat.U16, ValueFormat.U32, ValueFormat.U64 -> {
                    val value = if (bits >= 0) BigInteger.valueOf(bits)
                        else BigInteger.valueOf(bits and Long.MAX_VALUE).setBit(63)
                    BigDecimal(BigInteger.valueOf(unsignedWraps).shiftLeft(format.byteSize * 8) + value)
                }
            }
        }
    }
}
