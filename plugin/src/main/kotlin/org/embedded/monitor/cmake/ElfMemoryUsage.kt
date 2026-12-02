package org.embedded.monitor.cmake

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class ElfSectionUsage(val name: String, val flashBytes: Long, val ramBytes: Long)

internal data class ElfMemoryUsage(
    val path: String,
    val flashBytes: Long,
    val ramBytes: Long,
    val sections: List<ElfSectionUsage>,
) {
    companion object {
        fun read(file: File): ElfMemoryUsage {
            val path = file.absoluteFile.normalize()
            val modified = path.lastModified()
            val size = path.length()
            val result = RandomAccessFile(path, "r").use { ElfImage(it).measure(path.path) }
            require(size == path.length() && modified == path.lastModified()) { "构建产物在读取期间已更新，请重试。" }
            return result
        }
    }
}

private class ElfImage(private val file: RandomAccessFile) {
    private val length = file.length()
    private val ident = ByteArray(16).also(file::readFully)
    private val wide = ident[4].toInt() == 2
    private val order = when (ident[5].toInt()) {
        1 -> ByteOrder.LITTLE_ENDIAN
        2 -> ByteOrder.BIG_ENDIAN
        else -> throw IllegalArgumentException("ELF 字节序无效。")
    }
    private val sectionEntrySize = if (wide) 64 else 40
    private val programEntrySize = if (wide) 56 else 32

    init {
        require(ident.take(4) == listOf(0x7F.toByte(), 0x45.toByte(), 0x4C.toByte(), 0x46.toByte()) &&
            ident[4].toInt() in 1..2 && ident[6].toInt() == 1) { "请选择有效的 ELF32 或 ELF64。" }
    }

    private data class Section(val name: Long, val type: Long, val flags: Long, val address: Long, val offset: Long, val size: Long)
    private data class Segment(val virtual: Long, val physical: Long, val offset: Long, val fileSize: Long)
    private data class Span(val start: Long, val end: Long)

