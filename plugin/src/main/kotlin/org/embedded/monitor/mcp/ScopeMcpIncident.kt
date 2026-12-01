package org.embedded.monitor.mcp

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

internal data class ScopeMcpDebugPause(
    val pauseId: String,
    val streamId: String,
    val observedAtEpochMs: Long,
    val lastScopeSampleNs: Long?,
    val debugSessionName: String?,
)

internal data class ScopeMcpCrossing(
    val streamId: String,
    val channelId: String,
    val threshold: Double,
    val edge: ScopeMcpTriggerEdge,
    val previous: ScopeMcpPoint,
    val point: ScopeMcpPoint,
    val requestedBounds: ScopeMcpBounds,
    val preTriggerClipped: Boolean,
)

internal data class ScopeMcpTriggerRequest(
    val channelId: String,
    val threshold: Double,
    val edge: ScopeMcpTriggerEdge = ScopeMcpTriggerEdge.RISING,
    val beforeMs: Int = 1000,
    val afterMs: Int = 1000,
    val waitSeconds: Int = 30,
) {
    companion object {
        fun read(input: Map<String, JsonElement>): ScopeMcpTriggerRequest {
            require(input.keys.all { it in setOf("channelId", "threshold", "edge", "beforeMs", "afterMs", "waitSeconds") }) {
                "Unknown threshold trigger option."
            }
            fun number(name: String) = (input[name] as? JsonPrimitive)?.takeUnless { it.isString }
            fun integer(name: String, default: Int) = if (name !in input) default else
                requireNotNull(number(name)?.intOrNull) { "$name must be an integer." }
            val edge = if ("edge" in input) {
                val name = input["edge"].stringOrNull()
                requireNotNull(ScopeMcpTriggerEdge.entries.firstOrNull { it.name == name }) {
                    "Trigger edge must be RISING, FALLING or EITHER."
                }
            } else ScopeMcpTriggerEdge.RISING
            return ScopeMcpTriggerRequest(
                requireNotNull(input["channelId"].stringOrNull()) { "Trigger channelId is required." },
                requireNotNull(number("threshold")?.doubleOrNull) { "Trigger threshold must be numeric." },
                edge, integer("beforeMs", 1000), integer("afterMs", 1000), integer("waitSeconds", 30),
            )
        }
    }
}

internal enum class ScopeMcpTriggerEdge { RISING, FALLING, EITHER }

internal data class ScopeMcpSnapshotRequest(
    val captureId: String,
    val pauseId: String,
    val tool: String,
    val result: JsonObject,
) {
    companion object {
        fun read(input: Map<String, JsonElement>): ScopeMcpSnapshotRequest {
            require(input.keys == setOf("captureId", "pauseId", "tool", "result")) {
                "Supply captureId, pauseId, tool and result for paused evidence."
            }
            fun string(name: String) =
                requireNotNull(input[name].stringOrNull()?.takeIf { it.isNotBlank() }) { "$name must be a non-empty string." }
            val result = requireNotNull(input["result"] as? kotlinx.serialization.json.JsonObject) {
                "Paused evidence result must be a JSON object."
            }.toString()
            require(result.length <= 32_768) { "Paused evidence result must be at most 32,768 characters." }
            val parsed = try {
                JsonParser.parseString(result).asJsonObject
            } catch (_: JsonParseException) {
                throw IllegalArgumentException("Paused evidence must contain valid JSON.")
            }
            return ScopeMcpSnapshotRequest(string("captureId"), string("pauseId"), string("tool"), parsed)
        }
    }
}

private fun JsonElement?.stringOrNull() = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal data class ScopeMcpIncident(
    val pause: ScopeMcpDebugPause,
    val lastSampleMinusTriggerNs: Long,
    val clientSuppliedResults: Map<String, JsonObject>,
)

internal object ScopeMcpIncidents {
    private val allowedTools = setOf(
        "xdebug_get_threads", "xdebug_get_stack", "xdebug_get_frame_values",
        "xdebug_get_registers", "xdebug_get_fault_status", "xdebug_read_svd_registers", "xdebug_read_freertos_objects",
    )

    fun attach(frame: ScopeMcpFrame, pause: ScopeMcpDebugPause, tool: String, result: JsonObject): ScopeMcpFrame {
        require(tool in allowedTools) { "Use a supported read-only CLion debugger tool for paused evidence." }
        val crossing = requireNotNull(frame.crossing) { "Paused evidence requires a threshold capture." }
        val pauseSample = requireNotNull(pause.lastScopeSampleNs) { "The pause has no sample on the scope timeline." }
        require(pause.streamId == crossing.streamId && pauseSample >= crossing.point.timeNs) {
            "The pause must be on the same waveform stream and at or after the trigger sample."
        }
        require(frame.incident?.pause?.pauseId?.let { it == pause.pauseId } != false) {
            "This capture already contains evidence from a different pause."
        }
        val evidence = frame.incident?.clientSuppliedResults.orEmpty() + (tool to result)
        return frame.copy(incident = ScopeMcpIncident(pause, pauseSample - crossing.point.timeNs, evidence))
    }
}
