package org.embedded.monitor.agent

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RttScopeDiagnosticsTest {
    @Test
    fun newAgentReportsConfirmedRateAndScopeOnlyCounters() {
        val payload = JsonParser.parseString("""{
            "scopeSourceKind":1,"scopeBindingGeneration":12,"edtRequestedRateHz":500,"edtConfirmedRateHz":200,
            "edtBadFrames":90,"edtScopeBadFrames":3,"edtScopeSlowDrains":2,"edtSamplesLost":8,"edtFramesLost":5,
            "edtScopeTargetDrops":4,
            "edtScopeRttRing":{"backlogBytes":128,"peakBacklogBytes":1024,"capacityBytes":8192,"maxDrainUs":4200}
        }""").asJsonObject
        val report = checkNotNull(RttScopeDiagnostics.from(payload, 500.0, 12))
        assertEquals(200.0, report.confirmedRateHz)
        assertEquals(3, report.invalidFrames)
        assertEquals(2, report.slowDrains)
        assertEquals(8, report.sampleIndexGaps)
        assertEquals(5, report.frameGaps)
        assertEquals(4L, report.targetDrops)
        assertTrue(report.scopeOnlyCounters)
        assertEquals(RttRingDiagnostics(128, 1024, 8192, 4200), report.ring)
        assertNull(RttScopeDiagnostics.from(payload, 200.0, 12)?.confirmedRateHz)
        assertNull(RttScopeDiagnostics.from(payload, 500.0, 13))
        payload.addProperty("scopeSourceKind", 2)
        assertNull(RttScopeDiagnostics.from(payload, 500.0, 12))
    }

    @Test
    fun legacyAgentNeedsAConfigAndNeverConfirmsWhileControlIsPending() {
        val payload = JsonParser.parseString("""{"edtRateHz":500,"edtControlPending":true,"edtBadFrames":4}""").asJsonObject
        assertNull(RttScopeDiagnostics.from(payload, 500.0, 0)?.confirmedRateHz)
        payload.addProperty("edtControlPending", false)
        payload.addProperty("edtChannelCount", 3)
        val report = checkNotNull(RttScopeDiagnostics.from(payload, 500.0, 0))
        assertEquals(500.0, report.confirmedRateHz)
        assertEquals(4, report.invalidFrames)
        assertFalse(report.scopeOnlyCounters)
        assertNull(report.ring)
    }
}
