package org.embedded.monitor.registers

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 高性能 CMSIS-SVD 规范 XML 解析器。
 * 支持：
 * 1. 外设、寄存器与位域完整层级；
 * 2. derivedFrom 外设与寄存器继承；
 * 3. dim/dimIncrement/dimIndex 数组寄存器自动展开；
 * 4. cluster 嵌套寄存器块；
 * 5. bitRange、bitOffset/bitWidth、lsb/msb 等多种位域语法；
 * 6. enumeratedValues 枚举值与符号名映射；
 * 7. 十六进制（0x.../#...）与十进制灵活数字解析。
 */
object SvdParser {

    /** dim 展开单项上限：防御畸形/恶意 SVD 的 OOM。 */
    private const val MAX_DIM_EXPAND = 4096
    private const val MAX_EXPANDED_NODES = 100_000
    private const val MAX_CLUSTER_DEPTH = 64

    private class ExpansionBudget {
        private var remaining = MAX_EXPANDED_NODES

        fun reserve(count: Int) {
            require(count <= remaining) { "SVD exceeds the limit of $MAX_EXPANDED_NODES expanded clusters and registers." }
            remaining -= count
        }
    }

    /** dimIncrement 上限（字节），防御地址算术溢出。 */
    private const val MAX_DIM_INCREMENT = 0x1000_0000L

    fun parse(file: File): SvdDevice {
        return file.inputStream().use { parse(it) }
    }

