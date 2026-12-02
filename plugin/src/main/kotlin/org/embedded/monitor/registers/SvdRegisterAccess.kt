package org.embedded.monitor.registers

/** Side effects apply to the physical register, including when an SVD gives it several names. */
internal class SvdRegisterReadPolicy(registers: List<SvdRegister> = emptyList()) {
    private val restricted = registers.filter { !it.canRead || it.hasReadEffect }
        .filter { it.size > 0 }.sortedBy { it.address }
    private val maximumEnds = LongArray(restricted.size).apply {
        var end = Long.MIN_VALUE
        for ((index, register) in restricted.withIndex()) {
            end = maxOf(end, register.address + register.size)
            this[index] = end
        }
    }

    fun mayPoll(register: SvdRegister): Boolean = register.canRead && !requiresExplicitRead(register)

    fun requiresExplicitRead(register: SvdRegister): Boolean {
        if (register.hasReadEffect) return true
        val end = register.address + register.size
        var low = 0
        var high = restricted.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (restricted[middle].address < end) low = middle + 1 else high = middle
        }
        return low > 0 && maximumEnds[low - 1] > register.address
    }

    data class Block(val address: Long, val width: Int, var count: Int, val registers: MutableList<SvdRegister>)

    fun plan(registers: List<SvdRegister>, explicit: Boolean = false): List<Block> {
        val targets = if (explicit) listOfNotNull(registers.singleOrNull()?.takeIf { it.canRead })
            else registers.filter(::mayPoll).sortedBy { it.address }
        val blocks = mutableListOf<Block>()
        for (register in targets) {
            val last = blocks.lastOrNull()
            if (last != null && last.width == register.size && last.count * last.width < 1024 &&
                register.address == last.address + last.count * last.width
            ) {
                last.count++
                last.registers.add(register)
            } else blocks.add(Block(register.address, register.size, 1, mutableListOf(register)))
        }
        return blocks
    }
}

private fun String?.readable(): Boolean = when (this?.lowercase()) {
    null, "read-only", "read-write", "read-writeonce", "ro", "rw" -> true
    else -> false
}

private fun String?.writable(): Boolean = when (this?.lowercase()) {
    null, "write-only", "writeonce", "read-write", "read-writeonce", "wo", "rw" -> true
    else -> false
}

private fun widthMask(bits: Int): ULong =
    if (bits == 64) ULong.MAX_VALUE else (1UL shl bits) - 1UL

private fun SvdField.mask(registerBits: Int): ULong {
    if (bitOffset !in 0 until registerBits || bitWidth !in 1..(registerBits - bitOffset)) return 0UL
    return widthMask(bitWidth) shl bitOffset
}

internal val SvdRegister.validAccessWidth: Boolean
    get() = size in listOf(1, 2, 4, 8) && address in 0x1000..(0x1_0000_0000L - size) &&
        address % size == 0L && !unresolvedInheritance && fields.none {
            it.unresolvedInheritance || it.mask(size * 8) == 0UL
        }

internal val SvdRegister.canRead: Boolean
    get() = validAccessWidth && access.readable() && fields.fold(0UL) { mask, field ->
        if ((field.access ?: access).readable()) mask else mask or field.mask(size * 8)
    } != widthMask(size * 8)

internal val SvdRegister.hasReadEffect: Boolean
    get() = readAction != null || fields.any { it.readAction != null }

internal fun SvdRegister.canReadField(field: SvdField): Boolean = canRead && (field.access ?: access).readable()

/** Whole-register writes use a bus value. Field writes express the value or the bits to affect. */
internal class SvdRegisterWrite(private val register: SvdRegister) {
    private val bits = register.size * 8
    private val fullMask = if (bits in 1..64) widthMask(bits) else 0UL
    private data class Region(
        val mask: ULong, val field: SvdField?, val action: SvdWriteAction,
        val writable: Boolean, val readable: Boolean,
    )

    private val regions = buildList {
        var covered = 0UL
        for (field in register.fields) {
            val mask = field.mask(bits)
            covered = covered or mask
            val access = field.access ?: register.access
            add(Region(mask, field, field.writeAction ?: register.writeAction, access.writable(), access.readable()))
        }
        val remainder = fullMask and covered.inv()
        if (remainder != 0UL) {
            add(Region(remainder, null, register.writeAction, register.access.writable(), register.access.readable()))
        }
    }
    private val writableMask = regions.filter { it.writable }.fold(0UL) { mask, region -> mask or region.mask }

