package org.embedded.monitor.agent

import java.io.File

/**
 * 当 ELF 缺乏 DWARF 调试信息（如 `MinSizeRel` / `Release` 无 `-g` 构建）时，
 * `elf-info` 只能从 `.symtab` 读取符号地址与字节大小，无法区分同为 4B 的
 * `float` / `int32_t` / `uint32_t` 或定长数组。
 *
 * 本解析器扫描工程目录的 C/C++ 头文件与源文件顶层/命名空间声明，按
 * **严格字节大小相等** 约束为 `(sym)` 兜底符号恢复真实类型与定长数组成员；
 * 对已拥有 DWARF 信息的符号绝不覆盖，遇到重名冲突也不猜测。
 */
object SymtabSourceTypeResolver {

    private val SOURCE_EXTENSIONS = setOf("h", "hpp", "hh", "hxx", "c", "cpp", "cc", "cxx")
    private val SKIP_DIRS = setOf(".git", ".idea", "build", "out", ".gradle", "node_modules", "target")
    private const val MAX_FILE_BYTES = 1024L * 1024L

    data class TypeSpec(
        val typeName: String,
        val encoding: String,
        val size: Int,
        val isPointer: Boolean = false,
        val pointeeType: String = "",
        val pointeeSize: Int = 0,
        val pointeeEncoding: String = "unsigned",
        val arrayLen: Int? = null,
        val elemTypeName: String = "",
        val elemEncoding: String = "",
        val elemSize: Int = 0,
    )

    private data class ParsedDecl(
        val qualifiedName: String,
        val shortName: String,
        val isExtern: Boolean,
        val spec: TypeSpec,
    )

    data class SourceTypeIndex(
        private val exactDefs: Map<Pair<String, Int>, TypeSpec?>,
        private val exactExterns: Map<Pair<String, Int>, TypeSpec?>,
        private val shortDefs: Map<Pair<String, Int>, TypeSpec?>,
        private val shortExterns: Map<Pair<String, Int>, TypeSpec?>,
    ) {
        fun lookup(symbolName: String, symbolSize: Int): TypeSpec? {
            if (symbolSize <= 0) return null
            val keyExact = symbolName to symbolSize
            exactDefs[keyExact]?.let { return it }
            if (keyExact in exactDefs) return null // 多定义冲突
            exactExterns[keyExact]?.let { return it }
            if (keyExact in exactExterns) return null

            val shortName = symbolName.substringAfterLast("::")
            val keyShort = shortName to symbolSize
            shortDefs[keyShort]?.let { return it }
            if (keyShort in shortDefs) return null
            return shortExterns[keyShort]
        }
    }

    fun isSymtabFallback(node: SymbolNode): Boolean =
        node.typeName.endsWith(" (sym)") || node.typeName.startsWith("sym (")

    fun enrich(roots: List<File>, nodes: List<SymbolNode>): List<SymbolNode> {
        if (nodes.none { isSymtabFallback(it) }) return nodes
        val index = buildIndex(roots)
        return nodes.map { enrichNode(it, index) }
    }

    fun enrichNode(node: SymbolNode, index: SourceTypeIndex): SymbolNode {
        if (!isSymtabFallback(node)) return node
        val spec = index.lookup(node.name, node.size) ?: return node
        return applyTypeSpec(node, spec)
    }

    private fun applyTypeSpec(node: SymbolNode, spec: TypeSpec): SymbolNode {
        val count = spec.arrayLen
        if (count != null && count > 0 && spec.elemSize > 0 && spec.elemSize * count == node.size) {
            val members = (0 until count).map { i ->
                SymbolNode(
                    name = "[$i]",
                    typeName = spec.elemTypeName,
                    address = node.address + i.toLong() * spec.elemSize.toLong(),
                    size = spec.elemSize,
                    encoding = spec.elemEncoding,
                )
            }
            return node.copy(
                typeName = spec.typeName,
                encoding = "composite",
                isPointer = false,
                pointeeSize = 0,
                pointeeType = "",
                pointeeEncoding = "unsigned",
                members = members,
            )
        }
        return node.copy(
            typeName = spec.typeName,
            encoding = spec.encoding,
            isPointer = spec.isPointer,
            pointeeSize = spec.pointeeSize,
            pointeeType = spec.pointeeType,
            pointeeEncoding = spec.pointeeEncoding,
        )
    }

