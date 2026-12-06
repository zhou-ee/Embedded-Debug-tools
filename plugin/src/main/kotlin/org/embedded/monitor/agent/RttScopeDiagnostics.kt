package org.embedded.monitor.agent

import com.google.gson.JsonObject

internal data class RttRingDiagnostics(
    val backlogBytes: Long,
    val peakBacklogBytes: Long,
    val capacityBytes: Long,
    val maxDrainUs: Long,
)

internal data class RttScopeDiagnostics(
    val confirmedRateHz: Double?,
    val sampleIndexGaps: Long,
    val frameGaps: Long,
    val invalidFrames: Long,
    val slowDrains: Long,
    val targetDrops: Long?,
    val scopeOnlyCounters: Boolean,
    val ring: RttRingDiagnostics? = null,
) {
    companion object {
        fun from(result: JsonObject, requestedRateHz: Double, bindingGeneration: Long): RttScopeDiagnostics? {
            fun number(obj: JsonObject, key: String) =
                obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            fun counter(obj: JsonObject, key: String) = number(obj, key)?.asLong?.takeIf { it >= 0 }
            fun number(key: String) = number(result, key)
            fun counter(key: String) = counter(result, key)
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
            val ring = result.get("edtScopeRttRing")
                ?.takeIf { it.isJsonObject }
                ?.asJsonObject
                ?.let { ringObj ->
                    val capacity = counter(ringObj, "capacityBytes")?.takeIf { it > 0 } ?: return@let null
                    RttRingDiagnostics(
                        backlogBytes = counter(ringObj, "backlogBytes") ?: 0,
                        peakBacklogBytes = counter(ringObj, "peakBacklogBytes") ?: 0,
                        capacityBytes = capacity,
                        maxDrainUs = counter(ringObj, "maxDrainUs") ?: 0,
                    )
                }
            return RttScopeDiagnostics(
                confirmed?.takeIf { it.isFinite() && it > 0 },
                counter("edtSamplesLost") ?: 0,
                counter("edtFramesLost") ?: 0,
                counter(if (hasScopeCounters) "edtScopeBadFrames" else "edtBadFrames") ?: 0,
                counter(if (hasScopeCounters) "edtScopeSlowDrains" else "edtSlowDrains") ?: 0,
                counter("edtScopeTargetDrops"),
                hasScopeCounters,
                ring,
            )
        }
    }
}
