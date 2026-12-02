package org.embedded.monitor.agent

import com.google.gson.Gson
import com.google.gson.JsonElement

data class CortexFaultSource(val file: String, val line: Int, val elfPath: String)

data class CortexExceptionFrame(
    val stackPointer: Long, val stack: String, val r0: Long, val r1: Long, val r2: Long,
    val r3: Long, val r12: Long, val lr: Long, val pc: Long, val xpsr: Long,
)

data class CortexFault(
    val cpuid: Long,
    val cfsr: Long?,
    val hfsr: Long?,
    val mmfar: Long?,
    val bfar: Long?,
    val exception: Int?,
    val handlerPc: Long?,
    val excReturn: Long?,
    val frame: CortexExceptionFrame?,
    val reasons: List<String>?,
    val source: CortexFaultSource?,
) {
    companion object {
        private val gson = Gson()

        internal fun parse(value: JsonElement?): CortexFault? = value?.takeIf { it.isJsonObject }?.let {
            runCatching { gson.fromJson(it, CortexFault::class.java) }.getOrNull()?.takeIf { fault -> fault.cpuid > 0 }
        }
    }
}
