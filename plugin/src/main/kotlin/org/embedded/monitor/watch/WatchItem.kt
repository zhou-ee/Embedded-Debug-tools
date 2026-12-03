package org.embedded.monitor.watch

import org.embedded.monitor.agent.SymbolNode
import org.embedded.monitor.core.ValueFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** 一条实时变量监视项。 */
data class WatchItem(
    val id: String,
    val expr: String,
    @Volatile var address: Long,
    @Volatile var size: Int,
    /** elf-info ValueEncoding：unsigned/signed/float/bool/pointer/composite */
    @Volatile var encoding: String,
    @Volatile var typeName: String,
    @Volatile var autoRefresh: Boolean = true,
    @Transient @Volatile var lastBytes: ByteArray? = null,
    @Transient @Volatile var halted: Boolean = false,
) {
    @Volatile var node: SymbolNode? = null
    @Volatile var declarationFile: String? = null
    @Volatile var bindingIssue: String? = null

    /** CLion 求值型监视：无法解析为内存地址的 C 表达式（强转/函数调用等），
     *  由 CLion 原生调试器（XDebuggerEvaluator，即 IDE 自己的 GDB）在断点暂停时求值。
     *  无地址、不参与 watch 内存目标下发（doPushWatchTargets 的地址过滤天然排除）。 */
    @Volatile var evalOnly: Boolean = false

    /** 最近一次 CLion 求值结果文本（null = 尚未求值）。 */
    @Transient @Volatile var evalValue: String? = null

    /** 最近一次求值返回的平台 XValue（供树懒展开子项；@Transient 不参与序列化）。 */
    @Transient @Volatile var evalXValue: Any? = null

    /** 求值结果是否可能有子项（结构体/指针 true；来自呈现捕获 hasChildren；未知默认 true）。 */
    @Transient @Volatile var evalHasChildren: Boolean = true

    constructor(
        id: String,
        expr: String,
        address: Long,
        size: Int,
        encoding: String,
        typeName: String,
        autoRefresh: Boolean = true,
        node: SymbolNode? = null,
    ) : this(id, expr, address, size, encoding, typeName, autoRefresh, null, false) {
        this.node = node
    }

    internal fun rebind(removeMissing: Boolean, resolve: (String) -> WatchItem?): WatchItem? {
        // Complex expressions are evaluated by the new GDB session. Discard their previous
        // evaluation, including any cached pointer address from a promoted memory watch.
        if (evalOnly && !WatchExpressionParser.isMemberChain(expr.replace("->", "."))) {
            return unbound(expr, autoRefresh, evalOnly = true)
        }
        return resolve(expr)?.apply { autoRefresh = this@WatchItem.autoRefresh }
            ?: if (removeMissing) null else unbound(expr, autoRefresh, evalOnly, declarationFile)
    }

    companion object {
        internal fun unbound(expr: String, autoRefresh: Boolean, evalOnly: Boolean, declarationFile: String? = null): WatchItem =
            WatchItem(
                id = WatchValueFormatter.nextWatchId(),
                expr = expr,
                address = 0,
                size = 0,
                encoding = if (evalOnly) "eval" else "unsigned",
                typeName = if (evalOnly) "CLion eval" else "未定位",
                autoRefresh = autoRefresh,
            ).apply {
                this.evalOnly = evalOnly
                this.declarationFile = declarationFile
            }
    }

    override fun equals(other: Any?): Boolean = other is WatchItem && other.id == id
    override fun hashCode(): Int = id.hashCode()
}

/** 监视值格式化：按编码解码为 十进制 + 十六进制 展示。 */
object WatchValueFormatter {

    private val idGen = AtomicLong(1)
    fun nextWatchId(): String = "w" + idGen.getAndIncrement()

    fun format(item: WatchItem, bytes: ByteArray?): String {
        val node = item.node
        if (node != null) {
            return formatNode(node, bytes ?: ByteArray(0))
        }
        if (bytes == null || bytes.isEmpty()) return "-"
        val fmt = ValueFormat.fromEncoding(item.encoding, item.size)
        val n = bytes.size
        return when (item.encoding.lowercase()) {
            "float" -> when {
                n >= 8 -> String.format(Locale.ROOT, "%.7g", decoder64(fmt, bytes))
                else -> String.format(Locale.ROOT, "%.6g", fmt.decode(bytes))
            }
            "composite" -> "0x" + bytes.take(8).joinToString("") { "%02X".format(it) } + if (n > 8) "…" else ""
            "bool" -> if ((bytes[0].toInt() and 0xFF) != 0) "true" else "false"
            "pointer" -> formatPointer(bytes, n)
            else -> scalarText(fmt, bytes)
        }
    }

