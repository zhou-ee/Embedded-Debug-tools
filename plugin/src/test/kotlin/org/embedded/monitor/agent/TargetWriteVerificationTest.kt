package org.embedded.monitor.agent

import org.embedded.monitor.watch.WatchValueFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TargetWriteVerificationTest {
    @Test
    fun matchesEncodedBytesAndReportsUnavailableReadsSeparately() {
        val expected = byteArrayOf(1, 2, 3, 4)
        fun read(bytes: ByteArray) = TargetWriteVerification.readback(4, { bytes }) {
            TargetWriteVerification.memory(expected, it)
        }
        assertEquals(VerificationState.MATCH, read(expected.copyOf()).state)
        val changed = read(byteArrayOf(1, 2, 3, 0))
        assertEquals(VerificationState.MISMATCH, changed.state)
        assertEquals("0x04030201", changed.expected)
        assertEquals("0x00030201", changed.actual)
        assertEquals(VerificationState.UNAVAILABLE, read(byteArrayOf(1)).state)
        assertEquals(VerificationState.UNAVAILABLE,
            TargetWriteVerification.readback(4, { error("断开") }) { TargetWriteVerification.memory(expected, it) }.state)
    }

    @Test
    fun comparesOnlyTheRequestedRegisterMaskAndRejectsNumericLossBeforeWriting() {
        assertEquals(VerificationState.MATCH, TargetWriteVerification.register(0x10UL, 0x30UL, byteArrayOf(0x13)).state)
        assertEquals(VerificationState.MISMATCH, TargetWriteVerification.register(0x10UL, 0x30UL, byteArrayOf(0x23)).state)
        assertEquals(ULong.MAX_VALUE,
            WatchValueFormatter.encodeValue("18446744073709551615", "unsigned", 8)?.registerWord())
        assertNull(WatchValueFormatter.encodeValue("18446744073709551616", "unsigned", 8))
        assertNull(WatchValueFormatter.encodeValue("128", "signed", 1))
        assertNull(WatchValueFormatter.encodeValue("0x100", "unsigned", 1))
        assertNull(WatchValueFormatter.encodeValue("0.01", "signed", 4))
    }
}
