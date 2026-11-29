package org.embedded.monitor

import org.embedded.monitor.agent.ScopeTargetResolver
import org.embedded.monitor.agent.SymbolNode
import org.embedded.monitor.agent.SymtabSourceTypeResolver
import org.embedded.monitor.watch.WatchValueFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class SymtabSourceTypeResolverTest {

    @Test
    fun sameNamedAliasesUseTheirOwnNamespace() {
        val dir = Files.createTempDirectory("symtab_alias_scopes").toFile()
        try {
            dir.resolve("vars.cpp").writeText(
                """
                namespace a {
                    using sample_t = float;
                    namespace inner { sample_t reading = 1.0f; }
                }
                namespace b {
                    typedef unsigned int sample_t;
                    sample_t reading = 1u;
                }
                a::sample_t global_reading = 2.0f;
                """.trimIndent(),
            )
            val index = SymtabSourceTypeResolver.buildIndex(listOf(dir))
            assertEquals("float", index.lookup("a::inner::reading", 4)?.encoding)
            assertEquals("unsigned", index.lookup("b::reading", 4)?.encoding)
            assertEquals("float", index.lookup("global_reading", 4)?.encoding)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun recoversFloatSignedAndArrayTypesFromHeaderAndSource() {
        val dir = Files.createTempDirectory("symtab_src_type_test").toFile()
        try {
            val moduleDir = dir.resolve("Module/IMU").apply { mkdirs() }
            moduleDir.resolve("imu_fusion.h").writeText(
                """
                #ifndef IMU_FUSION_H
                #define IMU_FUSION_H
                #include <cstdint>
                namespace imu_module {
                struct imu_snapshot_t { float euler[3]; };
                bool fuse_once();
                }
                extern "C" {
                extern volatile int32_t  imu_service_vqf_ready;
                extern volatile uint32_t imu_service_algo_rounds;
                extern volatile float    imu_service_quat[4];
                extern volatile float    imu_service_yaw;
                }
                #endif
                """.trimIndent()
            )
            moduleDir.resolve("imu_fusion.cpp").writeText(
                """
                #include "imu_fusion.h"
                typedef float fp32_t;
                volatile int32_t imu_service_vqf_ready = 0;
                volatile uint32_t imu_service_algo_rounds = 0U;
                volatile float imu_service_quat[4] __attribute__((section(".dtcm"))) = {1.0f, 0.0f, 0.0f, 0.0f};
                volatile float imu_service_yaw = 0.0f;
                fp32_t gain = 1.5f;

                namespace pyro {
                float *g_ptr = nullptr;
                bool g_ok = false;
                }

                void helper() {
                    // 函数体内部同名局部变量不能污染全局声明表
                    uint32_t gain = 99;
                    (void)gain;
                }
                """.trimIndent()
            )

            // 模拟 build 目录内干扰文件（必须被忽略）
            val buildDir = dir.resolve("cmake-build-release-stm32").apply { mkdirs() }
            buildDir.resolve("fake.c").writeText("uint32_t imu_service_yaw = 0;")

            val rawNodes = listOf(
                SymbolNode(name = "imu_service_yaw", typeName = "uint32_t (sym)", address = 0x20001230L, size = 4, encoding = "unsigned"),
                SymbolNode(name = "imu_service_vqf_ready", typeName = "uint32_t (sym)", address = 0x20001240L, size = 4, encoding = "unsigned"),
                SymbolNode(name = "imu_service_algo_rounds", typeName = "uint32_t (sym)", address = 0x20001244L, size = 4, encoding = "unsigned"),
                SymbolNode(name = "imu_service_quat", typeName = "sym (16B)", address = 0x20001000L, size = 16, encoding = "composite"),
                SymbolNode(name = "gain", typeName = "uint32_t (sym)", address = 0x20001250L, size = 4, encoding = "unsigned"),
                SymbolNode(name = "pyro::g_ptr", typeName = "uint32_t (sym)", address = 0x20001254L, size = 4, encoding = "unsigned"),
                SymbolNode(name = "pyro::g_ok", typeName = "uint8_t (sym)", address = 0x20001258L, size = 1, encoding = "unsigned"),
                // 真实 DWARF 节点不得被覆盖
                SymbolNode(name = "dwarf_kept", typeName = "int32_t", address = 0x20001300L, size = 4, encoding = "signed"),
                // 尺寸不匹配不得乱套类型
                SymbolNode(name = "imu_service_yaw", typeName = "uint64_t (sym)", address = 0x20001400L, size = 8, encoding = "unsigned"),
            )

            val enriched = SymtabSourceTypeResolver.enrich(listOf(dir), rawNodes)

            val yaw = enriched[0]
            assertEquals("float", yaw.typeName)
            assertEquals("float", yaw.encoding)
            assertEquals(4, yaw.size)

            val ready = enriched[1]
            assertEquals("int32_t", ready.typeName)
            assertEquals("signed", ready.encoding)

            val rounds = enriched[2]
            assertEquals("uint32_t", rounds.typeName)
            assertEquals("unsigned", rounds.encoding)

            val quat = enriched[3]
            assertEquals("float[4]", quat.typeName)
            assertEquals("composite", quat.encoding)
            assertEquals(4, quat.members.size)
            assertEquals("[0]", quat.members[0].name)
            assertEquals("float", quat.members[0].typeName)
            assertEquals("float", quat.members[0].encoding)
            assertEquals(0x20001000L, quat.members[0].address)
            assertEquals(0x2000100CL, quat.members[3].address)
            val scopeNode = ScopeTargetResolver.resolve("imu_service_quat[3]", enriched) { null }
            assertEquals(0x2000100CL, scopeNode?.address)
            assertEquals("float", scopeNode?.encoding)

            val gain = enriched[4]
            assertEquals("float", gain.typeName)
            assertEquals("float", gain.encoding)

            val ptr = enriched[5]
            assertTrue(ptr.isPointer)
            assertEquals("pointer", ptr.encoding)
            assertEquals("float *", ptr.typeName)

            val ok = enriched[6]
            assertEquals("bool", ok.typeName)
            assertEquals("bool", ok.encoding)

            val dwarfKept = enriched[7]
            assertEquals("int32_t", dwarfKept.typeName)
            assertFalse(SymtabSourceTypeResolver.isSymtabFallback(dwarfKept))

            val sizeMismatch = enriched[8]
            assertEquals("uint64_t (sym)", sizeMismatch.typeName)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveWatchFormatOverrideReinterpretsRawBytes() {
        val symNode = SymbolNode(
            name = "imu_service_yaw",
            typeName = "uint32_t (sym)",
            address = 0x20001230L,
            size = 4,
            encoding = "unsigned",
        )
        val rawFloatBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(12.5f).array()
        // 默认是无符号整数 + hex
        assertTrue(WatchValueFormatter.formatNativeValue(symNode, rawFloatBytes).contains("1095237632"))
        // 切换为 F32
        assertEquals("12.5", WatchValueFormatter.formatNativeValue(symNode, rawFloatBytes, "F32"))
        assertEquals("float", WatchValueFormatter.overrideDisplayType(symNode.typeName, "F32"))
        assertEquals("float", WatchValueFormatter.effectiveEncoding(symNode, "F32"))
        // 切换为 HEX
        assertEquals("0x41480000", WatchValueFormatter.formatNativeValue(symNode, rawFloatBytes, "HEX"))
    }
}
