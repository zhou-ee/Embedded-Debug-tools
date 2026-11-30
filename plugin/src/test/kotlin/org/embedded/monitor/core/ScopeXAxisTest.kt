package org.embedded.monitor.core

import java.awt.image.BufferedImage
import java.io.StringWriter
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopeXAxisTest {
    private val x = ScopeVariable("position", 0x2000_1000, 4, ValueFormat.U32)
    private val y = ScopeVariable("signal", 0x2000_1004, 4, ValueFormat.F32)
    private val period = 1_000_000L

    @Test
    fun pairsSamplesWithoutInterpolatingMissingCoordinatesAndExportsRawValues() {
        val series = SampleSeries()
        append(series, x, 16_777_216, 1)
        append(series, x, 16_777_217, 2)
        series.appendSample(period * 3, null, x, period, 10)
        append(series, x, 16_777_219, 4)
        val frame = mapOf(x.channelId to series.freeze(), y.channelId to signal(1, 2, 3, 4)).toMutableMap()
        val axis = ScopeXAxis.project(frame, x)
        assertFalse(frame.containsKey(x.channelId))
        val plotted = frame.getValue(y.channelId)
        assertEquals(listOf(period, period * 2, period * 4), plotted.map { it.timestampNanos })
        assertEquals(listOf(0.0, 1.0, 3.0), plotted.map { it.plotX })
        assertTrue(plotted.last().gapBefore)

        val output = StringWriter()
        ScopeCsv.write(output, listOf(y), frame, axis)
        assertEquals("position,signal\n16777216,1.0\n16777217,2.0\n16777219,4.0\n", output.toString())
    }

    @Test
    fun unsignedRolloverUsesBitWidthAndSurvivesBufferEviction() {
        for (format in listOf(ValueFormat.U8, ValueFormat.U16, ValueFormat.U32, ValueFormat.U64)) {
            val counter = x.copy(format = format, size = format.byteSize)
            val series = SampleSeries(chunkSize = 2)
            append(series, counter, -2, 1, capacity = 3)
            append(series, counter, -1, 2, capacity = 3)
            append(series, counter, 0, 3, capacity = 3)
            append(series, counter, 1, 4, capacity = 3)
            val frame = mapOf(counter.channelId to series.freeze(), y.channelId to signal(3, 4)).toMutableMap()
            val axis = ScopeXAxis.project(frame, counter)
            val modulus = BigDecimal.valueOf(2).pow(format.byteSize * 8)
            assertEquals(modulus, axis.origin)
            assertEquals(listOf(0.0, 1.0), frame.getValue(y.channelId).map { it.plotX })
            assertEquals((modulus + BigDecimal.ONE).toPlainString(), axis.valueAt(period * 4))
        }
    }

    @Test
    fun ordinaryDecreasesRetainTheirOriginalCoordinates() {
        for (format in listOf(ValueFormat.U32, ValueFormat.I32, ValueFormat.F64)) {
            val coordinate = x.copy(format = format, size = format.byteSize)
            val series = SampleSeries()
            val (values, middle) = when (format) {
                ValueFormat.U32 -> listOf(12L, 10L, 11L) to "10"
                ValueFormat.I32 -> listOf(2L, -1L, 1L) to "-1"
                else -> listOf(2.5.toBits(), (-1.25).toBits(), 1.0.toBits()) to "-1.25"
            }
            values.forEachIndexed { i, value -> append(series, coordinate, value, i + 1) }
            val frame = mapOf(coordinate.channelId to series.freeze(), y.channelId to signal(1, 2, 3)).toMutableMap()
            val axis = ScopeXAxis.project(frame, coordinate)
            val plotted = frame.getValue(y.channelId)
            assertEquals(listOf(1f, 2f, 3f), plotted.map { it.value })
            assertEquals(middle, axis.valueAt(period * 2))
            assertTrue(plotted[1].plotX < plotted[0].plotX && plotted[1].plotX < plotted[2].plotX)
        }
    }

    @Test
    fun waveformFitsAndRendersAReversingVariableAxis() = SwingUtilities.invokeAndWait {
        val series = SampleSeries()
        append(series, x, 20, 1)
        append(series, x, 10, 2)
        append(series, x, 30, 3)
        val frame = mapOf(x.channelId to series.freeze(), y.channelId to signal(1, 2, 3)).toMutableMap()
        val axis = ScopeXAxis.project(frame, x)
        val waveform = ScopeWaveformPanel()
        val graphics = BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB).createGraphics()
        try {
            waveform.setSize(640, 360)
            waveform.setFrame(frame, listOf(y), axis)
            val (left, right) = waveform.timeRange()
            assertTrue(axis.absolute(left) < BigDecimal.TEN)
            assertTrue(axis.absolute(right) > BigDecimal.valueOf(30))
            waveform.setFollowLatest(false)
            assertEquals(left, waveform.timeRange().first, 1e-9)
            waveform.paint(graphics)
        } finally {
            graphics.dispose()
            waveform.stopRepaintTimer()
        }
    }

    @Test
    fun firmwareRebindBreaksTheCurveWithoutAddingAnUnsignedWrap() {
        val series = SampleSeries()
        append(series, x, -1, 1)
        append(series, x, 0, 2, breakBefore = true)
        val frame = mapOf(x.channelId to series.freeze(), y.channelId to signal(1, 2)).toMutableMap()
        val axis = ScopeXAxis.project(frame, x)
        assertEquals("0", axis.valueAt(period * 2))
        assertTrue(frame.getValue(y.channelId).last().gapBefore)
    }

    @Test
    fun hostTimeCsvPreservesAdjacentNanosecondsAboveTheDoubleIntegerLimit() {
        val timestamp = 9_007_199_254_740_992L
        val output = StringWriter()
        ScopeCsv.write(output, listOf(y), mapOf(y.channelId to listOf(ScopeSample(timestamp, 1f), ScopeSample(timestamp + 1, 2f))))
        assertEquals("time,signal\n9007199.254740992,1.0\n9007199.254740993,2.0\n", output.toString())
    }

    private fun signal(vararg ticks: Int) = ticks.map { ScopeSample(it * period, it.toFloat()) }

    private fun append(series: SampleSeries, variable: ScopeVariable, bits: Long, tick: Int, capacity: Int = 10, breakBefore: Boolean = false) {
        val bytes = ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(bits).array()
        series.appendSample(tick * period, bytes.copyOf(variable.size), variable, period, capacity, breakBefore)
    }
}
