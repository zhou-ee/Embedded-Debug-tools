package org.embedded.monitor.agent

import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.watch.WatchExpressionParser

/** 用当前 ELF 与当前指针值定位通道；不使用上个固件的绝对地址。 */
object ScopeTargetResolver {
    fun binding(name: String, address: Long, savedExpression: String = "", fixedAddress: Boolean = false): String? {
        // 旧配置没有绑定类型；SVD 外设/内核寄存器始终是固定 MMIO 地址。
        if (fixedAddress || (savedExpression.isBlank() &&
                (address in 0x4000_0000L..0x5FFF_FFFFL || address in 0xE000_0000L..0xE00F_FFFFL))) return null
        return savedExpression.takeIf { it.isNotBlank() } ?: expression(name)
    }

    fun expression(name: String): String? = name.takeIf {
        WatchExpressionParser.isMemberChain(it.replace("->", "."))
    }

    internal fun indexSymbols(variables: List<SymbolNode>): Map<String, SymbolNode> = buildMap {
        // Match LiveWatch's first-symbol lookup for same-named ELF statics.
        variables.forEach { putIfAbsent(it.name, it) }
    }

    internal sealed interface Layout {
        data object Missing : Layout
        data object Unknown : Layout

        data class Found(val symbol: SymbolNode, val pointerOffsets: List<Long>) : Layout {
            fun address(readPointer: (Long) -> Long?): Long? {
                var base = 0L
                for (offset in pointerOffsets) {
                    val pointer = base + offset
                    if (pointer !in 0x1000L..0xFFFF_FFFCL) return null
                    base = readPointer(pointer)?.takeIf { it in 0x1000L..0xFFFF_FFFFL } ?: return null
                }
                val address = base + symbol.address
                return address.takeIf {
                    it in 0x1000L..0xFFFF_FFFFL && symbol.size > 0 && it + symbol.size <= 0x1_0000_0000L
                }
            }
        }
    }

    internal fun layout(
        expression: String,
        variables: Map<String, SymbolNode>,
        incompleteRoots: Set<String> = emptySet(),
    ): Layout {
        val tokens = WatchExpressionParser.splitMemberPath(expression)
        val rootLength = (tokens.size downTo 1).firstOrNull { tokens.take(it).joinToString(".") in variables }
            ?: return Layout.Missing
        val name = tokens.take(rootLength).joinToString(".")
        var node = variables.getValue(name)
        val offsets = mutableListOf<Long>()
        for (index in rootLength until tokens.size) {
            if (node.isPointer) offsets.add(node.address)
            val member = tokens[index].removeSurrounding("[", "]")
            node = node.members.firstOrNull { it.name.removeSurrounding("[", "]") == member }
                ?: return if (name in incompleteRoots) Layout.Unknown else Layout.Missing
        }
        if (expression.trim().startsWith("*")) {
            if (!node.isPointer) return if (name in incompleteRoots) Layout.Unknown else Layout.Missing
            offsets.add(node.address)
            node = node.copy(address = 0, size = node.pointeeSize, encoding = node.pointeeEncoding, isPointer = false)
        }
        return Layout.Found(node, offsets)
    }

    fun resolve(expression: String, variables: List<SymbolNode>, readPointer: (Long) -> Long?): SymbolNode? {
        val layout = layout(expression, indexSymbols(variables)) as? Layout.Found ?: return null
        return layout.address(readPointer)?.let { layout.symbol.copy(address = it) }
    }

    internal fun rebind(
        channel: ScopeVariable,
        layout: Layout,
        removeMissing: Boolean,
        address: Long?,
    ): ScopeVariable? {
        if (channel.expression == null) return channel
        if (layout == Layout.Missing && removeMissing) return null
        if (layout !is Layout.Found) return if (channel.resolved) channel.copy(resolved = false) else channel

        val symbol = layout.symbol
        if (symbol.size !in listOf(1, 2, 4, 8) || symbol.encoding == "composite") {
            return if (channel.resolved) channel.copy(resolved = false) else channel
        }

        val manual = channel.formatOverride && channel.format.byteSize == symbol.size
        val format = if (manual) channel.format else ValueFormat.fromEncoding(symbol.encoding, symbol.size)
        val nextAddress = address ?: channel.address
        val resolved = address != null
        if (channel.address == nextAddress && channel.size == symbol.size && channel.format == format &&
            channel.resolved == resolved && channel.formatOverride == manual
        ) return channel
        return channel.copy(
            address = nextAddress,
            size = symbol.size,
            format = format,
            resolved = resolved,
            formatOverride = manual,
        )
    }
}
