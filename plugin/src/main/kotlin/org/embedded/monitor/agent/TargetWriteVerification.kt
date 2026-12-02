package org.embedded.monitor.agent

internal enum class VerificationState { MATCH, MISMATCH, SKIPPED, UNAVAILABLE }

internal data class TargetWriteVerification(
    val state: VerificationState,
    val bytes: ByteArray? = null,
    val expected: String? = null,
    val actual: String? = null,
    val detail: String? = null,
) {
    fun message(): String = when (state) {
        VerificationState.MATCH -> "已写入，回读一致" + (detail?.let { "（$it）" } ?: "")
        VerificationState.MISMATCH -> "已写入，回读不一致（期望 $expected，读到 $actual" +
            (detail?.let { "，$it" } ?: "") + "）"
        VerificationState.SKIPPED -> "已写入，跳过回读（$detail）"
        VerificationState.UNAVAILABLE -> "已写入，无法确认回读（$detail）"
    }

    companion object {
        fun readback(size: Int, read: () -> ByteArray, compare: (ByteArray) -> TargetWriteVerification): TargetWriteVerification =
            try {
                val bytes = read()
                check(bytes.size == size) { "回读长度不符" }
                compare(bytes)
            } catch (error: Exception) {
                TargetWriteVerification(VerificationState.UNAVAILABLE,
                    detail = error.cause?.message ?: error.message ?: "读取失败")
            }

        fun memory(expected: ByteArray, actual: ByteArray): TargetWriteVerification =
            if (expected.contentEquals(actual)) TargetWriteVerification(VerificationState.MATCH, actual)
            else TargetWriteVerification(VerificationState.MISMATCH, actual, expected.littleEndianHex(), actual.littleEndianHex())

        fun register(value: ULong, mask: ULong, actual: ByteArray): TargetWriteVerification {
            val expectedBits = value and mask
            val actualBits = actual.registerWord() and mask
            val hexMask = "掩码 0x${mask.toString(16)}"
            return if (expectedBits == actualBits) TargetWriteVerification(VerificationState.MATCH, actual, detail = hexMask)
            else TargetWriteVerification(VerificationState.MISMATCH, actual,
                "0x${expectedBits.toString(16)}", "0x${actualBits.toString(16)}", hexMask)
        }
    }
}

internal fun ByteArray.registerWord(): ULong =
    foldIndexed(0UL) { index, word, byte -> word or ((byte.toULong() and 255UL) shl (index * 8)) }

private fun ByteArray.littleEndianHex(): String = "0x" +
    reversedArray().joinToString("") { "%02X".format(java.util.Locale.ROOT, it.toInt() and 255) }
