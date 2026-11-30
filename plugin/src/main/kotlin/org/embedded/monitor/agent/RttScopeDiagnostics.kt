package org.embedded.monitor.agent

import com.google.gson.JsonObject

internal data class RttScopeDiagnostics(
    val confirmedRateHz: Double?,
    val sampleIndexGaps: Long,
    val frameGaps: Long,
    val invalidFrames: Long,
    val slowDrains: Long,
    val targetDrops: Long?,
    val scopeOnlyCounters: Boolean,
) {
    companion object {
        fun from(result: JsonObject, requestedRateHz: Double, bindingGeneration: Long): RttScopeDiagnostics? {
            fun number(key: String) = result.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            fun counter(key: String) = number(key)?.asLong?.takeIf { it >= 0 }
            if (number("scopeSourceKind")?.asInt?.let { it != 1 } == true) return null
            if (counter("scopeBindingGeneration")?.let { it != bindingGeneration } == true) return null
            val hasScopeCounters = result.has("edtScopeBadFrames")
            val confirmed = if (result.has("edtConfirmedRateHz")) {
                number("edtConfirmedRateHz")?.asDouble?.takeIf { number("edtRequestedRateHz")?.asDouble == requestedRateHz }
            } else {
                val pending = result.get("edtControlPending")?.takeIf { it.isJsonPrimitive }?.asBoolean
                number("edtRateHz")?.asDouble?.takeIf {
                    pending == false && (counter("edtChannelCount") ?: 0) > 0 && it == requestedRateHz
                }
            }
            return RttScopeDiagnostics(
                confirmed?.takeIf { it.isFinite() && it > 0 },
                counter("edtSamplesLost") ?: 0,
                counter("edtFramesLost") ?: 0,
                counter(if (hasScopeCounters) "edtScopeBadFrames" else "edtBadFrames") ?: 0,
                counter(if (hasScopeCounters) "edtScopeSlowDrains" else "edtSlowDrains") ?: 0,
                counter("edtScopeTargetDrops"),
                hasScopeCounters,
            )
        }
    }
}
