package org.embedded.monitor.agent

import java.awt.Color
import org.embedded.monitor.core.ScopeVariable
import org.embedded.monitor.core.ValueFormat
import org.embedded.monitor.settings.PersistedScopeChannel
import org.embedded.monitor.core.SCOPE_LANE_COUNT
import org.embedded.monitor.watch.WatchExpressionParser

internal typealias ElfSymbolsByName = Map<String, List<SymbolNode>>

/** 用当前 ELF 与当前指针值定位通道；不使用上个固件的绝对地址。 */
object ScopeTargetResolver {
    internal fun restoreChannels(saved: List<PersistedScopeChannel>, nextId: () -> Long): Pair<List<ScopeVariable>, Long?> {
        val restored = saved.map { channel ->
            val expression = binding(channel.name, channel.address, channel.expression, channel.fixedAddress)
            ScopeVariable(
                name = channel.name,
                address = channel.address,
                size = channel.size,
                format = runCatching { ValueFormat.valueOf(channel.format) }.getOrDefault(ValueFormat.U32),
                colorIndex = channel.colorIndex,
                visible = channel.visible,
                customColor = channel.customColorRgb.takeUnless { it == -1 }?.let { Color(it, true) },
                expression = expression,
                resolved = expression == null,
                channelId = nextId(),
                formatOverride = channel.formatOverride,
                declarationFile = channel.declarationFile.ifBlank { null },
                displayLane = channel.displayLane.coerceIn(1, SCOPE_LANE_COUNT),
            ) to channel.useAsXAxis
        }.groupBy { (channel, _) ->
            channel.expression?.let { it to channel.declarationFile?.replace('\\', '/') } ?: channel.address
        }.values.map { duplicates -> duplicates.firstOrNull { it.second } ?: duplicates.first() }
        return restored.map { it.first } to restored.singleOrNull { it.second }?.first?.channelId
    }

    fun binding(name: String, address: Long, savedExpression: String = "", fixedAddress: Boolean = false): String? {
        // 旧配置没有绑定类型；SVD 外设/内核寄存器始终是固定 MMIO 地址。
        if (fixedAddress || (savedExpression.isBlank() &&
                (address in 0x4000_0000L..0x5FFF_FFFFL || address in 0xE000_0000L..0xE00F_FFFFL))) return null
        return savedExpression.takeIf { it.isNotBlank() } ?: expression(name)
    }

    fun expression(name: String): String? = name.takeIf {
        WatchExpressionParser.isMemberChain(it.replace("->", "."))
    }

    internal fun indexSymbols(variables: List<SymbolNode>): ElfSymbolsByName = variables.groupBy { it.name }

    internal fun sameDeclarationFile(first: String?, second: String?): Boolean =
        first?.replace('\\', '/') == second?.replace('\\', '/')

    internal sealed interface Layout {
        data object Missing : Layout
        data object Unknown : Layout
        data class Ambiguous(val name: String, val inherited: Boolean = false) : Layout {
            val message: String get() = if (inherited) "成员「$name」有多个候选，请从符号树选择具体的基类成员"
                else "符号「$name」有多个候选，请从符号树选择声明，或指定地址"
        }

        data class Found(val symbol: SymbolNode, val pointerOffsets: List<Long>, val declarationFile: String?) : Layout {
            val isSampleable: Boolean get() = symbol.size in listOf(1, 2, 4, 8) && symbol.encoding != "composite"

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

    // 与 elf-info 一致，直接成员遮蔽继承成员。保留旧版平铺的路径，多个匹配时拒绝猜测地址。
    private fun SymbolNode.matchingMembers(member: String): Sequence<SymbolNode> = sequence {
        val direct = members.firstOrNull { it.name.removeSurrounding("[", "]") == member }
        if (direct != null) {
            yield(direct)
        } else {
            for (child in members) {
                if (!child.isPointer && (child.isBaseClass || child.name.isEmpty() ||
                        child.name == "<anon>" || child.name == "anon")) {
                    yieldAll(child.matchingMembers(member))
                }
            }
        }
    }