    val problem: String? = when {
        !register.validAccessWidth -> "SVD 访问宽度、地址或继承信息无效"
        !register.access.writable() || writableMask == 0UL -> "SVD 不允许写入此寄存器"
        regions.any { it.writable && it.action == SvdWriteAction.UNKNOWN } -> "SVD 包含未知的写入语义"
        register.writeConstraint?.writeAsRead == true || regions.any {
            it.writable && it.field?.writeConstraint?.writeAsRead == true
        } -> "SVD 要求按最后一次读取值写入，此处无法验证该条件"
        register.writeConstraint?.useEnumeratedValues == true -> "SVD 要求寄存器使用枚举写入，但寄存器没有可用的写入枚举"
        else -> null
    }

    val effects: List<String> get() = regions.filter { it.writable && it.action != SvdWriteAction.MODIFY }
        .map { "${it.field?.name ?: register.name} ${it.action.label}" }

    fun defaultWord(current: ULong?): ULong = regions.filter { it.writable }.fold(0UL) { value, region ->
        val fill = when {
            region.action.activeLow -> region.mask
            region.action == SvdWriteAction.MODIFY && region.readable -> (current ?: 0UL) and region.mask
            else -> 0UL
        }
        value or fill
    }

    fun validateWord(input: ULong): ULong {
        check(problem == null) { problem.orEmpty() }
        require(input and fullMask == input) { "写入值超出 ${bits} 位范围" }
        val word = input and writableMask
        validate(register.name, register.writeConstraint, word, emptyList())
        for (region in regions) {
            val field = region.field?.takeIf { region.writable } ?: continue
            validate(field.name, field.writeConstraint, (word and region.mask) shr field.bitOffset, field.writeEnums)
        }
        return word
    }

    fun fieldProblem(field: SvdField, canPoll: Boolean): String? {
        if (problem != null) return problem
        val selected = regions.singleOrNull { it.field == field } ?: return "位域无效"
        if (!selected.writable) return "位域只读"
        if (regions.any { it !== selected && it.mask and selected.mask != 0UL }) return "位域与其他字段重叠"
        val others = regions.filter { it !== selected && it.writable }
        if (others.any { it.action.unconditional }) return "写入会同时触发其他位域"
        if (others.any { it.action == SvdWriteAction.MODIFY && (!it.readable || !canPoll) }) {
            return "无法安全读取并保留其他可写位"
        }
        return null
    }

    fun needsCurrentForField(field: SvdField): Boolean =
        regions.any { it.field != field && it.writable && it.action == SvdWriteAction.MODIFY }

    /** Verify only declared, readable ordinary-write bits. Status/command/reserved bits may change independently. */
    fun verificationMask(field: SvdField?, canPoll: Boolean): ULong {
        if (!canPoll || problem != null) return 0UL
        return regions.filter {
            it.writable && it.readable && it.action == SvdWriteAction.MODIFY &&
                it.field?.writeConstraint?.writeAsRead != true &&
                (if (field != null) it.field == field else it.field != null || register.fields.isEmpty())
        }.fold(0UL) { mask, region -> mask or region.mask }
    }

    fun wordForField(field: SvdField, value: ULong, current: ULong?, canPoll: Boolean): ULong {
        val restriction = fieldProblem(field, canPoll)
        check(restriction == null) { restriction.orEmpty() }
        require(value <= widthMask(field.bitWidth)) { "位域值超出 ${field.bitWidth} 位范围" }
        check(!needsCurrentForField(field) || current != null) { "无法取得其他可写位的最新值" }
        val region = regions.single { it.field == field }
        val fieldValue = if (region.action.activeLow) value.inv() and widthMask(field.bitWidth) else value
        val word = (defaultWord(current) and region.mask.inv()) or (fieldValue shl field.bitOffset)
        return validateWord(word)
    }

    private fun validate(name: String, constraint: SvdWriteConstraint?, value: ULong, enums: List<Long>) {
        if (constraint == null) return
        require((constraint.minimum?.let { value >= it } ?: true) &&
            (constraint.maximum?.let { value <= it } ?: true)) { "$name 超出 SVD 允许的写入范围" }
        require(!constraint.useEnumeratedValues || enums.any { it.toULong() == value }) {
            "$name 只接受 SVD 定义的写入枚举值"
        }
    }
}