    fun measure(path: String): ElfMemoryUsage {
        val header = read(0L, if (wide) 64 else 52)
        require(header.u16(16) == 2) { "请选择已链接的可执行固件 ELF。" }
        val programsOffset = header.word(if (wide) 32 else 28)
        val sectionsOffset = header.word(if (wide) 40 else 32)
        val table = if (wide) 54 else 42
        val programStride = header.u16(table)
        var programsCount = header.u16(table + 2)
        val sectionStride = header.u16(table + 4)
        val encodedSections = header.u16(table + 6)
        var namesIndex = header.u16(table + 8)
        require(sectionsOffset > 0 && sectionStride >= sectionEntrySize) { "ELF 缺少节表。" }
        val zero = read(sectionsOffset, sectionEntrySize)
        val sectionsCount = if (encodedSections != 0) encodedSections else zero.word(if (wide) 32 else 20).count()
        if (programsCount == 0xFFFF) programsCount = zero.u32(if (wide) 44 else 28).count()
        if (namesIndex == 0xFFFF) namesIndex = zero.u32(if (wide) 40 else 24).count()
        require(sectionsCount > 1 && namesIndex in 0 until sectionsCount) { "ELF 节表索引无效。" }
        validateTable(sectionsOffset, sectionStride, sectionsCount, sectionEntrySize)
        validateTable(programsOffset, programStride, programsCount, programEntrySize)
        val segments = (0 until programsCount).mapNotNull { index ->
            val row = read(programsOffset + index.toLong() * programStride, programEntrySize)
            if (row.u32(0) != 1L) null else {
                val offset = row.word(if (wide) 8 else 4)
                val virtual = row.word(if (wide) 16 else 8)
                val physical = row.word(if (wide) 24 else 12)
                val fileSize = row.word(if (wide) 32 else 16)
                val memSize = row.word(if (wide) 40 else 20)
                require(fileSize <= memSize && offset <= length && fileSize <= length - offset) { "ELF 装载段范围无效。" }
                Segment(virtual, physical, offset, fileSize)
            }
        }
        require(segments.isNotEmpty()) { "ELF 缺少 PT_LOAD 装载段。" }
        fun section(index: Int): Section {
            val row = read(sectionsOffset + index.toLong() * sectionStride, sectionEntrySize)
            return Section(row.u32(0), row.u32(4), row.word(8), row.word(if (wide) 16 else 12),
                row.word(if (wide) 24 else 16), row.word(if (wide) 32 else 20))
        }
        val nameTable = if (namesIndex == 0) ByteArray(0) else section(namesIndex).let {
            require(it.type == 3L && it.size <= 16_777_216L) { "ELF 节名表无效。" }
            read(it.offset, it.size.toInt()).array()
        }
        val flash = mutableListOf<Span>()
        val ram = mutableListOf<Span>()
        val sections = (1 until sectionsCount).mapNotNull { index ->
            val sec = section(index)
            if ((sec.flags and 2L) == 0L || sec.size == 0L) return@mapNotNull null
            val noLoad = sec.type == 8L
            val writable = (sec.flags and 1L) != 0L
            val lma = if (noLoad) null else segments.firstNotNullOfOrNull { segment ->
                val relative = sec.address - segment.virtual
                if (relative >= 0 && relative <= segment.fileSize && sec.size <= segment.fileSize - relative &&
                    sec.offset == segment.offset + relative) Math.addExact(segment.physical, relative) else null
            }
            val relocated = lma != null && lma != sec.address
            val inFlash = lma != null && (relocated || !writable)
            val inRam = writable || noLoad || relocated
            if (inFlash) {
                val start = checkNotNull(lma)
                flash.add(Span(start, Math.addExact(start, sec.size)))
            }
            if (inRam) ram.add(Span(sec.address, Math.addExact(sec.address, sec.size)))
            val from = sec.name.takeIf { it in 1L until nameTable.size.toLong() }?.toInt()
            val name = from?.let {
                var end = it
                while (end < nameTable.size && nameTable[end] != 0.toByte()) end++
                String(nameTable, it, end - it, Charsets.UTF_8)
            } ?: "#$index"
            ElfSectionUsage(name, if (inFlash) sec.size else 0L, if (inRam) sec.size else 0L)
        }.filter { it.flashBytes > 0 || it.ramBytes > 0 }
        require(sections.isNotEmpty()) { "ELF 没有可统计的装载节。" }
        return ElfMemoryUsage(path, unionSize(flash), unionSize(ram), sections.groupBy { it.name }.map { (name, entries) ->
            ElfSectionUsage(name, entries.sumOf { it.flashBytes }, entries.sumOf { it.ramBytes })
        })
    }

    private fun unionSize(spans: List<Span>): Long {
        var end = 0L
        var size = 0L
        for (span in spans.sortedBy { it.start }) {
            if (span.end > end) {
                size = Math.addExact(size, span.end - maxOf(end, span.start))
                end = span.end
            }
        }
        return size
    }

    private fun validateTable(offset: Long, stride: Int, count: Int, entrySize: Int) {
        if (count == 0) return
        require(offset > 0 && stride >= entrySize && offset <= length &&
            (count - 1L) * stride + entrySize <= length - offset) { "ELF 表超出文件范围。" }
    }

    private fun read(offset: Long, size: Int): ByteBuffer {
        require(offset in 0..length && size.toLong() <= length - offset) { "ELF 内容不完整。" }
        val bytes = ByteArray(size)
        file.seek(offset)
        file.readFully(bytes)
        return ByteBuffer.wrap(bytes).order(order)
    }

    private fun Long.count(): Int {
        require(this in 0..65_536) { "ELF 表项数量超出支持范围。" }
        return toInt()
    }

    private fun ByteBuffer.u16(index: Int): Int = getShort(index).toInt() and 0xFFFF
    private fun ByteBuffer.u32(index: Int): Long = getInt(index).toLong() and 0xFFFF_FFFFL
    private fun ByteBuffer.word(index: Int): Long = (if (wide) getLong(index) else u32(index)).also {
        require(it >= 0) { "ELF 地址或长度超出支持范围。" }
    }
}
