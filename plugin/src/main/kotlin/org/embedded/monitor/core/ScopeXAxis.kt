package org.embedded.monitor.core

import java.math.BigDecimal
import java.math.BigInteger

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

    companion object {
        fun project(samples: MutableMap<Long, List<ScopeSample>>, channel: ScopeVariable): ScopeXAxis {
            val source = samples.remove(channel.channelId).orEmpty()
            val coordinates = DoubleArray(source.size) { Double.NaN }
            var origin: BigDecimal? = null
            var min = 0.0
            var max = 0.0
            for (i in source.indices) {
                val value = source[i].rawValue(channel.format) ?: continue
                val base = origin ?: value.also { origin = it }
                val x = (value - base).toDouble()
                if (!x.isFinite()) continue
                coordinates[i] = x
                min = minOf(min, x)
                max = maxOf(max, x)
            }

            samples.replaceAll { _, series ->
                var index = 0
                var missingX = false
                buildList {
                    for (sample in series) {
                        while (index < source.size && source[index].timestampNanos < sample.timestampNanos) index++
                        val xSample = source.getOrNull(index)
                        if (xSample == null || xSample.timestampNanos != sample.timestampNanos || !coordinates[index].isFinite()) {
                            missingX = true
                            continue
                        }
                        add(sample.copy(plotX = coordinates[index], gapBefore = sample.gapBefore || xSample.gapBefore || missingX))
                        missingX = false
                    }
                }
            }
            return ScopeXAxis(channel, source, origin ?: BigDecimal.ZERO, min, max)
        }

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
