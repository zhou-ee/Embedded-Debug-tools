package org.embedded.monitor

import org.embedded.monitor.cmake.DebugFirmwareElf
import org.embedded.monitor.cmake.DebugFirmwareElf.Readiness.*
import org.junit.Assert.assertEquals
import org.junit.Test

class DebugFirmwareReadinessTest {
    @Test
    fun cidrLoadingCannotBeOverriddenByAFrameAndUnknownRequiresOne() {
        assertEquals(LOADING, DebugFirmwareElf.classify("INITIALIZED", false))
        assertEquals(LOADING, DebugFirmwareElf.classify("STARTING", true))
        assertEquals(READY, DebugFirmwareElf.classify("STARTED", false))
        assertEquals(STOPPED, DebugFirmwareElf.classify("FINISHED", true))
        assertEquals(UNKNOWN, DebugFirmwareElf.classify(null, false))
        assertEquals(UNKNOWN, DebugFirmwareElf.classify("NEW_STATE", false))
        assertEquals(READY, DebugFirmwareElf.classify(null, true))
    }

    @Test
    fun waitsForTheFirstValidFrameWhenTheCidrStateIsUnavailable() {
        var time = 0L
        val status = DebugFirmwareElf.awaitReadiness(
            current = { true },
            probe = { DebugFirmwareElf.classify(null, time >= 20) },
            timeoutNanos = 40,
            nanoTime = { time },
            pause = { time += 10 },
        )
        assertEquals(20L, time)
        assertEquals(READY, status)
    }

    @Test
    fun timeoutAndCancellationNeverAuthorizeIndexing() {
        var time = 0L
        assertEquals(UNKNOWN, DebugFirmwareElf.awaitReadiness(
            current = { true }, probe = { UNKNOWN }, timeoutNanos = 20,
            nanoTime = { time }, pause = { time += 10 },
        ))
        time = 0
        assertEquals(STOPPED, DebugFirmwareElf.awaitReadiness(
            current = { time < 10 }, probe = { LOADING }, timeoutNanos = 20,
            nanoTime = { time }, pause = { time += 10 },
        ))
    }
}
