package org.embedded.monitor.mcp

import kotlinx.coroutines.runBlocking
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
    fun `selected range is shared by capture and paged reads and rejects replaced data`() {
        val signal = channel("1", ValueFormat.U32, sample(100, 10), sample(200, 20), sample(300, 30), sample(400, 40))
        val selection = ScopeSelection("live-test", ScopeMcpBounds(150, 300))
        val live = frame(signal).copy(selection = selection)
        val ids = listOf("1")
        val range = ScopeMcpData.selectedRange(live, ids)
        val capture = ScopeMcpData.capture(live, ids, range)
        assertEquals(selection.bounds, capture.captureBounds)
        assertEquals(listOf(200L, 300L), capture.channels.single().samples.map { it.timestampNanos })
        assertEquals(ScopeMcpRange(201, 300), ScopeMcpData.selectedRange(live, ids, afterNs = 200))
        assertThrows(IllegalArgumentException::class.java) {
            ScopeMcpData.selectedRange(live.copy(id = "live-next"), ids)
        }
        val evicted = signal.copy(oldestNs = 200, evictedThroughNs = 150, samples = signal.samples.drop(1))
        assertThrows(IllegalArgumentException::class.java) {
            ScopeMcpData.selectedRange(live.copy(channels = listOf(evicted)), ids)
        }
    }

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
        for (report in checkNotNull(saved.quality).channels) {
            assertEquals(30_000, report.validSamples)
            assertEquals(1000.0, checkNotNull(report.observedRateHz), 1e-9)
            assertEquals(period, report.maxIntervalNs)
            assertEquals(0, report.gapCount)
        }
    }

    @Test
    fun `background cursor streams 60 seconds across a short rolling buffer`() {
        val period = 1_000_000L
        val ring = SampleSeries(chunkSize = 128)
        fun snapshot(): ScopeMcpFrame {
            val points = ring.freeze()
            return frame(ScopeMcpChannel("1", "counter", ValueFormat.I32, false, true, points.first().timestampNanos,
                points.last().timestampNanos, points, ring.evictedThroughNs))
        }
        ring.append(sample(0, 0), capacity = 1024)
        val capture = ScopeMcpCaptureWindow(snapshot(), listOf("1"), seconds = 60)
        val csv = StringWriter()
        val writer = ScopeMcpCsv.Stream(csv, capture.channels)
        repeat(60_000) { i ->
            ring.append(sample((i + 1) * period, i.toLong()), capacity = 1024)
            if ((i + 1) % 200 == 0) capture.consume(snapshot(), writer::append)
        }
        assertTrue(capture.complete)
        assertEquals(60_000, writer.rowCount)
        val rows = csv.toString().lineSequence().filter { it.isNotEmpty() }.drop(1).toList()
        assertTrue(rows.withIndex().all { (i, row) -> row.substringBefore(',').toLong() == (i + 1) * period })
    }

    @Test
    fun `quality reports timestamp gaps and invalid values separately from engine counters`() {
        val first = frame(channel("1", ValueFormat.F32, sample(0, 0))).copy(
            missingChannelSamples = 10, transportLostSamples = 3, transportSequenceObserved = true, targetDroppedFrames = 8,
        )
        val second = first.copy(missingChannelSamples = 12, transportLostSamples = 4, targetDroppedFrames = 0)
        val quality = ScopeMcpQualityAccumulator(first.channels)
        val channel = first.channels.single()
        quality.append(listOf(channel.copy(samples = listOf(sample(1_000_000, 0), sample(2_000_001, null)))), 1_000_000)
        quality.append(listOf(channel.copy(samples = listOf(sample(4_000_000, Float.NaN.toRawBits().toLong())))), 1_000_000)
        val report = quality.report(ScopeMcpLossObservation.between(first, second))
        val local = report.channels.single()
        assertEquals(1, local.validSamples)
        assertEquals(1, local.missingValues)
        assertEquals(1, local.nonFiniteValues)
        assertEquals(1_999_999L, local.maxIntervalNs)
        assertEquals(listOf(ScopeMcpGap(2_000_001, 4_000_000)), local.firstGaps)
        val delta = checkNotNull(report.observedCounterDeltas)
        assertEquals(2L, delta.engineMissingChannelSamples)
        assertEquals(1L, delta.transportLostSamples)
        assertNull(delta.targetDroppedFrames)
        assertNull(ScopeMcpLossObservation.between(first, second.copy(transportSequenceObserved = false))?.transportLostSamples)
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

    @Test
    fun `statistics cover the full interval and peak preview carries omitted discontinuities`() {
        val channel = channel("1", ValueFormat.I32,
            sample(0, 0), sample(1_000_000_000, 10), sample(1_500_000_000, null), sample(2_000_000_000, 20))
        val read = ScopeMcpData.read(frame(channel), listOf("1"), ScopeMcpRange(0, 2_000_000_000),
            rawLimit = 1, includeStatistics = true, previewBuckets = 1).channels.single()
        val stats = checkNotNull(read.statistics)
        assertEquals(1, read.summary.points)
        assertEquals(3, stats.finitePoints)
        assertEquals(10.0, checkNotNull(stats.mean), 1e-12)
        assertEquals(kotlin.math.sqrt(200.0 / 3), checkNotNull(stats.populationStdDev), 1e-12)
        assertEquals(10.0, checkNotNull(stats.driftPerSecond), 1e-12)
        assertEquals(listOf(0, 20), read.preview?.map { it.value })
        assertTrue(checkNotNull(read.preview).last().gapBefore)

        val unsigned = channel("2", ValueFormat.U64, sample(0, -2), sample(1, -1), sample(2, -3))
        val preview = ScopeMcpAnalysis.preview(unsigned, ScopeMcpBounds(0, 2), 1)
        assertEquals(listOf("18446744073709551615", "18446744073709551613"), preview.map { it.value })
    }

    @Test
    fun `lag detects a known three sample delay and declines a constant signal`() {
        val random = kotlin.random.Random(77)
        val source = List(64) { random.nextInt(-1000, 1001).toLong() }
        val reference = channel("1", ValueFormat.I32, *source.mapIndexed { i, v -> sample(i * 1_000_000L, v) }.toTypedArray())
        val delayed = channel("2", ValueFormat.I32, *source.indices.map { i ->
            sample(i * 1_000_000L, source.getOrNull(i - 3), gap = i == 4)
        }.toTypedArray())
        val lag = ScopeMcpAnalysis.lag(reference, delayed, maxLagSamples = 8)
        assertEquals(3_000_000L, lag.lagNs)
        assertEquals(1.0, checkNotNull(lag.correlation), 1e-10)
        assertEquals(4_000_000L, lag.fromNs)
        val constant = delayed.copy(samples = delayed.samples.map { it.copy(rawBits = 4) })
        assertNull(ScopeMcpAnalysis.lag(reference, constant, 8).lagNs)
    }

    @Test
    fun `statistics preserve small variance and drift on high-offset U64 counters`() {
        // 18446744073709551613 (-3L), 18446744073709551614 (-2L), 18446744073709551615 (-1L)
        val u64 = channel(
            "u64", ValueFormat.U64,
            sample(0L, -3L),
            sample(1_000_000_000L, -2L),
            sample(2_000_000_000L, -1L),
        )
        val stats = ScopeMcpAnalysis.statistics(u64)
        assertEquals(3, stats.finitePoints)
        assertEquals(kotlin.math.sqrt(2.0 / 3.0), checkNotNull(stats.populationStdDev), 1e-12)
        assertEquals(1.0, checkNotNull(stats.driftPerSecond), 1e-12)
    }

    @Test
    fun `lag tolerates realistic SWD sampling jitter around median period`() {
        val random = kotlin.random.Random(99)
        // 49 样本（去除前 2 点空滞后剩 47 点、46 个间隔，23 个 +80us 与 23 个 -80us 均衡抵消，平均周期精确 1ms）
        val source = List(49) { random.nextInt(-500, 501).toLong() }
        // 在 1ms 周期上叠加 ±8% 抖动（真实 USB/SWD 轮询抖动）
        val times = LongArray(source.size)
        var t = 0L
        for (i in source.indices) {
            times[i] = t
            t += 1_000_000L + (if (i % 2 == 0) 80_000L else -80_000L)
        }
        val reference = channel("1", ValueFormat.I32, *source.mapIndexed { i, v -> sample(times[i], v) }.toTypedArray())
        val delayed = channel("2", ValueFormat.I32, *source.indices.map { i -> sample(times[i], source.getOrNull(i - 2)) }.toTypedArray())
        val lag = ScopeMcpAnalysis.lag(reference, delayed, maxLagSamples = 6)
        assertEquals(2_000_000L, checkNotNull(lag.lagNs))
        assertEquals(1.0, checkNotNull(lag.correlation), 1e-9)
    }

    @Test
    fun `pausing during the post trigger interval preserves the crossing and captured prefix`() {
        val id = "1"
        val initial = frame(channel(id, ValueFormat.I32, sample(10_000_000, 1))).copy(nominalPeriodNs = 1_000_000)
        val next = initial.copy(channels = listOf(channel(id, ValueFormat.I32,
            sample(10_000_000, 1), sample(11_000_000, 5), sample(12_000_000, 4))))
        val recorder = ScopeMcpTriggeredCapture(initial, listOf(id),
            ScopeMcpTriggerRequest(id, 4.0, beforeMs = 1, afterMs = 10), exportCsv = false)
        var polls = 0
        var saved: ScopeMcpFrame? = null
        runBlocking {
            recorder.record(snapshot = { if (++polls == 1) next else next.copy(paused = true) }, publish = { saved = it })
        }
        assertEquals("partial", recorder.status.state)
        val capture = checkNotNull(saved)
        assertEquals(ScopeMcpBounds(10_000_000, 12_000_000), capture.captureBounds)
        assertEquals(11_000_000L, capture.crossing?.point?.timeNs)
        assertEquals(listOf(1L, 5L, 4L), capture.channels.single().samples.map { it.rawBits })
        val deltas = checkNotNull(capture.quality?.observedCounterDeltas)
        assertEquals(12_000_000L, deltas.observedFromNs)
        assertEquals(12_000_000L, deltas.observedThroughNs)
    }

    private fun frame(vararg channels: ScopeMcpChannel) =
        ScopeMcpFrame("live-test", "running", false, "rtt", 1000.0, 0, 0, null, channels.toList())

    private fun channel(id: String, type: ValueFormat, vararg points: ScopeSample) =
        ScopeMcpChannel(id, id, type, false, true, points.first().timestampNanos, points.last().timestampNanos, points.toList())

    private fun sample(ns: Long, bits: Long?, gap: Boolean = false) = ScopeSample(ns, Float.NaN, gap, bits)
}
