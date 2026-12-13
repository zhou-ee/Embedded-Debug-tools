package org.embedded.monitor.agent

import com.google.gson.JsonObject

/**
 * Agent 协议模型。协议为本地 TCP 上的 JSON 行：
 *  - 请求  {"id":n,"method":"...","params":{...}}
 *  - 响应  {"id":n,"ok":true,"result":...} / {"id":n,"ok":false,"error":"..."}
 *  - 事件  {"event":"engine","data":{...引擎 Event（tag=kind, camelCase）...}}
 */

/** elf_load 返回的变量节点（对应 elf-info SymbolNode，camelCase）。 */
data class SymbolNode(
    val name: String = "",
    val typeName: String = "",
    val address: Long = 0,
    val size: Int = 0,
    val encoding: String = "unsigned",
    val isPointer: Boolean = false,
    val pointeeSize: Int = 0,
    val pointeeType: String = "",
    val pointeeEncoding: String = "unsigned",
    val enumValues: List<List<Any>>? = null, // [[value, name], ...]
    val members: List<SymbolNode> = emptyList(),
    val declFile: String? = null,
    val declLine: Int? = null,
    val staticOwner: String? = null,
) {
    val isBaseClass: Boolean get() = name.startsWith("<base:") && name.endsWith('>')
    val displayName: String get() = when {
        isBaseClass -> "Base"
        staticOwner != null -> name.substringAfterLast("::")
        else -> name
    }

    // 上限与单个动态监视目标的 4096 字节一致，未知大小的指针按字节显示。
    internal val arrayLimit: Int get() = if (isPointer || encoding == "pointer") 4096 / pointeeSize.coerceAtLeast(1) else 0

    internal fun pointerElement(index: Int): SymbolNode {
        require(index in 0 until arrayLimit)
        val width = pointeeSize.coerceAtLeast(1)
        val kind = if (pointeeSize > 0) pointeeEncoding else "unsigned"
        return SymbolNode(
            name = "[$index]",
            typeName = pointeeType.takeIf { pointeeSize > 0 && it.isNotBlank() } ?: "uint8_t",
            size = width,
            encoding = kind,
            isPointer = kind == "pointer",
            members = if (pointeeSize > 0) members else emptyList(),
        ).atAddress(index.toLong() * width)
    }

    // 独立监视指针下的复合成员时，同步移动整个内联布局。下一层指针的子项仍为相对偏移。
    internal fun atAddress(target: Long): SymbolNode {
        if (target == address) return this
        val delta = target - address
        return copy(address = target, members = if (isPointer) members else members.map { it.atAddress(it.address + delta) })
    }
}

data class ProbeInfo(
    val name: String = "",
    val serial: String? = null,
    val vid: Int = 0,
    val pid: Int = 0,
    val probeType: String = "",
)

internal data class ConnectionDiagnostics(
    val agentRunning: Boolean,
    val targetState: String,
    val configuredBackend: String,
    val backend: String?,
    val attachOnly: Boolean?,
    val debugSession: String?,
    val probeSerial: String?,
    val configuredSource: String,
    val acknowledgedSource: String?,
    val actualRateHz: Double,
    val elfPath: String?,
    val elfSource: String?,
    val elfSha256: String?,
    val bindingPending: Boolean,
    val error: String?,
)

data class TargetInfo(
    val name: String = "",
    val vendor: String = "",
    val family: String = "",
    val cores: Int = 0,
)

/** 引擎事件（agent 转发的 monitor Event）。 */
sealed class EngineEvent {
    data class Connected(val description: String) : EngineEvent()
    data class Disconnected(val reason: String) : EngineEvent()
    data class State(val state: String) : EngineEvent() // running / halted / disconnected
    data class WatchData(val values: Map<String, ByteArray>, val halted: Boolean) : EngineEvent()
    /** seq0：本批首样本序号（引擎侧连续编号）——seq 跳变 = 传输丢帧；
     *  seq 连续 + 时间线空档 = 引擎缺拍。旧 agent 缺省 null。 */
    data class ScopeData(val samples: List<ScopeRawSample>, val intervalUs: Long? = null,
                         val seq0: Long? = null,
                         val targetDrops: Long? = null,
                         val scopeGeneration: Long? = null) : EngineEvent()
    data class Error(val message: String) : EngineEvent()
    data class Log(val message: String) : EngineEvent()
    data class Breakpoint(val pc: Long, val conditionError: String?) : EngineEvent()
    data class Watchpoint(val address: Long?, val pc: Long?) : EngineEvent()
    data class Fault(val snapshot: CortexFault) : EngineEvent()
    data class Unknown(val kind: String) : EngineEvent()
}

