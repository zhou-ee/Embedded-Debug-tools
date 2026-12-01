package org.embedded.monitor.mcp

import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.SampleSeries
import org.embedded.monitor.core.ValueFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter

class ScopeMcpDataTest {
    @Test
    fun `raw pages use a common timestamp and cursor for uneven channels`() {
        val frame = frame(
            channel("1", ValueFormat.I32, sample(1, 10), sample(2, 20), sample(4, 40), sample(5, 50)),
            channel("2", ValueFormat.I32, sample(1, 10), sample(3, 30), sample(5, 50)),
        )
        val ids = listOf("1", "2")
        val first = ScopeMcpData.read(frame, ids, ScopeMcpRange(1, 5), rawLimit = 2)
        assertTrue(first.hasMore)
        assertEquals(2L, first.nextAfterNs)
        assertEquals(listOf(listOf(1L, 2L), listOf(1L)), first.channels.map { ch -> ch.points.orEmpty().map { it.timeNs } })

        val second = ScopeMcpData.read(frame, ids, ScopeMcpRange(null, 5, first.nextAfterNs), rawLimit = 2)
        assertFalse(second.hasMore)
        assertEquals(5L, second.nextAfterNs)
        assertEquals(listOf(listOf(4L, 5L), listOf(3L, 5L)), second.channels.map { ch -> ch.points.orEmpty().map { it.timeNs } })

        val empty = ScopeMcpData.read(frame, ids, ScopeMcpRange(null, null, second.nextAfterNs), rawLimit = null)
        assertEquals(5L, empty.nextAfterNs)
        assertTrue(empty.channels.all { it.summary.points == 0 })
    }

    @Test
    fun `summary preserves exact unsigned extrema and distinguishes nonfinite values from missing data`() {
        val frame = frame(
            channel("1", ValueFormat.U64, sample(1, -2L), sample(2, -1L), sample(3, null, gap = true)),
            channel("2", ValueFormat.F64, sample(1, Double.NaN.toRawBits()), sample(2, Double.MAX_VALUE.toRawBits())),
        )
        val read = ScopeMcpData.read(frame, listOf("1", "2"), ScopeMcpRange(null, null), rawLimit = null)
        val unsigned = read.channels[0].summary
        assertEquals("18446744073709551614", unsigned.min?.value)
        assertEquals("18446744073709551615", unsigned.max?.value)
        assertEquals(2L, unsigned.max?.timeNs)
        assertEquals(1, unsigned.missing)
        assertEquals(1, unsigned.gapsBefore)
        assertNull(read.channels[0].points)

        val float = read.channels[1].summary
        assertEquals(1, float.nonFinite)
        assertEquals(0, float.missing)
        assertEquals(Double.MAX_VALUE, float.max?.value)
    }

    @Test
    fun `capture retains only the requested interval and query reports clipped history`() {
        val points = mutableListOf(sample(90, 1), sample(100, 2), sample(110, 3))
        val source = frame(channel("1", ValueFormat.I32, *points.toTypedArray()).copy(samples = points, evictedThroughNs = 80))
        val ids = listOf("1")
        val capture = ScopeMcpData.capture(source, ids, ScopeMcpRange(91, 110))
        assertThrows(IllegalArgumentException::class.java) {
            ScopeMcpData.capture(source, ids, ScopeMcpRange(91, 111))
        }
        assertEquals(false, ScopeMcpData.read(source, ids, ScopeMcpRange(91, 111), rawLimit = null).requestedEndReached)
        assertTrue(ScopeMcpData.read(source, ids, ScopeMcpRange(null, 100, 5), rawLimit = null).retentionClipped)
        assertFalse(ScopeMcpData.read(source, ids, ScopeMcpRange(null, 100, 80), rawLimit = null).retentionClipped)
        points.clear()

        val read = ScopeMcpData.read(capture, ids, ScopeMcpRange(91, 110), rawLimit = 8)
        assertFalse(read.retentionClipped)
        assertEquals(true, read.requestedEndReached)
        assertEquals(listOf(100L, 110L), read.channels.single().points.orEmpty().map { it.timeNs })
        assertEquals(100L, capture.status().channels.single().oldestNs)
    }

    @Test
    fun `timed capture saves three 1 kHz channels across a rolling display buffer`() {
        val ids = listOf("1", "2", "3")
        val period = 1_000_000L
        val series = ids.associateWith { SampleSeries(chunkSize = 128) }
        fun snapshot() = frame(*series.map { (id, ring) ->
            val points = ring.freeze()
            ScopeMcpChannel(id, id, ValueFormat.I32, false, true, points.first().timestampNanos,
                points.last().timestampNanos, points, ring.evictedThroughNs)
        }.toTypedArray())
        fun push(index: Int) = series.values.forEach { it.append(sample(index * period, index.toLong()), capacity = 1024) }

        push(0)
        val timed = ScopeMcpTimedCapture(snapshot(), ids, seconds = 30)
        var result: ScopeMcpFrame? = null
        for (index in 1..30_000) {
            push(index)
            if (index % 200 == 0) {
                result = timed.append(snapshot())
                if (index < 30_000) assertNull(result)
            }
        }
        val saved = checkNotNull(result)
        assertTrue(snapshot().channels.all { it.oldestNs!! > 25_000 * period })
        assertEquals(ScopeMcpBounds(1, 30_000 * period), saved.captureBounds)
        for (channel in saved.channels) {
            assertEquals(30_000, channel.samples.size)
            assertTrue(channel.samples.withIndex().all { (index, point) -> point.timestampNanos == (index + 1) * period })
        }
    }

    @Test
    fun `timed capture rejects stream changes and eviction of unread points`() {
        val ids = listOf("1")
        val input = frame(channel("1", ValueFormat.I32, sample(1, 1)))
        val timed = ScopeMcpTimedCapture(input, ids, seconds = 1)
        assertThrows(IllegalArgumentException::class.java) { timed.append(input.copy(id = "live-replaced")) }
        val retained = channel("1", ValueFormat.I32, sample(5, 5)).copy(evictedThroughNs = 4)
        assertThrows(IllegalArgumentException::class.java) { timed.append(input.copy(channels = listOf(retained))) }
    }

    @Test
    fun `local CSV preserves irregular timestamps and exact values and leaves missing cells empty`() {
        val channels = listOf(
            channel("axis, counter", ValueFormat.U64, sample(1_000_000, -1), sample(4_000_001, null, gap = true)),
            channel("position", ValueFormat.F64, sample(2_000_000, 1.0000000000000002.toRawBits())),
        )
        val csv = StringWriter()
        assertEquals(3 to 1_000_000L, ScopeMcpCsv.write(csv, channels))
        assertEquals(
            listOf(
                "scope_time_ns,time_s,\"axis, counter\",position,\"axis, counter.gap_before\",position.gap_before,\"axis, counter.unsigned_wraps\"",
                "1000000,0,18446744073709551615,,0,,0",
                "2000000,0.001,,1.0000000000000002,,0,",
                "4000001,0.003000001,,,1,,0",
            ),
            csv.toString().trimEnd().lines(),
        )
    }

    private fun frame(vararg channels: ScopeMcpChannel) =
        ScopeMcpFrame("live-test", "running", false, "rtt", 1000.0, 0, 0, null, channels.toList())

    private fun channel(id: String, type: ValueFormat, vararg points: ScopeSample) =
        ScopeMcpChannel(id, id, type, false, true, points.first().timestampNanos, points.last().timestampNanos, points.toList())

    private fun sample(ns: Long, bits: Long?, gap: Boolean = false) = ScopeSample(ns, Float.NaN, gap, bits)
}