    internal fun layout(
        expression: String,
        variables: ElfSymbolsByName,
        incompleteRoots: Set<String> = emptySet(),
        declarationFile: String? = null,
    ): Layout {
        val tokens = WatchExpressionParser.splitMemberPath(expression)
        val rootLength = (tokens.size downTo 1).firstOrNull { tokens.take(it).joinToString(".") in variables }
            ?: return Layout.Missing
        val name = tokens.take(rootLength).joinToString(".")
        val roots = variables.getValue(name)
        val candidates = (if (declarationFile == null) roots else roots.filter {
            sameDeclarationFile(it.declFile, declarationFile)
        }).distinctBy { it.address }
        if (candidates.isEmpty()) {
            return if (roots.any { it.declFile == null }) Layout.Unknown else Layout.Missing
        }
        if (candidates.size > 1) return Layout.Ambiguous(name)
        var node = candidates.single()
        val matchedFile = node.declFile
        val failure = if (name in incompleteRoots) Layout.Unknown else Layout.Missing
        val offsets = mutableListOf<Long>()
        for (index in rootLength until tokens.size) {
            if (node.isPointer) offsets.add(node.address)
            val member = tokens[index].removeSurrounding("[", "]")
            // 指针数组视图沿用原指针的动态绑定，不缓存添加通道时的地址。
            if (node.isPointer && tokens[index].startsWith("[") && node.members.none { it.name.startsWith("[") }) {
                val element = member.toIntOrNull()?.takeIf { it in 0 until node.arrayLimit } ?: return failure
                node = node.pointerElement(element)
                continue
            }
            val matches = node.matchingMembers(member).iterator()
            if (!matches.hasNext()) return failure
            node = matches.next()
            if (matches.hasNext()) return Layout.Ambiguous(member, inherited = true)
        }
        if (expression.trim().startsWith("*")) {
            if (!node.isPointer) return failure
            offsets.add(node.address)
            node = node.copy(address = 0, size = node.pointeeSize, encoding = node.pointeeEncoding, isPointer = false)
        }
        return Layout.Found(node, offsets, matchedFile)
    }

    fun resolve(expression: String, variables: List<SymbolNode>, readPointer: (Long) -> Long?): SymbolNode? {
        val layout = layout(expression, indexSymbols(variables)) as? Layout.Found ?: return null
        return layout.address(readPointer)?.let { layout.symbol.atAddress(it) }
    }

    internal fun resolvePointerPass(layouts: List<Layout.Found>, readPointer: (Long) -> Long?): List<Long?> {
        val reads = HashMap<Long, Long?>()
        return layouts.map { layout ->
            layout.address { address ->
                if (address !in reads) reads[address] = readPointer(address)
                reads[address]
            }
        }
    }

    internal fun rebind(
        channel: ScopeVariable,
        layout: Layout,
        removeMissing: Boolean,
        address: Long?,
    ): ScopeVariable? {
        if (channel.expression == null) return channel
        if (layout == Layout.Missing && removeMissing) return null
        if (layout !is Layout.Found) {
            val issue = when {
                layout is Layout.Ambiguous -> layout.message
                layout == Layout.Unknown && channel.declarationFile != null -> "当前 ELF 无法确认原始声明"
                else -> null
            }
            return if (channel.resolved || issue != channel.bindingIssue) {
                channel.copy(resolved = false, bindingIssue = issue)
            } else channel
        }

        val symbol = layout.symbol
        if (!layout.isSampleable) {
            return if (channel.resolved) channel.copy(resolved = false) else channel
        }

        val manual = channel.formatOverride && channel.format.byteSize == symbol.size
        val format = if (manual) channel.format else ValueFormat.fromEncoding(symbol.encoding, symbol.size)
        val nextAddress = address ?: channel.address
        val resolved = address != null
        val declarationFile = channel.declarationFile?.let { layout.declarationFile ?: it }
        if (channel.address == nextAddress && channel.size == symbol.size && channel.format == format &&
            channel.resolved == resolved && channel.formatOverride == manual && channel.declarationFile == declarationFile &&
            channel.bindingIssue == null
        ) return channel
        return channel.copy(
            address = nextAddress,
            size = symbol.size,
            format = format,
            resolved = resolved,
            formatOverride = manual,
            declarationFile = declarationFile,
            bindingIssue = null,
        )
    }
}
