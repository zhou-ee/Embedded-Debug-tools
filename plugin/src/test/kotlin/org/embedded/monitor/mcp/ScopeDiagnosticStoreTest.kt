package org.embedded.monitor.mcp

import com.google.gson.JsonParser
import org.embedded.monitor.core.ScopeSample
import org.embedded.monitor.core.ValueFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ScopeDiagnosticStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun savingPastListLimitKeepsOldArchives() {
        val store = ScopeDiagnosticStore(temp.newFolder().toPath())
        val snapshot = capture()
        val baseline = store.save(snapshot, "Baseline")
        Files.setLastModifiedTime(Path.of(baseline.path), FileTime.fromMillis(1))
        repeat(100) { store.save(snapshot, null) }

        assertEquals(100, store.list().size)
        assertTrue(store.list().none { it.recordId == baseline.record.recordId })
        assertEquals(baseline.record, store.details(baseline.record.recordId).record)
        assertEquals(snapshot.context, store.replay(baseline.record.recordId).context)
    }

    @Test
    fun storesRawDataAndDebuggerEvidenceAndCanReopenItFromDisk() {
        val directory = temp.newFolder().toPath()
        val original = capture()
        val first = ScopeDiagnosticStore(directory).save(original, "Baseline")
        val restarted = ScopeDiagnosticStore(directory)
        assertEquals(listOf(first.record), restarted.list())
        val replay = restarted.replay(first.record.recordId)
        assertEquals(original.sourceStreamId, replay.sourceStreamId)
        assertEquals(original.context, replay.context)
        assertEquals(original.incident, replay.incident)
        assertEquals(listOf(-1L, null, -2L), replay.channels.single().samples.map { it.rawBits })
        assertEquals(listOf(100L, 103L, 105L), replay.channels.single().samples.map { it.timestampNanos })
        assertEquals(listOf(false, true, false), replay.channels.single().samples.map { it.gapBefore })
        assertEquals(2, replay.channels.single().samples.last().unsignedWraps)
        assertEquals(first.record.recordId, restarted.details(first.record.recordId).scope.streamId)
        ZipFile(Path.of(first.path).toFile()).use { zip ->
            val text = zip.getInputStream(zip.getEntry("waveform.csv")).bufferedReader().use { it.readText() }
            assertTrue(text.contains("18446744073709551615"))
        }
        val second = restarted.save(capture("Blocked", pc = "0x20"), "After change")
        val comparison = restarted.compare(first.record.recordId, second.record.recordId)
        assertEquals("counter", comparison.channels.single().name)
        assertEquals("Running", comparison.freeRtosChanges.single().baseline?.get("state"))
        assertEquals("Blocked", comparison.freeRtosChanges.single().current?.get("state"))
        val register = comparison.debuggerSections.getValue("registers").changes.single()
        assertEquals("/registers/pc/hexValue", register.path)
        assertEquals("\"0x10\"", register.baseline)
        assertEquals("\"0x20\"", register.current)
        val svd = comparison.debuggerSections.getValue("svd")
        assertEquals("partial", svd.currentState)
        assertTrue(svd.changes.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { restarted.replay("../" + first.record.recordId) }
    }

    @Test
    fun rejectsWrongProjectFirmwareSessionAndNativeResult() {
        val original = capture()
        val pause = checkNotNull(original.incident).pause
        val scope = original.copy(incident = null)
        assertEquals(5L, ScopeMcpIncidents.verify(scope, pause))
        val context = checkNotNull(pause.context)
        listOf(context.copy(projectPath = "another-project"), context.copy(debugSessionKey = "other"),
            context.copy(firmware = ScopeMcpFirmware("main.elf", "other"))).forEach {
            assertThrows(IllegalArgumentException::class.java) { ScopeMcpIncidents.verify(scope, pause.copy(context = it)) }
        }
        val wrong = JsonParser.parseString("""{"sessionId":"wrong"}""").asJsonObject
        assertThrows(IllegalArgumentException::class.java) {
            ScopeMcpIncidents.attach(scope, pause, "xdebug_get_registers", wrong, "expected")
        }
    }

    @Test
    fun rejectsCorruptNullFieldsAndOversizedDecompressedManifestWithoutBreakingList() {
        val directory = temp.newFolder().toPath()
        val store = ScopeDiagnosticStore(directory)
        val valid = store.save(capture(), "Valid")

        // 1. Gson 反序列化绕过 Kotlin 非空声明的坏归档：details 抛 IllegalArgumentException，list 跳过不炸
        val nullId = "record-${UUID.randomUUID()}"
        val nullFile = directory.resolve("$nullId.edt-record.zip")
        ZipOutputStream(Files.newOutputStream(nullFile)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            val badJson = """{"schema":1,"record":{"recordId":"$nullId","title":null,"bounds":{"fromNs":0,"toNs":10}},"frame":{"channels":[{"id":null}],"captureBounds":{"fromNs":0,"toNs":10}}}"""
            zip.write(badJson.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        assertThrows(IllegalArgumentException::class.java) { store.details(nullId) }

        // 2. 实际解压字节超 8 MiB 的 ZIP 条目必须被 BoundedInputStream 拦截
        val bombId = "record-${UUID.randomUUID()}"
        val bombFile = directory.resolve("$bombId.edt-record.zip")
        ZipOutputStream(Files.newOutputStream(bombFile)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            val chunk = ByteArray(64 * 1024) { ' '.code.toByte() }
            repeat(132) { zip.write(chunk) } // > 8 MiB decompressed
            zip.closeEntry()
        }
        assertThrows(IllegalArgumentException::class.java) { store.details(bombId) }

        // 坏归档不得阻断正常记录枚举
        assertEquals(listOf(valid.record), store.list())
    }

    private fun capture(state: String = "Running", pc: String = "0x10"): ScopeMcpFrame {
        val context = ScopeMcpContext("Firmware", "project", ScopeMcpFirmware("main.elf", "sha256"), "session")
        val channel = ScopeMcpChannel("counter", "counter", ValueFormat.U64, false, true, 100, 105, listOf(
            ScopeSample(100, 0f, rawBits = -1L),
            ScopeSample(103, Float.NaN, gapBefore = true),
            ScopeSample(105, 0f, rawBits = -2L, unsignedWraps = 2),
        ))
        val pause = ScopeMcpDebugPause("pause", "live-source", 56, 110, "debug", "session", context)
        val result = JsonParser.parseString("""{"sessionId":"debug","tasks":[{"name":"worker","state":"$state"}]}""").asJsonObject
        val pcValue = """{"name":"pc","hexValue":"$pc"}"""
        val spValue = """{"name":"sp","hexValue":"0x30"}"""
        val registers = if (state == "Running") "$pcValue,$spValue" else "$spValue,$pcValue"
        val registerResult = JsonParser.parseString("""{"sessionId":"$state","registers":[$registers]}""").asJsonObject
        val svdRegisters = if (state == "Running") """{"name":"DEVICE.DATA","value":"1"}""" else ""
        val svdResult = JsonParser.parseString("""{"registers":[$svdRegisters]}""").asJsonObject
        val incident = ScopeMcpIncident(pause, 5, emptyMap(), "debug", mapOf(
            "freertos" to ScopeMcpSnapshotSection("ok", result),
            "registers" to ScopeMcpSnapshotSection("ok", registerResult),
            "svd" to ScopeMcpSnapshotSection(if (state == "Running") "ok" else "partial", svdResult),
        ))
        return ScopeMcpFrame("capture-test", "halted", false, "rtt", 1000.0, 0, 0, null,
            listOf(channel), captureBounds = ScopeMcpBounds(100, 105), context = context, sourceStreamId = "live-source", incident = incident)
    }
}
