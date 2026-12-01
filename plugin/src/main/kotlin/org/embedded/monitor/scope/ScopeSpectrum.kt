package org.embedded.monitor.scope

import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.mcp.ScopeMcpAnalysis
import org.embedded.monitor.mcp.ScopeMcpChannel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal enum class SpectrumWindow(private val label: String) {
    HANN("Hann 窗"), RECTANGULAR("矩形窗");

    override fun toString() = label
}

internal data class ScopeSpectrum(
    val fromNs: Long,
    val toNs: Long,
    val sampleRateHz: Double,
    val sampleCount: Int,
    val resampled: Boolean,
    val amplitudes: DoubleArray,
) {
    val binWidthHz get() = sampleRateHz / sampleCount

    fun peaks(): List<Int> {
        val limit = (1..amplitudes.lastIndex).maxOf { amplitudes[it] } * 1e-10
        return (1..amplitudes.lastIndex).filter { index ->
            val value = amplitudes[index]
            value > limit && (index == 1 || value >= amplitudes[index - 1]) &&
                (index == amplitudes.lastIndex || value > amplitudes[index + 1])
        }.sortedByDescending { amplitudes[it] }.take(5)
    }

    companion object {
        val sizes = listOf(32, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384)

        fun analyze(channel: ScopeMcpChannel, size: Int?, window: SpectrumWindow, removeDc: Boolean): ScopeSpectrum? {
            require(size == null || size in sizes)
            val samples = channel.samples
            if (samples.size < (size ?: sizes.first())) return null
            val values = DoubleArray(samples.size) { ScopeMcpAnalysis.numeric(samples[it], channel.format) ?: Double.NaN }
            val intervals = LongArray(samples.size - 1)
            var count = 0
            for (index in 1 until samples.size) {
                val period = samples[index].timestampNanos - samples[index - 1].timestampNanos
                if (period > 0 && !samples[index].gapBefore && values[index].isFinite() && values[index - 1].isFinite()) {
                    intervals[count++] = period
                }
            }
            if (count == 0) return null
            intervals.sort(0, count)
            val medianPeriod = intervals[(count - 1) / 2]
            val tolerance = maxOf(1L, medianPeriod / 5)
            val longest = longestRun(channel, values, medianPeriod, tolerance, size)
            val points = size ?: sizes.lastOrNull { it <= longest.count() } ?: return null
            if (longest.count() < points) return null

            val end = longest.last
            val start = end - points + 1
            val from = samples[start].timestampNanos
            val to = samples[end].timestampNanos
            val period = (to - from).toDouble() / (points - 1)
            val resample = (start..end).any { index ->
                abs((samples[index].timestampNanos - from) - (index - start) * period) > maxOf(1.0, period / 1000)
            }

            // Subtract an exact integer reference before conversion to preserve small changes in 64-bit samples.
            val wideInteger = channel.format == ValueFormat.I64 || channel.format == ValueFormat.U64
            val reference = if (wideInteger) checkNotNull(samples[start].rawBits) else 0L
            val offset = if (wideInteger) values[start] else 0.0
            if (wideInteger) for (index in start..end) {
                val bits = checkNotNull(samples[index].rawBits)
                val above = if (channel.format.isUnsigned) bits.toULong() >= reference.toULong() else bits >= reference
                values[index] = if (above) (bits.toULong() - reference.toULong()).toDouble()
                else -(reference.toULong() - bits.toULong()).toDouble()
            }
            val scale = (start..end).maxOf { abs(values[it]) }.takeIf { it > 0 } ?: 1.0
            val real = DoubleArray(points)
            var next = start + 1
            for (index in 0 until points) {
                real[index] = if (!resample) values[start + index] / scale else {
                    val time = index * period
                    while (next < end && samples[next].timestampNanos - from < time) next++
                    val previous = samples[next - 1].timestampNanos - from
                    val span = samples[next].timestampNanos - from - previous
                    val weight = ((time - previous) / span).coerceIn(0.0, 1.0)
                    (values[next - 1] / scale) * (1 - weight) + (values[next] / scale) * weight
                }
            }
            val mean = real.average()
            var gain = 0.0
            for (index in real.indices) {
                val weight = if (window == SpectrumWindow.HANN) 0.5 - 0.5 * cos(2 * PI * index / points) else 1.0
                gain += weight
                real[index] = (real[index] - mean) * weight
            }
            val imaginary = DoubleArray(points)
            transform(real, imaginary)
            val amplitudes = DoubleArray(points / 2 + 1) { index ->
                when (index) {
                    0 -> if (removeDc) 0.0 else abs(offset + mean * scale)
                    points / 2 -> (hypot(real[index], imaginary[index]) / gain) * scale
                    else -> (2 * hypot(real[index], imaginary[index]) / gain) * scale
                }
            }
            require(amplitudes.all(Double::isFinite)) { "频谱幅值超出了可表示的范围。" }
            return ScopeSpectrum(from, to, 1e9 / period, points, resample, amplitudes)
        }

        private fun longestRun(channel: ScopeMcpChannel, values: DoubleArray, period: Long, tolerance: Long, size: Int?): IntRange {
            val samples = channel.samples
            var best = IntRange.EMPTY
            var start = 0
            fun finish(end: Int) {
                val length = end - start
                if (length > 0 && (if (size == null) length >= best.count() else length >= size)) best = start until end
            }
            for (index in samples.indices) {
                if (!values[index].isFinite()) {
                    finish(index)
                    start = index + 1
                } else if (index > start) {
                    val delta = samples[index].timestampNanos - samples[index - 1].timestampNanos
                    if (samples[index].gapBefore || delta <= 0 || abs(delta - period) > tolerance) {
                        finish(index)
                        start = index
                    }
                }
            }
            finish(samples.size)
            return best
        }

        private fun transform(real: DoubleArray, imaginary: DoubleArray) {
            val size = real.size
            val shift = Integer.numberOfLeadingZeros(size) + 1
            for (index in real.indices) {
                val target = Integer.reverse(index) ushr shift
                if (index < target) {
                    val value = real[index]
                    real[index] = real[target]
                    real[target] = value
                }
            }
            var length = 2
            while (length <= size) {
                val half = length / 2
                for (index in 0 until half) {
                    val angle = -2 * PI * index / length
                    val x = cos(angle)
                    val y = sin(angle)
                    for (left in index until size step length) {
                        val right = left + half
                        val re = x * real[right] - y * imaginary[right]
                        val im = x * imaginary[right] + y * real[right]
                        real[right] = real[left] - re
                        imaginary[right] = imaginary[left] - im
                        real[left] += re
                        imaginary[left] += im
                    }
                }
                length *= 2
            }
        }
    }
}
