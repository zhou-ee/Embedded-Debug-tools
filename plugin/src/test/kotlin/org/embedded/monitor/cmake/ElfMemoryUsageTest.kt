package org.embedded.monitor.cmake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ElfMemoryUsageTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun countsLoadAndRunAddressesSeparatelyAndDoesNotCountRamOnlyInitializersAsFlash() {
        for (wide in listOf(false, true)) {
            val file = temporary.newFile()
            file.writeBytes(firmware(wide, if (wide) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN))
            val result = ElfMemoryUsage.read(file)
            assertEquals(24L, result.flashBytes)
            assertEquals(52L, result.ramBytes)
            val sections = result.sections.associateBy { it.name }
            assertEquals(ElfSectionUsage(".data", 4, 4), sections[".data"])
            assertEquals(ElfSectionUsage(".dma", 0, 12), sections[".dma"])
            assertEquals(ElfSectionUsage(".ramfunc", 8, 8), sections[".ramfunc"])
            assertEquals(ElfSectionUsage(".bss", 0, 28), sections[".bss"])
        }
    }

    @Test
    fun rejectsTruncatedTableAndNonElfInput() {
        val file = temporary.newFile()
        file.writeBytes(firmware(false, ByteOrder.LITTLE_ENDIAN).copyOf(500))
        assertThrows(IllegalArgumentException::class.java) { ElfMemoryUsage.read(file) }
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertThrows(EOFException::class.java) { ElfMemoryUsage.read(file) }
    }

    private fun firmware(wide: Boolean, order: ByteOrder): ByteArray {
        val elf = ByteBuffer.allocate(2048).order(order)
        fun word(offset: Int, value: Int) {
            if (wide) elf.putLong(offset, value.toLong()) else elf.putInt(offset, value)
        }
        fun short(offset: Int, value: Int) { elf.putShort(offset, value.toShort()) }
        val programs = if (wide) 64 else 52
        val programSize = if (wide) 56 else 32
        val sections = 1024
        val sectionSize = if (wide) 64 else 40
        elf.put(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, if (wide) 2 else 1,
            if (order == ByteOrder.LITTLE_ENDIAN) 1 else 2, 1))
        short(16, 2)
        word(if (wide) 32 else 28, programs)
        word(if (wide) 40 else 32, sections)
        val fields = if (wide) 54 else 42
        short(fields, programSize)
        short(fields + 2, 4)
        short(fields + 4, sectionSize)
        short(fields + 6, 8)
        short(fields + 8, 7)

        fun segment(index: Int, offset: Int, address: Int, load: Int, fileBytes: Int, memBytes: Int) {
            val row = programs + index * programSize
            elf.putInt(row, 1)
            word(row + if (wide) 8 else 4, offset)
            word(row + if (wide) 16 else 8, address)
            word(row + if (wide) 24 else 12, load)
            word(row + if (wide) 32 else 16, fileBytes)
            word(row + if (wide) 40 else 20, memBytes)
        }
        val flash = 0x0800_0000
        val ram = 0x2000_0000
        segment(0, 512, flash, flash, 12, 12)
        segment(1, 540, ram, flash + 12, 4, 32)
        segment(2, 568, ram + 64, flash + 16, 8, 8)
        segment(3, 584, ram + 128, ram + 128, 12, 12)

        val strings = "\u0000.text\u0000.data\u0000.bss\u0000.ramfunc\u0000.dma\u0000.alias\u0000.shstrtab\u0000"
        elf.position(700)
        elf.put(strings.toByteArray(Charsets.UTF_8))
        fun section(index: Int, name: String, type: Int, flags: Int, address: Int, offset: Int, size: Int) {
            val row = sections + index * sectionSize
            elf.putInt(row, strings.indexOf(name))
            elf.putInt(row + 4, type)
            word(row + 8, flags)
            word(row + if (wide) 16 else 12, address)
            word(row + if (wide) 24 else 16, offset)
            word(row + if (wide) 32 else 20, size)
        }
        section(1, ".text", 1, 6, flash, 512, 12)
        section(2, ".data", 1, 3, ram, 540, 4)
        section(3, ".bss", 8, 3, ram + 4, 544, 28)
        section(4, ".ramfunc", 1, 6, ram + 64, 568, 8)
        section(5, ".dma", 1, 3, ram + 128, 584, 12)
        section(6, ".alias", 8, 3, ram + 4, 544, 4)
        section(7, ".shstrtab", 3, 0, 0, 700, strings.length)
        return elf.array()
    }
}