    fun buildIndex(roots: List<File>): SourceTypeIndex {
        val files = collectSourceFiles(roots)
        val statements = ArrayList<Pair<String, String>>() // (namespacePrefix, statement)
        for (file in files) {
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            extractTopLevelStatements(stripCommentsAndDirectives(text), statements)
        }

        // Pass 1: 收集简单的 typedef / using 类型别名
        val aliases = HashMap<String, PrimitiveInfo?>()
        // 第二趟补齐声明顺序不同的简单别名依赖。
        repeat(2) {
            for ((namespace, stmt) in statements) {
                parseTypeAlias(stmt, namespace, aliases)
            }
        }

        // Pass 2: 解析顶层 / 命名空间变量声明
        val exactDefs = HashMap<Pair<String, Int>, TypeSpec?>()
        val exactExterns = HashMap<Pair<String, Int>, TypeSpec?>()
        val shortDefs = HashMap<Pair<String, Int>, TypeSpec?>()
        val shortExterns = HashMap<Pair<String, Int>, TypeSpec?>()

        for ((ns, stmt) in statements) {
            for (decl in parseVariableDecls(stmt, ns, aliases)) {
                val targetExact = if (decl.isExtern) exactExterns else exactDefs
                val targetShort = if (decl.isExtern) shortExterns else shortDefs
                putConsistent(targetExact, decl.qualifiedName to decl.spec.size, decl.spec)
                putConsistent(targetShort, decl.shortName to decl.spec.size, decl.spec)
            }
        }
        return SourceTypeIndex(exactDefs, exactExterns, shortDefs, shortExterns)
    }

    private fun putConsistent(map: MutableMap<Pair<String, Int>, TypeSpec?>, key: Pair<String, Int>, spec: TypeSpec) {
        if (!map.containsKey(key)) {
            map[key] = spec
            return
        }
        val existing = map[key]
        if (existing != null && existing != spec) {
            // 同名同尺寸存在冲突声明（如不同文件 static 变量类型不一致），标记为 null 禁止误猜
            map[key] = null
        }
    }

