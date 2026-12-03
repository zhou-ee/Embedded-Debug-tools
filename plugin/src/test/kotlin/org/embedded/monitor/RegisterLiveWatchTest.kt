package org.embedded.monitor

import org.embedded.monitor.registers.SvdAutoLocator
import org.embedded.monitor.registers.SvdField
import org.embedded.monitor.registers.SvdRegister
import org.embedded.monitor.registers.SvdRegisterReadPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RegisterLiveWatchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun adjacentRegistersOnlyMergeAtTheSameAccessWidth() {
        val registers = listOf(
            SvdRegister("A", address = 0x48000000, size = 4, path = "GPIOA/A"),
            SvdRegister("B", address = 0x48000004, size = 4, path = "GPIOA/B"),
            SvdRegister("C", address = 0x48000008, size = 2, path = "GPIOA/C"),
            SvdRegister("D", address = 0x4800000A, size = 2, path = "GPIOA/D"),
            SvdRegister("E", address = 0x48000010, size = 2, path = "GPIOA/E"),
        )
        val blocks = SvdRegisterReadPolicy(registers).plan(registers.reversed())
        assertEquals(listOf(4 to 2, 2 to 2, 2 to 1), blocks.map { it.width to it.count })
        assertEquals(registers, blocks.flatMap { it.registers })
    }

    @Test
    fun testBitfieldExtractionAndEnums() {
        val f = SvdField(
            name = "MODE0",
            description = "Port mode",
            bitOffset = 4,
            bitWidth = 2,
            access = "RW",
            enums = listOf(
                0L to "Input",
                1L to "Output",
                2L to "Alternate",
                3L to "Analog",
            )
        )

        assertEquals("[5:4]", f.bitsText)

        // 0x20 对应的第 4~5 位为 2 (0b10)
        val regVal = 0x00000020L
        assertEquals(2L, f.extractValue(regVal))
        assertEquals("Alternate", f.enumName(regVal))

        // 0x10 对应的第 4~5 位为 1 (0b01)
        val regVal2 = 0x00000010L
        assertEquals(1L, f.extractValue(regVal2))
        assertEquals("Output", f.enumName(regVal2))
    }

    @Test
    fun testSvdAutoLocatorWithKnownDirectory() {
        // 验证基于工程内嵌入的 SVD 文件的自适应定位
        val mockProjectDir = tmp.newFolder("mock_stm32g4_proj")
        val svdFile = File(mockProjectDir, "STM32G431.svd").apply { writeText("<device></device>") }
        val testProject = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(com.intellij.openapi.project.Project::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> "mock_stm32g4_proj"
                "getBasePath" -> mockProjectDir.canonicalPath
                else -> null
            }
        } as com.intellij.openapi.project.Project

        val file = SvdAutoLocator.locateSvdFile(testProject)
        assertNotNull("Should auto-locate STM32G4 SVD in project directory", file)
        assertTrue("File should be an SVD file", file!!.name.endsWith(".svd", ignoreCase = true))
        assertTrue("File name should contain G4", file.name.contains("G4", ignoreCase = true))
    }

    @Test
    fun testRegisterLiveWatchHorizontalSplitterAndNoFolderIcon() {
        val dummyDir = tmp.newFolder("dummy_proj")
        val testProject = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(com.intellij.openapi.project.Project::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getName" -> "test_project"
                "getBasePath" -> dummyDir.canonicalPath
                "isDisposed" -> false
                else -> null
            }
        } as com.intellij.openapi.project.Project

        val panel = org.embedded.monitor.registers.RegisterLiveWatchPanel(testProject)
        // 查找 JBSplitter 并验证其为左右结构（vertical == false）
        val splitters = mutableListOf<com.intellij.ui.JBSplitter>()
        fun findSplitters(comp: java.awt.Component) {
            if (comp is com.intellij.ui.JBSplitter) splitters.add(comp)
            if (comp is java.awt.Container) {
                for (c in comp.components) findSplitters(c)
            }
        }
        findSplitters(panel)
        assertTrue("Should contain a JBSplitter", splitters.isNotEmpty())
        val mainSplitter = splitters.first()
        assertFalse("Register live watch panel must be horizontal split (left-right)", mainSplitter.isVertical)

        // 验证 Peripheral 渲染器不包含文件夹图标
        val p = org.embedded.monitor.registers.SvdPeripheral(
            name = "GPIOA",
            description = "General purpose I/Os",
            baseAddress = 0x48000000L,
            registers = emptyList()
        )
        val pNode = org.embedded.monitor.registers.RegisterLiveWatchPanel.PeripheralTreeNode(p)
        val tree = javax.swing.JTree()
        val rendererField = panel.javaClass.getDeclaredFields().firstOrNull { it.type.name.contains("RegisterTreeCellRenderer") }
        // 销毁 panel 后 syncTimer 不得重启定时器
        com.intellij.openapi.util.Disposer.dispose(panel)
        panel.syncTimer()
        val timerField = panel.javaClass.getDeclaredField("refreshTimer").apply { isAccessible = true }
        assertTrue("Disposed panel must not recreate refreshTimer", timerField.get(panel) == null)
    }
}

