package org.embedded.monitor.core

import kotlin.math.roundToLong

internal object ScopeMcuTime {
    fun apply(samples: MutableMap<Long, List<ScopeSample>>, channel: ScopeVariable, unitNanos: Long) {
        require(unitNanos > 0)
        val clock = samples[channel.channelId] ?: return
        val hostTimes = LongArray(clock.size)
        val targetTimes = LongArray(clock.size)
        var count = 0
        var previousFloatTick = 0.0
        var floatOffset = 0.0
        for (sample in clock) {
            val target = if (channel.format.isInteger) {
                if (sample.elapsedTicks < 0) continue
                val limit = (Long.MAX_VALUE - sample.counterGapNanos) / unitNanos
                if (sample.elapsedTicks > limit) Long.MAX_VALUE
                else sample.elapsedTicks * unitNanos + sample.counterGapNanos
            } else {
                if (!sample.value.isFinite()) continue
                val tick = sample.value.toDouble() * unitNanos
                if (count != 0 && tick < previousFloatTick) {
                    floatOffset = targetTimes[count - 1].toDouble() +
                        (sample.timestampNanos - hostTimes[count - 1]).coerceAtLeast(0) - tick
                }
                previousFloatTick = tick
                (tick + floatOffset).toLong()
            }
            hostTimes[count] = sample.timestampNanos
            targetTimes[count] = if (count == 0) target else maxOf(target, targetTimes[count - 1])
            count++
        }
        if (count == 0) return

        for ((id, series) in samples) {
            var index = 0
            samples[id] = series.map { sample ->
                val host = sample.timestampNanos
                while (index + 1 < count && hostTimes[index + 1] <= host) index++
                val elapsed = host - hostTimes[index]
                val target = targetTimes[index]
                val mapped = when {
                    elapsed == 0L -> target
                    elapsed < 0 || index + 1 == count -> addSaturated(target, elapsed)
                    else -> {
                        val hostSpan = hostTimes[index + 1] - hostTimes[index]
                        val next = targetTimes[index + 1]
                        val targetSpan = if (target >= 0 || next < 0) (next - target).toDouble()
                            else next.toDouble() - target.toDouble()
                        addSaturated(target, (targetSpan * (elapsed.toDouble() / hostSpan)).roundToLong())
                    }
                }
                sample.copy(timestampNanos = mapped)
            }
        }
    }

    private fun addSaturated(base: Long, offset: Long): Long = when {
        offset > 0 && base > Long.MAX_VALUE - offset -> Long.MAX_VALUE
        offset < 0 && base < Long.MIN_VALUE - offset -> Long.MIN_VALUE
        else -> base + offset
    }
}