    fun parse(inputStream: InputStream): SvdDevice {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            // SVD 会被自动定位器从工程目录拾取，属不可信输入：核心 DTD/XXE 防护逐项启用且 fail-closed，
            // 避免单条 feature 不支持导致后续全部安全设置被跳过
            setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "") }
            runCatching { setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "") }
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(inputStream)
        val root = doc.documentElement

        val deviceName = root.childText("name") ?: "UnknownDevice"
        val deviceDesc = root.childText("description")

        val peripherals = root.childElements("peripherals").firstOrNull()?.childElements("peripheral")
            ?: root.childElements("peripheral")
        val declarations = Declarations(peripherals)
        val deviceDefaults = RegisterDefaults().with(root)
        val budget = ExpansionBudget()
        return SvdDevice(deviceName, deviceDesc, peripherals.mapNotNull { peripheral ->
            val name = peripheral.childText("name") ?: return@mapNotNull null
            val resolved = declarations.resolve(peripheral)
            val baseAddress = resolved.text("baseAddress")?.let(::parseAddress)
            val base = baseAddress ?: 0L
            val definition = Definition(resolved.layers, resolved.complete && baseAddress != null)
            val registers = mutableListOf<SvdRegister>()
            parseRegisterNodes(definition, base, base, name, deviceDefaults, declarations, registers, budget, depth = 0)
            SvdPeripheral(name, definition.text("description"), definition.text("groupName"), base,
                registers.sortedBy { it.address })
        }.sortedBy { it.name })
    }

    private data class RegisterDefaults(
        val bits: Long = 32,
        val access: String? = null,
        val reset: Long? = null,
    ) {
        fun with(element: Element) = RegisterDefaults(
            element.childText("size")?.let(::parseNumber) ?: bits,
            element.childText("access") ?: access,
            element.childText("resetValue")?.let(::parseNumber) ?: reset,
        )
    }

    private class Definition(val layers: List<Element>, val complete: Boolean) {
        fun text(name: String): String? = layers.firstNotNullOfOrNull { it.childText(name) }
        fun children(list: (Element) -> List<Element>): List<Element> {
            val nodes = linkedMapOf<String, Element>()
            for (layer in layers.asReversed()) {
                for (element in list(layer)) {
                    element.childText("name")?.let { nodes[it] = element }
                }
            }
            return nodes.values.toList()
        }
        fun defaults(parent: RegisterDefaults): RegisterDefaults =
            layers.asReversed().fold(parent) { defaults, layer -> defaults.with(layer) }
        fun writeConstraint(): SvdWriteConstraint? {
            val item = layers.firstNotNullOfOrNull { it.childElements("writeConstraint").firstOrNull() }
                ?: return null
            val range = item.childElements("range").firstOrNull()
            val minimum = range?.childText("minimum")?.let(::parseUnsigned)
            val maximum = range?.childText("maximum")?.let(::parseUnsigned)
            return SvdWriteConstraint(minimum, maximum,
                item.childText("useEnumeratedValues").isTrue(),
                item.childText("writeAsRead").isTrue() || (range != null && (minimum == null || maximum == null)))
        }
    }

    private class Declarations(peripherals: List<Element>) {
        private val elements = mutableMapOf<String, Element>()
        private val paths = java.util.IdentityHashMap<Element, String>()

        init {
            peripherals.forEach { index(it, "") }
        }

        private fun index(element: Element, parent: String, depth: Int = 0) {
            require(depth <= MAX_CLUSTER_DEPTH + 2) { "SVD declaration nesting exceeds the supported depth." }
            val name = element.childText("name") ?: return
            val key = if (parent.isEmpty()) name else "$parent.$name"
            elements[key] = element
            paths[element] = key
            val children = when (element.tagName) {
                "register" -> element.childElements("fields").firstOrNull()?.childElements("field").orEmpty()
                "peripheral", "cluster" -> registerNodes(element)
                else -> emptyList()
            }
            children.forEach { index(it, key, depth + 1) }
        }

        fun resolve(element: Element): Definition {
            val layers = mutableListOf<Element>()
            val visited = mutableSetOf<Element>()
            var next = element
            while (visited.add(next)) {
                layers.add(next)
                val reference = next.getAttribute("derivedFrom").ifBlank { next.childText("derivedFrom").orEmpty() }
                if (reference.isBlank()) return Definition(layers, true)
                val scope = paths[next].orEmpty().substringBeforeLast('.', "")
                val parents = generateSequence(scope.takeIf { it.isNotEmpty() }) {
                    it.substringBeforeLast('.', "").takeIf(String::isNotEmpty)
                }
                val candidates = parents.map { "$it.$reference" } + sequenceOf(reference)
                next = candidates.mapNotNull { elements[it] }.firstOrNull { it.tagName == element.tagName }
                    ?: break
            }
            return Definition(layers, false)
        }
    }

    private fun registerNodes(element: Element): List<Element> =
        (element.childElements("registers").firstOrNull() ?: element).childElements()
            .filter { it.tagName == "register" || it.tagName == "cluster" }

    private fun parseRegisterNodes(
        parent: Definition, peripheralBase: Long, base: Long, path: String,
        inherited: RegisterDefaults, declarations: Declarations, out: MutableList<SvdRegister>,
        budget: ExpansionBudget, depth: Int,
    ) {
        require(depth <= MAX_CLUSTER_DEPTH) { "SVD cluster nesting exceeds $MAX_CLUSTER_DEPTH levels." }
        for (node in parent.children(::registerNodes)) {
            val resolved = declarations.resolve(node)
            val offsetText = resolved.text("addressOffset")
            val addressOffset = offsetText?.let(::parseAddress)
            val definition = Definition(resolved.layers, parent.complete && resolved.complete &&
                (offsetText == null || addressOffset != null))
            val name = definition.text("name") ?: continue
            val offset = addressOffset ?: 0L
            val defaults = definition.defaults(inherited)
            val count = parseNumber(definition.text("dim")).coerceIn(0, MAX_DIM_EXPAND.toLong()).toInt().coerceAtLeast(1)
            budget.reserve(count)
            if (node.tagName == "cluster") {
                val increment = (definition.text("dimIncrement")?.let(::parseNumber) ?: 0L)
                    .coerceIn(0, MAX_DIM_INCREMENT)
                val indices = resolveDimIndices(definition.text("dimIndex"), count)
                for (i in 0 until count) {
                    val expanded = if (count == 1 && definition.text("dim") == null) name
                        else formatDimName(name, indices.getOrElse(i) { i.toString() })
                    parseRegisterNodes(
                        definition,
                        peripheralBase,
                        base + offset + i * increment,
                        "$path/$expanded",
                        defaults,
                        declarations,
                        out,
                        budget,
                        depth + 1,
                    )
                }
                continue
            }
            val size = if (defaults.bits in 1..64) ((defaults.bits + 7) / 8).toInt() else 0
            val fields = definition.children { it.childElements("fields").firstOrNull()?.childElements("field").orEmpty() }
                .mapNotNull { parseField(declarations.resolve(it)) }.sortedBy { it.bitOffset }
            val increment = (definition.text("dimIncrement")?.let(::parseNumber) ?: size.toLong())
                .coerceIn(0, MAX_DIM_INCREMENT)
            val indices = resolveDimIndices(definition.text("dimIndex"), count)
            for (i in 0 until count) {
                val expanded = if (count == 1 && definition.text("dim") == null) name
                    else formatDimName(name, indices.getOrElse(i) { i.toString() })
                val address = base + offset + i * increment
                out.add(SvdRegister(expanded, definition.text("description"), address, address - peripheralBase,
                    size, defaults.access, defaults.reset, fields, "$path/$expanded",
                    definition.text("readAction"), definition.text("modifiedWriteValues")?.let(SvdWriteAction::parse)
                        ?: SvdWriteAction.MODIFY,
                    definition.writeConstraint(), !definition.complete))
            }
        }
    }

    private fun parseField(field: Definition): SvdField? {
        val name = field.text("name") ?: return null
        var bitOffset = 0
        var bitWidth = 1
        // A derived field can replace its base field's location using a different SVD notation.
        val location = field.layers.firstOrNull { node ->
            listOf("bitRange", "bitOffset", "lsb", "msb").any { node.childText(it) != null }
        }
        val bitRange = location?.childText("bitRange")
        if (bitRange != null) {
            val match = Regex("""\[(\d+)(?::(\d+))?\]""").matchEntire(bitRange)
            val msb = match?.groupValues?.get(1)?.toIntOrNull() ?: -1
            bitOffset = match?.groupValues?.get(2)?.toIntOrNull() ?: msb
            bitWidth = msb - bitOffset + 1
        } else if (location?.childText("bitOffset") != null) {
            bitOffset = parseNumber(field.text("bitOffset")).toInt()
            bitWidth = (field.text("bitWidth")?.let(::parseNumber) ?: 1).toInt()
        } else if (location != null) {
            bitOffset = parseNumber(field.text("lsb")).toInt()
            bitWidth = parseNumber(field.text("msb")).toInt() - bitOffset + 1
        }

        val enumGroups = field.layers.firstNotNullOfOrNull {
            it.childElements("enumeratedValues").takeIf(List<Element>::isNotEmpty)
        }.orEmpty()
        val enums = mutableListOf<Pair<Long, String>>()
        val writable = mutableListOf<Long>()
        for (group in enumGroups) {
            for (item in group.childElements("enumeratedValue")) {
                val enumName = item.childText("name") ?: continue
                val value = item.childText("value")?.let(::parseUnsigned)?.toLong() ?: continue
                enums.add(value to enumName)
                if (group.childText("usage") != "read") writable.add(value)
            }
        }
        return SvdField(name, field.text("description"), bitOffset, bitWidth, field.text("access"), enums,
            field.text("readAction"), field.text("modifiedWriteValues")?.let(SvdWriteAction::parse),
            field.writeConstraint(), writable, !field.complete)
    }

    private fun String?.isTrue(): Boolean = this == "true" || this == "1"

    private fun parseAddress(value: String): Long? = parseUnsigned(value)?.takeIf { it <= UInt.MAX_VALUE.toULong() }?.toLong()

    private fun parseUnsigned(value: String): ULong? {
        val trimmed = value.trim().replace("_", "")
        return when {
            trimmed.startsWith("0x", true) -> trimmed.drop(2).toULongOrNull(16)
            trimmed.startsWith("0b", true) -> trimmed.drop(2).toULongOrNull(2)
            trimmed.startsWith("#") -> trimmed.drop(1).toULongOrNull(2)
            else -> trimmed.toULongOrNull()
        }
    }

    private fun resolveDimIndices(dimIndexStr: String?, count: Int): List<String> {
        if (dimIndexStr.isNullOrBlank()) {
            return (0 until count).map { it.toString() }
        }
        val trimmed = dimIndexStr.trim()
        if (trimmed.contains(",")) {
            return trimmed.split(",").take(MAX_DIM_EXPAND).map { it.trim() }
        }
        val rangeMatch = Regex("""(\d+)-(\d+)""").find(trimmed)
        if (rangeMatch != null) {
            val start = rangeMatch.groupValues[1].toInt()
            val end = rangeMatch.groupValues[2].toInt()
            if (end >= start) {
                return (start..minOf(end, start + MAX_DIM_EXPAND - 1)).map { it.toString() }
            }
        }
        return (0 until count).map { it.toString() }
    }

    private fun formatDimName(template: String, index: String): String {
        return when {
            template.contains("[%s]") -> template.replace("[%s]", index)
            template.contains("[s]") -> template.replace("[s]", index)
            template.contains("%s") -> template.replace("%s", index)
            template.endsWith("[%s]") -> template.substring(0, template.length - 4) + index
            else -> template + index
        }
    }

    fun parseNumber(s: String?): Long {
        if (s.isNullOrBlank()) return 0L
        // SVD 二进制字面量："#0110" = 0b0110 = 6（此前直接删 '#' 当十进制解析，结果错误）
        val binLiteral = s.trim().startsWith("#")
        val clean = s.trim().replace("#", "").replace("_", "")
        return try {
            when {
                binLiteral -> clean.toLong(2)
                clean.startsWith("0x", ignoreCase = true) -> clean.substring(2).toULong(16).toLong()
                clean.startsWith("0b", ignoreCase = true) -> clean.substring(2).toLong(2)
                else -> clean.toLongOrNull() ?: clean.toLongOrNull(16) ?: 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun Element.childText(name: String): String? {
        val children = this.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE && n.nodeName == name) {
                return n.textContent?.trim()
            }
        }
        return null
    }

    private fun Element.childElements(name: String? = null): List<Element> {
        val out = mutableListOf<Element>()
        val children = this.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) {
                val elem = n as Element
                if (name == null || elem.tagName == name) {
                    out.add(elem)
                }
            }
        }
        return out
    }
}
