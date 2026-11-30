package org.embedded.monitor.core

import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class ScopeMcuTimeTest {
    private val clock = ScopeVariable("ticks", 0x2000_1000, 4, ValueFormat.U32)
    private val period = 1_000_000L

    @Test
    fun adjacentHighIntegersStillProduceDistinctTimesAndInterpolateMissingTicks() {
        val series = SampleSeries()
        append(series, clock, 16_777_216, period)
        append(series, clock, 16_777_217, period * 2)
        series.appendSample(period * 3, null, clock, period, 10)
        append(series, clock, 16_777_219, period * 4)
        assertEquals(series[0].value, series[1].value, 0f)

        val mapped = mapOf(clock.channelId to series.freeze()).toMutableMap()
        ScopeMcuTime.apply(mapped, clock, 1_000)
        assertEquals(listOf(0L, 1000L, 2000L, 3000L), mapped.getValue(clock.channelId).map { it.timestampNanos })
    }

    @Test
    fun rolloverPositionSurvivesEvictionOfThePreviousCounterCycle() {
        val series = SampleSeries(chunkSize = 2)
        append(series, clock, 0xffff_fffe, period, capacity = 3)
        append(series, clock, 0xffff_ffff, period * 2, capacity = 3)
        append(series, clock, 0, period * 3, capacity = 3)
        val beforeEviction = series.freeze()
        append(series, clock, 1, period * 4, capacity = 3)

        val first = mapOf(clock.channelId to beforeEviction).toMutableMap()
        val second = mapOf(clock.channelId to series.freeze()).toMutableMap()
        ScopeMcuTime.apply(first, clock, 1_000)
        ScopeMcuTime.apply(second, clock, 1_000)
        assertEquals(listOf(0L, 1000L, 2000L), first.getValue(clock.channelId).map { it.timestampNanos })
        assertEquals(listOf(2000L, 3000L), second.getValue(clock.channelId).map { it.timestampNanos })
    }

    @Test
    fun explicitFirmwareRebindBridgesTheHostGapInsteadOfInterpretingItAsRollover() {
        val series = SampleSeries()
        val u64 = clock.copy(size = 8, format = ValueFormat.U64)
        append(series, u64, -2, period)
        append(series, u64, -1, period * 2)
        append(series, u64, 0, period * 3, breakBefore = true)
        append(series, u64, 1, period * 4)

        val mapped = mapOf(u64.channelId to series.freeze()).toMutableMap()
        ScopeMcuTime.apply(mapped, u64, 1_000_000_000)
        assertEquals(listOf(0L, 1_000_000_000L, 1_001_000_000L, 2_001_000_000L),
            mapped.getValue(u64.channelId).map { it.timestampNanos })
    }

    @Test
    fun csvPrintsAdjacentNanosecondsExactlyAboveTheDoubleIntegerLimit() {
        val timestamp = 9_007_199_254_740_992L
        val samples = listOf(ScopeSample(timestamp, 1f), ScopeSample(timestamp + 1, 2f))
        val output = StringWriter()
        ScopeCsv.write(output, listOf(clock), mapOf(clock.channelId to samples))
        assertEquals("time,ticks\n9007199.254740992,1.0\n9007199.254740993,2.0\n", output.toString())
    }

    private fun append(
        series: SampleSeries,
        variable: ScopeVariable,
        ticks: Long,
        time: Long,
        capacity: Int = 10,
        breakBefore: Boolean = false,
    ) {
        val bytes = ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(ticks).array()
        series.appendSample(time, bytes.copyOf(variable.size), variable, period, capacity, breakBefore)
    }
}
