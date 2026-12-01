package org.embedded.monitor.scope

import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.mcp.ScopeMcpChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class ScopeSpectrumTest {
    @Test
    fun `one sided amplitude spectrum has the correct frequency and gain for both windows`() {
        val channel = doubles(256, 1_000_000) { index -> 12 + 2.5 * sin(2 * PI * index / 256) + 0.6 * cos(2 * PI * 34 * index / 256) }
        for (window in SpectrumWindow.entries) {
            val result = checkNotNull(ScopeSpectrum.analyze(channel, 256, window, removeDc = false))
            assertEquals(1000.0, result.sampleRateHz, 1e-8)
            assertEquals(1000.0 / 256, result.binWidthHz, 1e-8)
            assertEquals(listOf(1, 34), result.peaks())
            assertEquals(12.0, result.amplitudes[0], 1e-10)
            assertEquals(2.5, result.amplitudes[1], 1e-10)
            assertEquals(0.6, result.amplitudes[34], 1e-10)
            assertFalse(result.resampled)
        }
        val constant = doubles(128, 1_000_000) { 5.0 }
        val dcRemoved = checkNotNull(ScopeSpectrum.analyze(constant, null, SpectrumWindow.HANN, removeDc = true))
        assertTrue(dcRemoved.peaks().isEmpty())
        assertTrue(dcRemoved.amplitudes.all { it == 0.0 })
    }

    @Test
    fun `nyquist has single sided gain and small changes near uint64 max are retained`() {
        val samples = List(128) { index ->
            ScopeSample(1_000_000L * index, Float.NaN, rawBits = if (index % 2 == 0) -1L else -3L)
        }
        val result = checkNotNull(ScopeSpectrum.analyze(channel(samples, ValueFormat.U64), 128, SpectrumWindow.RECTANGULAR, removeDc = true))
        assertEquals(listOf(64), result.peaks())
        assertEquals(500.0, 64 * result.binWidthHz, 1e-10)
        assertEquals(1.0, result.amplitudes[64], 1e-10)
    }

    @Test
    fun `resampling uses measured timestamps without interpolating over missing samples or gaps`() {
        val original = doubles(256, 1_000_000) { index -> sin(2 * PI * 8 * index / 128) }
        val broken = original.samples.mapIndexed { index, sample ->
            val jump = if (index >= 128) 1_000_000L else 0L
            val jitter = if (index in 129..254 && index % 2 == 0) 20_000L else 0L
            sample.copy(timestampNanos = sample.timestampNanos + jump + jitter,
                gapBefore = index == 128, rawBits = sample.rawBits.takeUnless { index == 75 })
        }
        val channel = original.copy(samples = broken)
        assertNull(ScopeSpectrum.analyze(channel, 256, SpectrumWindow.RECTANGULAR, removeDc = true))
        val result = checkNotNull(ScopeSpectrum.analyze(channel, null, SpectrumWindow.HANN, removeDc = true))
        assertEquals(128, result.sampleCount)
        assertEquals(129_000_000L, result.fromNs)
        assertEquals(256_000_000L, result.toNs)
        assertTrue(result.resampled)
        assertEquals(62.5, result.peaks().first() * result.binWidthHz, 1e-8)
        assertEquals(1.0, result.amplitudes[8], 0.005)
    }

    private fun doubles(count: Int, periodNs: Long, f: (Int) -> Double): ScopeMcpChannel = channel(
        List(count) { index -> ScopeSample(index * periodNs, Float.NaN, rawBits = f(index).toRawBits()) }, ValueFormat.F64,
    )

    private fun channel(samples: List<ScopeSample>, format: ValueFormat) = ScopeMcpChannel(
        "1", "signal", format, false, true, samples.first().timestampNanos, samples.last().timestampNanos, samples,
    )
}