    private fun collectSourceFiles(roots: List<File>): List<File> {
        val result = ArrayList<File>()
        val seen = HashSet<String>()
        fun walk(dir: File, depth: Int) {
            if (depth > 16 || !dir.isDirectory) return
            val name = dir.name
            if (depth > 0 && (name in SKIP_DIRS || name.startsWith("cmake-build"))) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (c.isDirectory) {
                    walk(c, depth + 1)
                } else if (c.isFile && c.extension.lowercase() in SOURCE_EXTENSIONS && c.length() <= MAX_FILE_BYTES) {
                    val key = runCatching { c.canonicalPath.lowercase() }.getOrElse { c.absolutePath.lowercase() }
                    if (seen.add(key)) result.add(c)
                }
            }
        }
        for (root in roots) {
            walk(root, 0)
        }
        return result
    }

    /**
     * 剥离注释（保留换行）、预处理行（#... 含续行 \）以及字面量内容，
     * 同时清理 GCC `__attribute__((...))` / C++11 `[[...]]` / `alignas(...)`。
     */
    internal fun stripCommentsAndDirectives(src: String): String {
        val n = src.length
        val out = StringBuilder(n)
        var i = 0
        var atLineStart = true
        while (i < n) {
            val ch = src[i]
            if (atLineStart) {
                var j = i
                while (j < n && (src[j] == ' ' || src[j] == '\t')) j++
                if (j < n && src[j] == '#') {
                    // 跳过整行预处理指令（含末尾反斜杠续行）
                    i = j
                    while (i < n) {
                        if (src[i] == '\\' && i + 1 < n) {
                            i += if (src[i + 1] == '\r' && i + 2 < n && src[i + 2] == '\n') 3 else 2
                            continue
                        }
                        if (src[i] == '\n') {
                            out.append('\n')
                            i++
                            break
                        }
                        i++
                    }
                    atLineStart = true
                    continue
                }
            }
            if (ch == '/' && i + 1 < n && src[i + 1] == '/') {
                out.append(' ')
                i += 2
                while (i < n && src[i] != '\n') i++
                atLineStart = true
                continue
            }
            if (ch == '/' && i + 1 < n && src[i + 1] == '*') {
                out.append(' ')
                i += 2
                while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) {
                    if (src[i] == '\n') out.append('\n')
                    i++
                }
                if (i + 1 < n) i += 2 else i = n
                atLineStart = false
                continue
            }
            if (ch == '"' || ch == '\'') {
                val quote = ch
                out.append(quote).append(quote)
                i++
                while (i < n) {
                    if (src[i] == '\\' && i + 1 < n) {
                        i += 2
                        continue
                    }
                    if (src[i] == quote) {
                        i++
                        break
                    }
                    if (src[i] == '\n') out.append('\n')
                    i++
                }
                atLineStart = false
                continue
            }
            out.append(ch)
            atLineStart = (ch == '\n' || ch == '\r')
            i++
        }
        return stripAttributes(out.toString())
    }

    private fun stripAttributes(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        val n = s.length
        while (i < n) {
            if (s.startsWith("__attribute__", i) && isWordBoundaryBefore(s, i)) {
                var j = i + "__attribute__".length
                while (j < n && s[j].isWhitespace()) j++
                if (j < n && s[j] == '(') {
                    var depth = 0
                    while (j < n) {
                        if (s[j] == '(') depth++
                        else if (s[j] == ')') {
                            depth--
                            if (depth == 0) {
                                j++
                                break
                            }
                        }
                        j++
                    }
                    out.append(' ')
                    i = j
                    continue
                }
            }
            if (i + 1 < n && s[i] == '[' && s[i + 1] == '[') {
                val close = s.indexOf("]]", i + 2)
                if (close >= 0) {
                    out.append(' ')
                    i = close + 2
                    continue
                }
            }
            out.append(s[i])
            i++
        }
        return out.toString()
    }

    private enum class ScopeKind { NAMESPACE, EXTERN_C, OPAQUE }
    private data class ScopeFrame(val kind: ScopeKind, val nsName: String?, val keepHeaderOnClose: Boolean)

    private fun extractTopLevelStatements(
        text: String,
        out: MutableList<Pair<String, String>>,
    ) {
        val stack = ArrayList<ScopeFrame>()
        val header = StringBuilder()
        var parenDepth = 0

        for (ch in text) {
            when (ch) {
                '(' -> {
                    parenDepth++
                    header.append(ch)
                }
                ')' -> {
                    if (parenDepth > 0) parenDepth--
                    header.append(ch)
                }
                '{' -> {
                    val allTransparent = stack.all { it.kind != ScopeKind.OPAQUE }
                    if (!allTransparent) {
                        stack.add(ScopeFrame(ScopeKind.OPAQUE, null, false))
                    } else {
                        val hdr = header.toString().trim()
                        when {
                            EXTERN_C_REGEX.matches(hdr) -> {
                                stack.add(ScopeFrame(ScopeKind.EXTERN_C, null, false))
                                header.setLength(0)
                            }
                            NAMESPACE_REGEX.matchEntire(hdr) != null -> {
                                val ns = NAMESPACE_REGEX.matchEntire(hdr)!!.groupValues[1]
                                stack.add(ScopeFrame(ScopeKind.NAMESPACE, ns, false))
                                header.setLength(0)
                            }
                            hdr.contains('=') && parenDepth == 0 -> {
                                // 全局变量聚合初始化：保留 '=' 左侧声明头部直到 ';'
                                stack.add(ScopeFrame(ScopeKind.OPAQUE, null, true))
                            }
                            else -> {
                                // 函数体、struct/class/enum 定义体：跳出后清空
                                stack.add(ScopeFrame(ScopeKind.OPAQUE, null, false))
                                header.setLength(0)
                            }
                        }
                    }
                }
                '}' -> {
                    val popped = if (stack.isNotEmpty()) stack.removeAt(stack.size - 1) else null
                    if (popped == null || !popped.keepHeaderOnClose) {
                        header.setLength(0)
                        parenDepth = 0
                    }
                }
                ';' -> {
                    val allTransparent = stack.all { it.kind != ScopeKind.OPAQUE }
                    if (allTransparent && parenDepth == 0) {
                        val stmt = header.toString().trim()
                        if (stmt.isNotEmpty()) {
                            val ns = stack.mapNotNull { it.nsName }.filter { it.isNotEmpty() }.joinToString("::")
                            out.add(ns to stmt)
                        }
                    }
                    if (stack.all { it.kind != ScopeKind.OPAQUE }) {
                        header.setLength(0)
                        parenDepth = 0
                    }
                }
                else -> {
                    if (stack.all { it.kind != ScopeKind.OPAQUE }) {
                        header.append(ch)
                    }
                }
            }
        }
    }

    private data class PrimitiveInfo(
        val canonicalType: String,
        val encoding: String,
        val size: Int,
        val isPointer: Boolean = false,
        val pointeeType: String = "",
        val pointeeSize: Int = 0,
        val pointeeEncoding: String = "unsigned",
    )

    private fun resolvePrimitive(
        typeStr: String,
        namespace: String,
        aliases: Map<String, PrimitiveInfo?>,
    ): PrimitiveInfo? {
        val tokens = typeStr.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .filterNot { it in CV_OR_STORAGE }
        if (tokens.isEmpty()) return null
        val norm = tokens.joinToString(" ")
        PRIMITIVE_TYPES[norm]?.let { return it }
        if (tokens.size == 1) {
            val name = tokens[0]
            if (name.startsWith("::")) return aliases[name.removePrefix("::")]
            var scope = namespace
            while (scope.isNotEmpty()) {
                val qualified = "$scope::$name"
                if (qualified in aliases) return aliases[qualified]
                scope = scope.substringBeforeLast("::", "")
            }
            return aliases[name]
        }
        return null
    }

    private fun parseTypeAlias(stmt: String, namespace: String, aliases: MutableMap<String, PrimitiveInfo?>) {
        fun addAlias(name: String, type: PrimitiveInfo) {
            val key = if (namespace.isEmpty()) name else "$namespace::$name"
            if (key !in aliases) aliases[key] = type
            else if (aliases[key] != type) aliases[key] = null
        }

        USING_ALIAS_REGEX.matchEntire(stmt)?.let { m ->
            val alias = m.groupValues[1]
            val target = m.groupValues[2].trim()
            parseAliasTarget(target, namespace, aliases)?.let { addAlias(alias, it) }
            return
        }
        if (stmt.startsWith("typedef") && stmt.length > 7 && stmt[7].isWhitespace()) {
            val body = stmt.removePrefix("typedef").trim()
            val starIdx = body.indexOf('*')
            if (starIdx > 0) {
                val baseStr = body.substring(0, starIdx).trim()
                val tail = body.substring(starIdx + 1).trim()
                val alias = tail.split(Regex("\\s+")).lastOrNull()?.takeIf { IDENT_REGEX.matches(it) } ?: return
                val pointee = resolvePrimitive(baseStr, namespace, aliases)
                addAlias(alias, pointerType(baseStr, pointee))
                return
            }
            val parts = body.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                val alias = parts.last()
                if (IDENT_REGEX.matches(alias) && !alias.contains('[')) {
                    val base = parts.dropLast(1).joinToString(" ")
                    resolvePrimitive(base, namespace, aliases)?.let { addAlias(alias, it) }
                }
            }
        }
    }

    private fun parseAliasTarget(target: String, namespace: String, aliases: Map<String, PrimitiveInfo?>): PrimitiveInfo? {
        if (!target.endsWith("*")) return resolvePrimitive(target, namespace, aliases)
        val base = target.dropLast(1).trim()
        return pointerType(base, resolvePrimitive(base, namespace, aliases))
    }

    private fun pointerType(base: String, pointee: PrimitiveInfo?): PrimitiveInfo = PrimitiveInfo(
        canonicalType = "${pointee?.canonicalType ?: base} *",
        encoding = "pointer",
        size = 4,
        isPointer = true,
        pointeeType = pointee?.canonicalType ?: base,
        pointeeSize = pointee?.size ?: 0,
        pointeeEncoding = pointee?.encoding ?: "unsigned",
    )

    private fun parseVariableDecls(
        stmt: String,
        ns: String,
        aliases: Map<String, PrimitiveInfo?>,
    ): List<ParsedDecl> {
        if (stmt.startsWith("typedef") || stmt.startsWith("using ") || stmt.startsWith("friend ") ||
            stmt.startsWith("template") || stmt.startsWith("return ")
        ) {
            return emptyList()
        }
        val firstEq = indexOfTopLevel(stmt, '=')
        val leftOfEq = if (firstEq >= 0) stmt.substring(0, firstEq) else stmt
        if (leftOfEq.contains('(')) {
            return emptyList() // 函数原型 / 函数指针参数 / 宏展开声明等跳过
        }

        // 先按顶层逗号拆出第一个声明符与后续声明符（例如 float r, p, y;）
        val parts = splitTopLevelCommas(stmt)
        if (parts.isEmpty()) return emptyList()

        val firstDeclPart = stripInitializer(parts[0]).trim()
        val words = tokenizeTypeAndFirstDecl(firstDeclPart) ?: return emptyList()
        val isExtern = words.isExtern
        val baseSpec = resolvePrimitive(words.baseType, ns, aliases)
        val rawPointee = words.baseType

        val out = ArrayList<ParsedDecl>()
        fun addDeclarator(declText: String) {
            val clean = stripInitializer(declText).trim()
            if (clean.isEmpty() || clean.contains('(')) return
            val starCount = clean.substring(0, clean.indexOfLast { it == '*' }.let { if (it >= 0) it + 1 else 0 }).count { it == '*' }
            val afterStars = if (starCount > 0) {
                clean.substring(clean.indexOfLast { it == '*' } + 1).trim()
                    .split(Regex("\\s+"))
                    .filterNot { it == "const" || it == "volatile" || it == "restrict" || it == "__restrict" }
                    .joinToString(" ")
            } else {
                clean
            }
            val arrayMatch = ARRAY_DECL_REGEX.matchEntire(afterStars)
            val name = arrayMatch?.groupValues?.get(1) ?: afterStars
            if (!IDENT_REGEX.matches(name)) return

            val qualifiedName = if (ns.isNotEmpty()) "$ns::$name" else name
            val spec: TypeSpec? = when {
                starCount > 0 && arrayMatch == null -> {
                    if (baseSpec == null && !VALID_TYPE_IDENT_REGEX.matches(rawPointee)) return
                    TypeSpec(
                        typeName = "${baseSpec?.canonicalType ?: rawPointee} *",
                        encoding = "pointer",
                        size = 4,
                        isPointer = true,
                        pointeeType = baseSpec?.canonicalType ?: rawPointee,
                        pointeeSize = baseSpec?.size ?: 0,
                        pointeeEncoding = baseSpec?.encoding ?: "unsigned",
                    )
                }
                starCount > 0 && arrayMatch != null -> {
                    val count = parseIntLiteral(arrayMatch.groupValues[2]) ?: return
                    if (count <= 0 || count > 4096) return
                    val elemType = "${baseSpec?.canonicalType ?: rawPointee} *"
                    TypeSpec(
                        typeName = "$elemType[$count]",
                        encoding = "composite",
                        size = count * 4,
                        arrayLen = count,
                        elemTypeName = elemType,
                        elemEncoding = "pointer",
                        elemSize = 4,
                    )
                }
                arrayMatch != null -> {
                    val base = baseSpec ?: return
                    val count = parseIntLiteral(arrayMatch.groupValues[2]) ?: return
                    if (count <= 0 || count > 4096 || base.size <= 0) return
                    TypeSpec(
                        typeName = "${base.canonicalType}[$count]",
                        encoding = "composite",
                        size = base.size * count,
                        arrayLen = count,
                        elemTypeName = base.canonicalType,
                        elemEncoding = base.encoding,
                        elemSize = base.size,
                    )
                }
                else -> {
                    val base = baseSpec ?: return
                    TypeSpec(
                        typeName = base.canonicalType,
                        encoding = base.encoding,
                        size = base.size,
                        isPointer = base.isPointer,
                        pointeeType = base.pointeeType,
                        pointeeSize = base.pointeeSize,
                        pointeeEncoding = base.pointeeEncoding,
                    )
                }
            }
            if (spec != null) {
                out.add(ParsedDecl(qualifiedName, name, isExtern, spec))
            }
        }

        addDeclarator(words.declarator)
        for (i in 1 until parts.size) {
            addDeclarator(parts[i])
        }
        return out
    }

    private data class SplitDecl(val isExtern: Boolean, val baseType: String, val declarator: String)

    private fun tokenizeTypeAndFirstDecl(text: String): SplitDecl? {
        // 找到声明符起始位置：先分离末尾 identifier[array] 之前的所有 * 及 type tokens
        val arraySplit = text.trim()
        val starPos = arraySplit.indexOf('*')
        if (starPos > 0) {
            val left = arraySplit.substring(0, starPos).trim()
            val right = arraySplit.substring(starPos).trim()
            val leftTokens = left.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val isExtern = leftTokens.any { it == "extern" }
            val filtered = leftTokens.filterNot { it in CV_OR_STORAGE }
            if (filtered.isEmpty()) return null
            return SplitDecl(isExtern, filtered.joinToString(" "), right)
        }
        // 非指针：声明符可能在末尾形如 `name` 或 `name[N]`
        val m = TRAILING_DECL_REGEX.matchEntire(arraySplit) ?: return null
        val prefix = m.groupValues[1].trim()
        val declarator = m.groupValues[2].trim()
        val leftTokens = prefix.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val isExtern = leftTokens.any { it == "extern" }
        val filtered = leftTokens.filterNot { it in CV_OR_STORAGE }
        if (filtered.isEmpty()) return null
        return SplitDecl(isExtern, filtered.joinToString(" "), declarator)
    }

    private fun stripInitializer(s: String): String {
        val idx = indexOfTopLevel(s, '=')
        return if (idx >= 0) s.substring(0, idx) else s
    }

    private fun indexOfTopLevel(s: String, target: Char): Int {
        var p = 0
        var b = 0
        var br = 0
        for (i in s.indices) {
            when (s[i]) {
                '(' -> p++
                ')' -> if (p > 0) p--
                '[' -> b++
                ']' -> if (b > 0) b--
                '{' -> br++
                '}' -> if (br > 0) br--
                target -> if (p == 0 && b == 0 && br == 0) return i
            }
        }
        return -1
    }

    private fun splitTopLevelCommas(s: String): List<String> {
        val res = ArrayList<String>()
        var start = 0
        var p = 0
        var b = 0
        var br = 0
        for (i in s.indices) {
            when (s[i]) {
                '(' -> p++
                ')' -> if (p > 0) p--
                '[' -> b++
                ']' -> if (b > 0) b--
                '{' -> br++
                '}' -> if (br > 0) br--
                ',' -> if (p == 0 && b == 0 && br == 0) {
                    res.add(s.substring(start, i))
                    start = i + 1
                }
            }
        }
        res.add(s.substring(start))
        return res
    }

    private fun parseIntLiteral(raw: String): Int? {
        val clean = raw.trim().trimEnd('u', 'U', 'l', 'L')
        return if (clean.startsWith("0x", ignoreCase = true)) {
            clean.substring(2).toIntOrNull(16)
        } else {
            clean.toIntOrNull()
        }
    }

    private fun isWordBoundaryBefore(s: String, idx: Int): Boolean =
        idx == 0 || (!s[idx - 1].isLetterOrDigit() && s[idx - 1] != '_')

    private val EXTERN_C_REGEX = Regex("""extern\s+""\s*""")
    private val NAMESPACE_REGEX = Regex("""(?:inline\s+)?namespace\s+([A-Za-z_][A-Za-z0-9_:]*)""")
    private val USING_ALIAS_REGEX = Regex("""using\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.+)""")
    private val IDENT_REGEX = Regex("""[A-Za-z_][A-Za-z0-9_]*""")
    private val VALID_TYPE_IDENT_REGEX = Regex("""[A-Za-z_][A-Za-z0-9_:<> ]*""")
    private val ARRAY_DECL_REGEX = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*\[\s*(0[xX][0-9A-Fa-f]+|[0-9]+)[uUlL]*\s*]""")
    private val TRAILING_DECL_REGEX = Regex("""(.+?)\s+([A-Za-z_][A-Za-z0-9_]*(?:\s*\[\s*(?:0[xX][0-9A-Fa-f]+|[0-9]+)[uUlL]*\s*])?)$""", RegexOption.DOT_MATCHES_ALL)

    private val CV_OR_STORAGE = setOf(
        "extern", "static", "inline", "constexpr", "constinit", "thread_local",
        "mutable", "volatile", "const", "__IO", "__I", "__O", "register", "restrict", "__restrict",
        "__STATIC_INLINE", "__attribute__", "struct", "enum", "class",
    )

    private val PRIMITIVE_TYPES: Map<String, PrimitiveInfo> = mapOf(
        "float" to PrimitiveInfo("float", "float", 4),
        "float32_t" to PrimitiveInfo("float32_t", "float", 4),
        "double" to PrimitiveInfo("double", "float", 8),
        "float64_t" to PrimitiveInfo("float64_t", "float", 8),
        "bool" to PrimitiveInfo("bool", "bool", 1),
        "_Bool" to PrimitiveInfo("_Bool", "bool", 1),
        "char" to PrimitiveInfo("char", "unsigned", 1),
        "signed char" to PrimitiveInfo("signed char", "signed", 1),
        "unsigned char" to PrimitiveInfo("unsigned char", "unsigned", 1),
        "int8_t" to PrimitiveInfo("int8_t", "signed", 1),
        "uint8_t" to PrimitiveInfo("uint8_t", "unsigned", 1),
        "int_least8_t" to PrimitiveInfo("int_least8_t", "signed", 1),
        "uint_least8_t" to PrimitiveInfo("uint_least8_t", "unsigned", 1),
        "int_fast8_t" to PrimitiveInfo("int_fast8_t", "signed", 1),
        "uint_fast8_t" to PrimitiveInfo("uint_fast8_t", "unsigned", 1),
        "short" to PrimitiveInfo("short", "signed", 2),
        "short int" to PrimitiveInfo("short", "signed", 2),
        "signed short" to PrimitiveInfo("short", "signed", 2),
        "signed short int" to PrimitiveInfo("short", "signed", 2),
        "unsigned short" to PrimitiveInfo("unsigned short", "unsigned", 2),
        "unsigned short int" to PrimitiveInfo("unsigned short", "unsigned", 2),
        "int16_t" to PrimitiveInfo("int16_t", "signed", 2),
        "uint16_t" to PrimitiveInfo("uint16_t", "unsigned", 2),
        "int_least16_t" to PrimitiveInfo("int_least16_t", "signed", 2),
        "uint_least16_t" to PrimitiveInfo("uint_least16_t", "unsigned", 2),
        "int" to PrimitiveInfo("int", "signed", 4),
        "signed" to PrimitiveInfo("int", "signed", 4),
        "signed int" to PrimitiveInfo("int", "signed", 4),
        "unsigned" to PrimitiveInfo("unsigned int", "unsigned", 4),
        "unsigned int" to PrimitiveInfo("unsigned int", "unsigned", 4),
        "long" to PrimitiveInfo("long", "signed", 4),
        "long int" to PrimitiveInfo("long", "signed", 4),
        "signed long" to PrimitiveInfo("long", "signed", 4),
        "signed long int" to PrimitiveInfo("long", "signed", 4),
        "unsigned long" to PrimitiveInfo("unsigned long", "unsigned", 4),
        "unsigned long int" to PrimitiveInfo("unsigned long", "unsigned", 4),
        "int32_t" to PrimitiveInfo("int32_t", "signed", 4),
        "uint32_t" to PrimitiveInfo("uint32_t", "unsigned", 4),
        "int_least32_t" to PrimitiveInfo("int_least32_t", "signed", 4),
        "uint_least32_t" to PrimitiveInfo("uint_least32_t", "unsigned", 4),
        "int_fast32_t" to PrimitiveInfo("int_fast32_t", "signed", 4),
        "uint_fast32_t" to PrimitiveInfo("uint_fast32_t", "unsigned", 4),
        "size_t" to PrimitiveInfo("size_t", "unsigned", 4),
        "ssize_t" to PrimitiveInfo("ssize_t", "signed", 4),
        "ptrdiff_t" to PrimitiveInfo("ptrdiff_t", "signed", 4),
        "intptr_t" to PrimitiveInfo("intptr_t", "signed", 4),
        "uintptr_t" to PrimitiveInfo("uintptr_t", "unsigned", 4),
        "BaseType_t" to PrimitiveInfo("BaseType_t", "signed", 4),
        "UBaseType_t" to PrimitiveInfo("UBaseType_t", "unsigned", 4),
        "TickType_t" to PrimitiveInfo("TickType_t", "unsigned", 4),
        "long long" to PrimitiveInfo("long long", "signed", 8),
        "long long int" to PrimitiveInfo("long long", "signed", 8),
        "signed long long" to PrimitiveInfo("long long", "signed", 8),
        "signed long long int" to PrimitiveInfo("long long", "signed", 8),
        "unsigned long long" to PrimitiveInfo("unsigned long long", "unsigned", 8),
        "unsigned long long int" to PrimitiveInfo("unsigned long long", "unsigned", 8),
        "int64_t" to PrimitiveInfo("int64_t", "signed", 8),
        "uint64_t" to PrimitiveInfo("uint64_t", "unsigned", 8),
        "int_least64_t" to PrimitiveInfo("int_least64_t", "signed", 8),
        "uint_least64_t" to PrimitiveInfo("uint_least64_t", "unsigned", 8),
    )
}