/** scopeData 单帧：t 为 epoch 秒；values 为 "0x%08x" → 原始字节。 */
data class ScopeRawSample(val t: Double, val values: Map<String, ByteArray>)

/** 引擎事件解析（容错：未知 kind / 字段缺省）。 */
object EngineEventParser {
    fun parse(data: JsonObject): EngineEvent {
        val kind = data.get("kind")?.takeIf { it.isJsonPrimitive }?.asString
            ?: data.get("type")?.takeIf { it.isJsonPrimitive }?.asString
            ?: return EngineEvent.Unknown("?")
        return when (kind) {
            "connected" -> EngineEvent.Connected(data.get("description")?.asString ?: "")
            "disconnected" -> EngineEvent.Disconnected(data.get("reason")?.asString ?: "")
            "state" -> EngineEvent.State(data.get("state")?.asString ?: "disconnected")
            "error" -> EngineEvent.Error(data.get("message")?.asString ?: "")
            "log" -> EngineEvent.Log(data.get("message")?.asString ?: "")
            "breakpointHit" -> data.unsignedWord("pc")?.let { pc ->
                EngineEvent.Breakpoint(pc, data.get("conditionError")?.takeIf { it.isJsonPrimitive }?.asString)
            } ?: EngineEvent.Unknown(kind)
            "watchpointHit" -> EngineEvent.Watchpoint(data.unsignedWord("address"), data.unsignedWord("pc"))
            "fault" -> CortexFault.parse(data.get("snapshot"))?.let { EngineEvent.Fault(it) } ?: EngineEvent.Unknown(kind)
            "watchData" -> {
                val values = HashMap<String, ByteArray>()
                val obj = data.getAsJsonObject("values")
                obj?.entrySet()?.forEach { (k, v) ->
                    values[k] = bytesOf(v)
                }
                EngineEvent.WatchData(values, data.get("halted")?.asBoolean ?: false)
            }
            "scopeData" -> {
                // 本批实际配置的采样间隔（µs）；旧 agent 缺省 null → 前端按配置频率推算
                val intervalUs = data.get("intervalUs")?.takeIf { it.isJsonPrimitive }?.asLong
                val seq0 = data.get("seq0")?.takeIf { it.isJsonPrimitive }?.asLong
                val targetDrops = data.get("targetDrops")?.takeIf { it.isJsonPrimitive }?.asLong
                val samples = ArrayList<ScopeRawSample>()
                data.getAsJsonArray("samples")?.forEach { el ->
                    val o = el.asJsonObject
                    val values = HashMap<String, ByteArray>()
                    o.getAsJsonObject("values")?.entrySet()?.forEach { (k, v) ->
                        values[k] = bytesOf(v)
                    }
                    samples.add(ScopeRawSample(o.get("t")?.asDouble ?: 0.0, values))
                }
                val generation = data.get("scopeGeneration")?.takeIf { it.isJsonPrimitive }?.asLong
                EngineEvent.ScopeData(samples, intervalUs, seq0, targetDrops, generation)
            }
            else -> EngineEvent.Unknown(kind)
        }
    }

    private fun JsonObject.unsignedWord(name: String): Long? = get(name)?.takeIf { it.isJsonPrimitive }
        ?.asString?.toLongOrNull()?.takeIf { it in 0..0xffff_ffffL }

    /** 通道字节解码：新 agent 用 base64 字符串（解析成本 ~1/5），
     *  旧 agent 兼容 JSON 数字数组（Gson 渲染为 [..] 数字）。 */
    private fun bytesOf(v: com.google.gson.JsonElement): ByteArray {
        if (v.isJsonPrimitive) {
            return try {
                java.util.Base64.getDecoder().decode(v.asString)
            } catch (e: IllegalArgumentException) {
                ByteArray(0)
            }
        }
        if (!v.isJsonArray) return ByteArray(0)
        val arr = v.asJsonArray
        return ByteArray(arr.size()) { i -> arr[i].asNumber.toInt().and(0xFF).toByte() }
    }
}
