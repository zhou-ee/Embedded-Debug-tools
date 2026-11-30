package org.embedded.monitor.core

import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopeXYSeriesTest {
    @Test
    fun nearestAndRangeMatchFullScanForReversalsDuplicatesAndMissingValues() {
        val random = Random(71)
        val samples = List(1200) { i ->
            ScopeSample(i.toLong(), if (i % 11 == 0) Float.NaN else i.toFloat(),
                plotX = (random.nextInt(-16, 17)).toDouble())
        }
        val series = ScopeXYSeries.index(samples)
        for (x in (-35..35).map { it / 2.0 }) {
            for (tolerance in listOf(0.0, 0.5, 2.0, 100.0)) {
                var distance = tolerance
                var expected: Float? = null
                for (sample in samples) {
                    val dx = abs(sample.plotX - x)
                    if (dx <= distance && sample.value.isFinite()) {
                        expected = sample.value
                        distance = dx
                    }
                }
                assertEquals(expected, series.nearestValue(x, tolerance))
            }
            val window = samples.filter { it.plotX in x..(x + 2) && it.value.isFinite() }
            val expectedRange = if (window.isEmpty()) null else
                window.minOf { it.value.toDouble() } to window.maxOf { it.value.toDouble() }
            assertEquals(expectedRange, series.valueRange(x, x + 2))
        }
        assertNull(series.nearestValue(Double.NaN, 1.0))
    }

    @Test
    fun narrowWindowVisitsOneBlockAndItsSmoothContextInFiftyThousandPoints() {
        val samples = List(50_000) { i -> ScopeSample(i.toLong(), i.toFloat(), plotX = i.toDouble()) }
        val series = ScopeXYSeries.index(samples)
        val ranges = series.visibleRanges(10_010.0, 10_020.0, contextPoints = 2)
        assertEquals(listOf(9_982..10_241), ranges)
        assertEquals(260, ranges.sumOf { it.last - it.first + 1 })
        assertEquals(10_010.0 to 10_020.0, series.valueRange(10_010.0, 10_020.0))
    }

    @Test
    fun clippedAndFullRenderArePixelEquivalentForAllDisplayModes() = SwingUtilities.invokeAndWait {
        val x = ScopeVariable("position", 0x20001000, 4, ValueFormat.I32)
        val y = ScopeVariable("signal", 0x20001004, 4, ValueFormat.F32)
        val coordinates = listOf(
            0, -8, -10, -21, -20, -25, -30, -22, 17, 19, 21, 23,
            24, 28, 30, 31, -20, -23, -24, -28, -36, -35, -26, -24,
            -13, -4, 3, 13, 33, 24, 27, 26, -18, -19, -16, -15,
        )
        val input = coordinates.mapIndexed { i, v ->
            ScopeSample(i.toLong(), v.toFloat(), rawBits = v.toLong())
        }
        val axis = ScopeXAxis.project(mutableMapOf(x.channelId to input), x)
        val samples = coordinates.mapIndexed { i, v ->
            ScopeSample(i.toLong(), if (i == 32) Float.NaN else ((i % 9) - 4).toFloat(),
                gapBefore = i == 16, plotX = v.toDouble())
        }
        val full = ScopeXYSeries(samples, listOf(ScopeXYSeries.Block(samples)))
        val clipped = ScopeXYSeries(samples, samples.chunked(4).map { ScopeXYSeries.Block(it) })
        val ranges = clipped.visibleRanges(-5.0, 5.0, contextPoints = 1)
        assertTrue(ranges.any { 7 in it && 8 in it })
        assertTrue(ranges.none { 15 in it && 16 in it })
        assertTrue(ranges.sumOf { it.last - it.first + 1 } < samples.size)

        val panel = ScopeWaveformPanel()
        val end = ScopeWaveformPanel::class.java.getDeclaredField("viewEndSec").apply { isAccessible = true }
        fun paint(series: ScopeXYSeries, mode: ScopeWaveformPanel.DisplayMode): IntArray {
            panel.setFrame(mapOf(y.channelId to series), listOf(y), axis)
            panel.displayMode = mode
            panel.setYRange(-5.0, 5.0)
            panel.setFollowLatest(false)
            panel.setTimePerDivision(1.0)
            end.setDouble(panel, 5.0)
            val image = BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB)
            val graphics = image.createGraphics()
            try {
                panel.paint(graphics)
            } finally {
                graphics.dispose()
            }
            return image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        }
        try {
            panel.setSize(640, 360)
            for (mode in ScopeWaveformPanel.DisplayMode.entries) {
                assertArrayEquals(mode.name, paint(full, mode), paint(clipped, mode))
            }
        } finally {
            panel.stopRepaintTimer()
        }
    }
}
