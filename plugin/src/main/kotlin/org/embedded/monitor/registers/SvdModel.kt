package org.embedded.monitor.registers

/**
 * CMSIS-SVD 外设与寄存器模型。
 * 对齐 software_ref 中的 SvdDeviceView 与 SvdNodeView 架构。
 */
data class SvdDevice(
    val name: String,
    val description: String? = null,
    val peripherals: List<SvdPeripheral> = emptyList(),
)

data class SvdPeripheral(
    val name: String,
    val description: String? = null,
    val groupName: String? = null,
    val baseAddress: Long,
    val registers: List<SvdRegister> = emptyList(),
)

data class SvdRegister(
    val name: String,
    val description: String? = null,
    val address: Long, // 真实绝对物理内存地址 = peripheral.baseAddress + addressOffset
    val addressOffset: Long = 0,
    val size: Int = 4, // 字节数（一般为 4，即 32 位）
    val access: String? = null, // "read-only", "write-only", "read-write", "RO", "WO", "RW"
    val resetValue: Long? = null,
    val fields: List<SvdField> = emptyList(),
    val path: String, // 唯一树路径，如 "GPIOA/MODER"
    val readAction: String? = null,
    val writeAction: SvdWriteAction = SvdWriteAction.MODIFY,
    val writeConstraint: SvdWriteConstraint? = null,
    val unresolvedInheritance: Boolean = false,
)

data class SvdField(
    val name: String,
    val description: String? = null,
    val bitOffset: Int,
    val bitWidth: Int,
    val access: String? = null,
    val enums: List<Pair<Long, String>> = emptyList(), // 枚举值 -> 符号常量名
    val readAction: String? = null,
    val writeAction: SvdWriteAction? = null,
    val writeConstraint: SvdWriteConstraint? = null,
    val writeEnums: List<Long> = enums.map { it.first },
    val unresolvedInheritance: Boolean = false,
) {
    val bitsText: String
        get() = if (bitWidth <= 1) "[$bitOffset]" else "[${bitOffset + bitWidth - 1}:$bitOffset]"

    /** 从 32/64 位寄存器原始数值中提取本位域的值 */
    fun extractValue(regValue: Long): Long {
        val mask = if (bitWidth >= 64) -1L else (1L shl bitWidth) - 1L
        return (regValue ushr bitOffset) and mask
    }

    /** 匹配本位域当前数值对应的枚举符号名（若有定义） */
    fun enumName(regValue: Long): String? {
        val v = extractValue(regValue)
        return enums.firstOrNull { it.first == v }?.second
    }
}

enum class SvdWriteAction(val xml: String, val label: String) {
    MODIFY("modify", "写入数值"),
    ONE_TO_CLEAR("oneToClear", "写 1 清零"),
    ONE_TO_SET("oneToSet", "写 1 置位"),
    ONE_TO_TOGGLE("oneToToggle", "写 1 翻转"),
    ZERO_TO_CLEAR("zeroToClear", "写 0 清零"),
    ZERO_TO_SET("zeroToSet", "写 0 置位"),
    ZERO_TO_TOGGLE("zeroToToggle", "写 0 翻转"),
    CLEAR("clear", "任意写入均清零"),
    SET("set", "任意写入均置位"),
    UNKNOWN("", "未知写入语义");

    internal val activeLow: Boolean
        get() = this == ZERO_TO_CLEAR || this == ZERO_TO_SET || this == ZERO_TO_TOGGLE
    internal val unconditional: Boolean get() = this == CLEAR || this == SET

    companion object {
        internal fun parse(value: String): SvdWriteAction =
            entries.firstOrNull { it.xml == value } ?: UNKNOWN
    }
}

data class SvdWriteConstraint(
    val minimum: ULong? = null,
    val maximum: ULong? = null,
    val useEnumeratedValues: Boolean = false,
    val writeAsRead: Boolean = false,
)