    /** 对单个 SymbolNode 节点进行值格式化（支持结构体、枚举、指针、数组成员等）。 */
    fun formatNode(node: SymbolNode, bytes: ByteArray): String {
        if (node.encoding.equals("composite", ignoreCase = true)) {
            return if (node.members.isNotEmpty()) "{…}" else "{ ? }"
        }
        if (bytes.isEmpty()) return "-"
        // 枚举类型匹配
        val enums = node.enumValues
        if (!enums.isNullOrEmpty()) {
            val intVal = runCatching {
                val safeBytes = if (bytes.size < 4) {
                    val p = ByteArray(4)
                    System.arraycopy(bytes, 0, p, 0, bytes.size)
                    p
                } else bytes
                val buf = ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN)
                val isSigned = node.encoding.equals("signed", ignoreCase = true)
                when (node.size) {
                    1 -> if (isSigned) safeBytes[0].toLong() else safeBytes[0].toLong() and 0xFF
                    2 -> if (isSigned) buf.short.toLong() else buf.short.toLong() and 0xFFFF
                    4 -> if (isSigned) buf.int.toLong() else buf.int.toLong() and 0xFFFFFFFFL
                    else -> buf.long
                }
            }.getOrNull()
            if (intVal != null) {
                for (entry in enums) {
                    val evNum = (entry.getOrNull(0) as? Number)?.toLong()
                        ?: entry.getOrNull(0)?.toString()?.toLongOrNull()
                    val evName = entry.getOrNull(1)?.toString()
                    if (evNum != null && evName != null && evNum == intVal) {
                        return "$evName ($intVal)"
                    }
                }
            }
        }
        if (node.isPointer || node.encoding.equals("pointer", ignoreCase = true)) {
            return formatPointer(bytes, bytes.size)
        }
        val fmt = ValueFormat.fromEncoding(node.encoding, node.size)
        val n = bytes.size
        return when (node.encoding.lowercase()) {
            "float" -> when {
                n >= 8 -> String.format(Locale.ROOT, "%.7g", decoder64(fmt, bytes))
                else -> String.format(Locale.ROOT, "%.6g", fmt.decode(bytes))
            }
            "bool" -> if ((bytes[0].toInt() and 0xFF) != 0) "true" else "false"
            else -> scalarText(fmt, bytes)
        }
    }

    /**
     * 对标 CLion 原生监视视图格式化：
     * - 结构体/复合类型：返回空字符串（仅由 {TypeName} 展示即可，如 g_motor = {MotorState}）
     * - 8 位整型/字符：数值 + 字符转义（如 0 '\000', 1 '\001', 65 'A'）
     * - 16/32/64 位整型：纯十进制（如 30755, 957653, 61）
     * - 浮点型：十进制浮点表示（如 15.0049391, -99.9506073）
     * - 枚举：枚举符号优先展示（如 ST_IDLE）
     * - 指针：十六进制地址（如 0x20001000）
     * - 布尔：true / false
     */
    fun formatNativeValue(node: SymbolNode, bytes: ByteArray): String =
        formatNativeValue(node, bytes, null)

    fun formatNativeValue(node: SymbolNode, bytes: ByteArray, formatOverride: String?): String {
        if (formatOverride != null && !node.isCompositeNode()) {
            return formatWithOverride(bytes, node.size, formatOverride)
        }
        if (node.isPointer || node.encoding.equals("pointer", ignoreCase = true)) {
            return if (bytes.isEmpty()) "" else formatPointer(bytes, bytes.size)
        }
        if (node.encoding.equals("composite", ignoreCase = true) || node.members.isNotEmpty()) {
            // 有子成员的复合类型保持空文本（仅展示 {TypeName}）；无成员的 .symtab 兜底复合变量展示前 8B 十六进制
            if (node.members.isNotEmpty() || bytes.isEmpty()) return ""
            return "0x" + bytes.take(8).joinToString("") { "%02X".format(it) } + if (bytes.size > 8) "…" else ""
        }
        if (bytes.isEmpty()) return ""

        // 枚举类型匹配：直接返回符号名（如 ST_IDLE）
        val enums = node.enumValues
        if (!enums.isNullOrEmpty()) {
            val intVal = runCatching {
                val safeBytes = if (bytes.size < 4) {
                    val p = ByteArray(4)
                    System.arraycopy(bytes, 0, p, 0, bytes.size)
                    p
                } else bytes
                val buf = ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN)
                val isSigned = node.encoding.equals("signed", ignoreCase = true)
                when (node.size) {
                    1 -> if (isSigned) safeBytes[0].toLong() else safeBytes[0].toLong() and 0xFF
                    2 -> if (isSigned) buf.short.toLong() else buf.short.toLong() and 0xFFFF
                    4 -> if (isSigned) buf.int.toLong() else buf.int.toLong() and 0xFFFFFFFFL
                    else -> buf.long
                }
            }.getOrNull()
            if (intVal != null) {
                for (entry in enums) {
                    val evNum = (entry.getOrNull(0) as? Number)?.toLong()
                        ?: entry.getOrNull(0)?.toString()?.toLongOrNull()
                    val evName = entry.getOrNull(1)?.toString()
                    if (evNum != null && evName != null && evNum == intVal) {
                        return evName
                    }
                }
            }
        }

        if (node.isPointer || node.encoding.equals("pointer", ignoreCase = true)) {
            return formatPointer(bytes, bytes.size)
        }

        if (node.encoding.equals("bool", ignoreCase = true)) {
            return if ((bytes[0].toInt() and 0xFF) != 0) "true" else "false"
        }

        val fmt = ValueFormat.fromEncoding(node.encoding, node.size)
        val n = bytes.size
        if (node.encoding.equals("float", ignoreCase = true)) {
            return when {
                n >= 8 -> decoder64(fmt, bytes).toString()
                else -> fmt.decode(bytes).toString()
            }
        }

        // 8 位整数 / 字符：0 '\000', 1 '\001', 65 'A'
        val isCharOrByte = node.size == 1 || Regex("""(uint8|int8|char|byte)""", RegexOption.IGNORE_CASE).containsMatchIn(node.typeName)
        if (isCharOrByte && node.size <= 1) {
            val isSigned = node.encoding.equals("signed", ignoreCase = true)
            val num = if (isSigned) bytes[0].toInt() else (bytes[0].toInt() and 0xFF)
            val charRepr = when (num) {
                in 32..126 -> if (num == 39) "'\\''" else "'${num.toChar()}'"
                0 -> "'\\000'"
                7 -> "'\\a'"
                8 -> "'\\b'"
                9 -> "'\\t'"
                10 -> "'\\n'"
                11 -> "'\\v'"
                12 -> "'\\f'"
                13 -> "'\\r'"
                else -> "'\\%03o'".format(Locale.ROOT, num and 0xFF)
            }
            return "$num $charRepr"
        }

        // 标量纯十进制整数展示
        val safeBytes = if (bytes.size < fmt.byteSize) {
            val padded = ByteArray(fmt.byteSize)
            System.arraycopy(bytes, 0, padded, 0, bytes.size)
            padded
        } else bytes
        return when (fmt) {
            ValueFormat.I8 -> safeBytes[0].toInt().toString()
            ValueFormat.U8 -> (safeBytes[0].toInt() and 0xFF).toString()
            ValueFormat.I16 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).short.toString()
            ValueFormat.U16 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).short.let { (it.toInt() and 0xFFFF).toString() }
            ValueFormat.I32 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).int.toString()
            ValueFormat.U32 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).int.let { (it.toLong() and 0xFFFFFFFFL).toString() }
            ValueFormat.I64 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).long.toString()
            ValueFormat.U64 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).long.let { java.lang.Long.toUnsignedString(it) }
            ValueFormat.F32 -> fmt.decode(safeBytes).toString()
            ValueFormat.F64 -> decoder64(fmt, safeBytes).toString()
        }
    }

    /** 生成可被 [encodeValue] 无损回解析的纯数值文本（预填到“修改值”对话框，避免带字符转义或枚举名导致写回失败）。 */
    fun formatEditableValue(node: SymbolNode, bytes: ByteArray, formatOverride: String? = null): String {
        if (bytes.isEmpty()) return ""
        if (formatOverride != null && !node.isCompositeNode()) {
            return formatWithOverride(bytes, node.size, formatOverride)
        }
        if (node.isPointer || node.encoding.equals("pointer", ignoreCase = true)) {
            return formatPointer(bytes, bytes.size)
        }
        if (node.encoding.equals("bool", ignoreCase = true)) {
            return if ((bytes[0].toInt() and 0xFF) != 0) "true" else "false"
        }
        val fmt = ValueFormat.fromEncoding(node.encoding, node.size)
        val safeBytes = padBytes(bytes, fmt.byteSize)
        return when (fmt) {
            ValueFormat.I8 -> safeBytes[0].toInt().toString()
            ValueFormat.U8 -> (safeBytes[0].toInt() and 0xFF).toString()
            ValueFormat.I16 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).short.toString()
            ValueFormat.U16 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).short.let { (it.toInt() and 0xFFFF).toString() }
            ValueFormat.I32 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).int.toString()
            ValueFormat.U32 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).int.let { (it.toLong() and 0xFFFFFFFFL).toString() }
            ValueFormat.I64 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).long.toString()
            ValueFormat.U64 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).long.let { java.lang.Long.toUnsignedString(it) }
            ValueFormat.F32 -> fmt.decode(safeBytes).toString()
            ValueFormat.F64 -> decoder64(fmt, safeBytes).toString()
        }
    }

    private fun formatPointer(bytes: ByteArray, n: Int): String {
        val padded = ByteArray(if (n <= 4) 4 else 8)
        System.arraycopy(bytes, 0, padded, 0, minOf(n, padded.size))
        val buf = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        return if (n <= 4) {
            val addr = buf.int.toLong() and 0xFFFFFFFFL
            "0x%08X".format(addr)
        } else {
            val addr = buf.long
            "0x%016X".format(addr)
        }
    }

    /** 解析输入文本（十进制 / 0x 十六进制 / 浮点 / 布尔），编码为指定类型的内存字节。 */
    fun encodeValue(text: String, encoding: String, size: Int): ByteArray? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || size !in listOf(1, 2, 4, 8)) return null
        return runCatching {
            when (encoding.lowercase()) {
                "float" -> {
                    val d = trimmed.toDouble()
                    if (!d.isFinite() && trimmed.removePrefix("+").removePrefix("-") !in setOf("NaN", "Infinity")) return null
                    when (size) {
                        8 -> ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(d).array()
                        4 -> {
                            val f = d.toFloat()
                            if (d.isFinite() && !f.isFinite()) return null
                            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(f).array()
                        }
                        else -> null
                    }
                }
                "bool" -> {
                    val v = when (trimmed.lowercase()) {
                        "true", "1" -> 1.toByte()
                        "false", "0" -> 0.toByte()
                        else -> return null
                    }
                    ByteArray(size).apply { this[0] = v }
                }
                else -> {
                    val bits = size * 8
                    val raw = if (trimmed.startsWith("0x", ignoreCase = true)) {
                        val value = trimmed.substring(2).toULongOrNull(16) ?: return null
                        if (bits < 64 && value >= (1UL shl bits)) return null
                        value.toLong()
                    } else {
                        val signed = encoding.equals("signed", ignoreCase = true)
                        val value = trimmed.toBigDecimalOrNull() ?: return null
                        val limit = java.math.BigInteger.ONE.shiftLeft(if (signed) bits - 1 else bits)
                        val max = (limit - java.math.BigInteger.ONE).toBigDecimal()
                        val min = if (signed) limit.negate().toBigDecimal() else java.math.BigDecimal.ZERO
                        if (value < min || value > max) return null
                        val integral = value.stripTrailingZeros()
                        if (integral.scale() > 0) return null
                        integral.toBigIntegerExact().toLong()
                    }
                    ByteArray(size) { (raw ushr (it * 8)).toByte() }
                }
            }
        }.getOrNull()
    }

    /** 标量：十进制 + 十六进制。 */
    private fun scalarText(fmt: ValueFormat, bytes: ByteArray): String {
        val safeBytes = if (bytes.size < fmt.byteSize) {
            val padded = ByteArray(fmt.byteSize)
            System.arraycopy(bytes, 0, padded, 0, bytes.size)
            padded
        } else bytes
        val dec = when (fmt) {
            ValueFormat.I8 -> safeBytes[0].toInt().toString()
            ValueFormat.U8 -> (safeBytes[0].toInt() and 0xFF).toString()
            ValueFormat.I16 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).short.toString()
            ValueFormat.U16 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).short.let { (it.toInt() and 0xFFFF).toString() }
            ValueFormat.I32 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).int.toString()
            ValueFormat.U32 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).int.let { (it.toLong() and 0xFFFFFFFFL).toString() }
            ValueFormat.I64 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).long.toString()
            ValueFormat.U64 -> ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN).long.let { java.lang.Long.toUnsignedString(it) }
            ValueFormat.F32 -> fmt.decode(safeBytes).toString()
            ValueFormat.F64 -> decoder64(fmt, safeBytes).toString()
        }
        val hex = hexOf(safeBytes)
        return if (hex.length <= 8) "$dec (0x$hex)" else dec
    }

    private fun decoder64(fmt: ValueFormat, bytes: ByteArray): Double {
        val safeBytes = if (bytes.size < 8) {
            val padded = ByteArray(8)
            System.arraycopy(bytes, 0, padded, 0, bytes.size)
            padded
        } else bytes
        val buf = ByteBuffer.wrap(safeBytes).order(ByteOrder.LITTLE_ENDIAN)
        return when (fmt) {
            ValueFormat.F64 -> buf.double
            else -> buf.float.toDouble()
        }
    }

    fun hexOf(bytes: ByteArray): String =
        bytes.reversed().joinToString("") { "%02X".format(it) }

    private fun SymbolNode.isCompositeNode(): Boolean =
        (encoding.equals("composite", ignoreCase = true) || members.isNotEmpty()) && !isPointer

    /** 支持在实时监视中按字节宽度手动切换的展示/解码格式。 */
    fun supportedFormatOverrides(size: Int): List<Pair<String, String>> = when (size) {
        1 -> listOf("I8" to "int8_t (I8)", "U8" to "uint8_t (U8)", "BOOL" to "bool", "HEX" to "十六进制 (Hex)")
        2 -> listOf("I16" to "int16_t (I16)", "U16" to "uint16_t (U16)", "HEX" to "十六进制 (Hex)")
        8 -> listOf("F64" to "double (F64)", "I64" to "int64_t (I64)", "U64" to "uint64_t (U64)", "HEX" to "十六进制 (Hex)")
        else -> listOf("F32" to "float (F32)", "I32" to "int32_t (I32)", "U32" to "uint32_t (U32)", "HEX" to "十六进制 (Hex)")
    }

    fun overrideDisplayType(baseTypeName: String, formatOverride: String?): String = when (formatOverride?.uppercase()) {
        "F32" -> "float"
        "F64" -> "double"
        "I8" -> "int8_t"
        "U8" -> "uint8_t"
        "I16" -> "int16_t"
        "U16" -> "uint16_t"
        "I32" -> "int32_t"
        "U32" -> "uint32_t"
        "I64" -> "int64_t"
        "U64" -> "uint64_t"
        "BOOL" -> "bool"
        "HEX" -> "$baseTypeName [Hex]"
        else -> baseTypeName
    }

    fun effectiveEncoding(node: SymbolNode, formatOverride: String?): String = when (formatOverride?.uppercase()) {
        "F32", "F64" -> "float"
        "I8", "I16", "I32", "I64" -> "signed"
        "U8", "U16", "U32", "U64", "HEX" -> "unsigned"
        "BOOL" -> "bool"
        else -> node.encoding
    }

    private fun formatWithOverride(bytes: ByteArray, nodeSize: Int, formatOverride: String): String {
        if (bytes.isEmpty()) return ""
        val n = bytes.size.coerceAtMost(nodeSize.coerceAtLeast(1))
        val slice = if (n == bytes.size) bytes else bytes.copyOf(n)
        return when (formatOverride.uppercase()) {
            "HEX" -> "0x" + hexOf(slice)
            "BOOL" -> if ((slice[0].toInt() and 0xFF) != 0) "true" else "false"
            "F32" -> ValueFormat.F32.decode(padBytes(slice, 4)).toString()
            "F64" -> decoder64(ValueFormat.F64, slice).toString()
            "I8" -> slice[0].toInt().toString()
            "U8" -> (slice[0].toInt() and 0xFF).toString()
            "I16" -> ByteBuffer.wrap(padBytes(slice, 2)).order(ByteOrder.LITTLE_ENDIAN).short.toString()
            "U16" -> ByteBuffer.wrap(padBytes(slice, 2)).order(ByteOrder.LITTLE_ENDIAN).short.let { (it.toInt() and 0xFFFF).toString() }
            "I32" -> ByteBuffer.wrap(padBytes(slice, 4)).order(ByteOrder.LITTLE_ENDIAN).int.toString()
            "U32" -> ByteBuffer.wrap(padBytes(slice, 4)).order(ByteOrder.LITTLE_ENDIAN).int.let { (it.toLong() and 0xFFFFFFFFL).toString() }
            "I64" -> ByteBuffer.wrap(padBytes(slice, 8)).order(ByteOrder.LITTLE_ENDIAN).long.toString()
            "U64" -> ByteBuffer.wrap(padBytes(slice, 8)).order(ByteOrder.LITTLE_ENDIAN).long.let { java.lang.Long.toUnsignedString(it) }
            else -> "0x" + hexOf(slice)
        }
    }

    private fun padBytes(bytes: ByteArray, size: Int): ByteArray {
        if (bytes.size >= size) return bytes
        val padded = ByteArray(size)
        System.arraycopy(bytes, 0, padded, 0, bytes.size)
        return padded
    }
}
