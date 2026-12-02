package org.embedded.monitor.scope

import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.mcp.ScopeMcpBounds
import org.embedded.monitor.mcp.ScopeMcpChannel
import org.embedded.monitor.mcp.ScopeMcpCsv
import org.embedded.monitor.mcp.ScopeMcpFrame
import org.embedded.monitor.mcp.ScopeSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter

class ScopeRangeExportTest {
    @Test
    fun exportsAllVisibleChannelsWithInclusiveBoundsAndRawValues() {
        val points = listOf(ScopeSample(10, Float.NaN, false, -2L),
            ScopeSample(20, Float.NaN, true, -1L), ScopeSample(30, Float.NaN, false, null))
        val channels = (1..10).map {
            ScopeMcpChannel("$it", "ch$it", ValueFormat.U64, false, true, 10, 30, points)
        }
        val live = ScopeMcpFrame("live", "running", false, "swd", 1000.0, 0, 0, 0, channels)
        val selection = ScopeSelection("live", ScopeMcpBounds(20, 30))
        val selected = rangeExportChannels(live, selection, clipToRetained = false)
        assertEquals(10, selected.size)
        assertTrue(selected.all { it.samples.map(ScopeSample::timestampNanos) == listOf(20L, 30L) })
        val csv = StringWriter()
        assertEquals(2 to 20L, ScopeMcpCsv.write(csv, selected))
        assertTrue(csv.toString().lines()[1].startsWith("20,0,18446744073709551615,"))
        val viewport = selection.copy(bounds = ScopeMcpBounds(0, 100))
        assertEquals(points, rangeExportChannels(live, viewport, clipToRetained = true).first().samples)
        assertThrows(IllegalArgumentException::class.java) { rangeExportChannels(live, viewport, clipToRetained = false) }
        assertThrows(IllegalArgumentException::class.java) {
            rangeExportChannels(live.copy(id = "new"), selection, clipToRetained = false)
        }
    }
}
