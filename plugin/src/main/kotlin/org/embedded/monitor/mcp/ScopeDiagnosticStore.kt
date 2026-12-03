package org.embedded.monitor.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import org.embedded.monitor.core.ScopeSample
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.AtomicMoveNotSupportedException
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal data class ScopeDiagnosticRecord(
    val recordId: String,
    val title: String,
    val savedAtEpochMs: Long,
    val captureId: String,
    val context: ScopeMcpContext?,
    val bounds: ScopeMcpBounds,
    val channels: List<String>,
    val hasSnapshot: Boolean,
)

internal data class ScopeDiagnosticDetails(val record: ScopeDiagnosticRecord, val path: String, val scope: ScopeMcpStatus)

internal data class ScopeDiagnosticComparison(
    val baseline: ScopeDiagnosticRecord,
    val current: ScopeDiagnosticRecord,
    val channels: List<ScopeDiagnosticChannelComparison>,
    val freeRtosChanges: List<ScopeDiagnosticObjectChange>,
    val debuggerSections: Map<String, ScopeDiagnosticSectionComparison>,
)

internal data class ScopeDiagnosticSectionComparison(
    val baselineState: String,
    val currentState: String,
    val changes: List<ScopeDiagnosticFieldChange>,
    val truncated: Boolean,
)

internal data class ScopeDiagnosticFieldChange(val path: String, val baseline: String?, val current: String?)

internal data class ScopeDiagnosticChannelComparison(
    val name: String,
    val format: String,
    val baseline: ScopeMcpStatistics,
    val current: ScopeMcpStatistics,
    val meanChange: Double?,
)

internal data class ScopeDiagnosticObjectChange(
    val kind: String, val name: String, val baseline: Map<String, String>?, val current: Map<String, String>?,
)

internal class ScopeDiagnosticStore(private val directory: Path) {
    private data class Manifest(val schema: Int, val record: ScopeDiagnosticRecord, val frame: ScopeMcpFrame)

    fun save(frame: ScopeMcpFrame, title: String?): ScopeDiagnosticDetails {
        val bounds = requireNotNull(frame.captureBounds) { "Save a completed capture before creating a diagnostic record." }
        require(frame.channels.any { it.samples.isNotEmpty() }) { "The capture has no samples." }
        require(title == null || (title.isNotBlank() && title.length <= 120 && title.none { it.isISOControl() })) {
            "The record title must be 1–120 characters on one line."
        }
        val id = "record-${UUID.randomUUID()}"
        val record = ScopeDiagnosticRecord(id, title ?: "波形记录", System.currentTimeMillis(), frame.id,
            frame.context, bounds, frame.channels.map { it.name }, frame.incident != null || frame.timeline.orEmpty().any { it.fault != null })
        val manifest = Manifest(SCHEMA, record, frame.copy(channels = frame.channels.map { it.copy(samples = emptyList()) }))
        val metadata = gson.toJson(manifest).toByteArray(Charsets.UTF_8)
        require(metadata.size <= MANIFEST_LIMIT) { "The diagnostic metadata exceeds the archive limit." }
        Files.createDirectories(directory)
        val file = file(id)
        val pending = Files.createTempFile(directory, ".pending-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(pending)).use { zip ->
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(metadata)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(SAMPLES))
                val output = DataOutputStream(zip)
                frame.channels.forEach { channel ->
                    ScopeMcpData.checkCaptureSize(channel.samples.size)
                    output.writeInt(channel.samples.size)
                    for (point in channel.samples) {
                        output.writeLong(point.timestampNanos)
                        output.writeBoolean(point.gapBefore)
                        output.writeLong(point.unsignedWraps)
                        val bits = point.rawBits
                        output.writeBoolean(bits != null)
                        if (bits != null) output.writeLong(bits)
                    }
                }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("waveform.csv"))
                val writer = OutputStreamWriter(zip, Charsets.UTF_8).buffered()
                ScopeMcpCsv.write(writer, frame.channels)
                writer.flush()
                zip.closeEntry()
            }
            try {
                Files.move(pending, file, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(pending, file)
            }
            pruneOldRecords()
        } finally {
            Files.deleteIfExists(pending)
        }
        return ScopeDiagnosticDetails(record, file.toString(), frame.copy(id = id).status())
    }

    private fun pruneOldRecords() {
        runCatching {
            val all = Files.list(directory).use { paths ->
                paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && RECORD_FILE.matches(it.fileName.toString()) }
                    .sorted(compareByDescending<Path> { Files.getLastModifiedTime(it).toMillis() })
                    .toList()
            }
            for (stale in all.drop(MAX_RECORDS)) {
                runCatching { Files.deleteIfExists(stale) }
            }
        }
    }

    fun list(): List<ScopeDiagnosticRecord> {
        if (!Files.isDirectory(directory)) return emptyList()
        val newest = Files.list(directory).use { paths ->
            paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && RECORD_FILE.matches(it.fileName.toString()) }
                .sorted(compareByDescending<Path> { Files.getLastModifiedTime(it).toMillis() }).limit(MAX_RECORDS.toLong()).toList()
        }
        return newest.mapNotNull { path ->
            try {
                ZipFile(path.toFile()).use { manifest(it, path.fileName.toString().removeSuffix(SUFFIX)).record }
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }
    }

    fun details(id: String): ScopeDiagnosticDetails = open(id) { zip, data ->
        ScopeDiagnosticDetails(data.record, file(id).toString(), data.frame.copy(id = id).status())
    }

    fun replay(id: String): ScopeMcpFrame = loadRecordAndFrame(id).second

    private fun loadRecordAndFrame(id: String): Pair<ScopeDiagnosticRecord, ScopeMcpFrame> = open(id) { zip, data ->
        val bounds = data.record.bounds
        val channels = DataInputStream(boundedEntryStream(zip, SAMPLES, SAMPLES_LIMIT)).use { input ->
            val decoded = data.frame.channels.map { channel ->
                val count = input.readInt()
                require(count in 0..ScopeMcpData.MAX_CAPTURE_POINTS_PER_CHANNEL) { "Invalid diagnostic sample count." }
                var previous = -1L
                val samples = List(count) {
                    val time = input.readLong()
                    require(time in bounds.fromNs..bounds.toNs && time > previous) { "Invalid diagnostic sample timestamp." }
                    previous = time
                    val gap = input.readBoolean()
                    val wraps = input.readLong()
                    val bits = if (input.readBoolean()) input.readLong() else null
                    val sample = ScopeSample(time, Float.NaN, gap, bits, wraps)
                    sample.copy(value = ScopeMcpAnalysis.numeric(sample, channel.format)?.toFloat() ?: Float.NaN)
                }
                channel.copy(samples = samples)
            }
            require(input.read() == -1) { "Unexpected diagnostic sample data." }
            decoded
        }
        data.record to data.frame.copy(id = id, channels = channels)
    }

    fun compare(baseline: String, current: String): ScopeDiagnosticComparison {
        require(baseline != current) { "Choose two different diagnostic records." }
        val (leftRecord, left) = loadRecordAndFrame(baseline)
        val (rightRecord, right) = loadRecordAndFrame(current)
        val firstChannels = left.channels.groupBy { it.name to it.format }
        val secondChannels = right.channels.groupBy { it.name to it.format }
        val channels = firstChannels.mapNotNull { (key, matches) ->
            val a = matches.singleOrNull() ?: return@mapNotNull null
            val b = secondChannels[key]?.singleOrNull() ?: return@mapNotNull null
            val first = ScopeMcpAnalysis.statistics(a)
            val second = ScopeMcpAnalysis.statistics(b)
            val change = first.mean?.let { start -> second.mean?.let { (it - start).takeIf(Double::isFinite) } }
            ScopeDiagnosticChannelComparison(a.name, a.format.name, first, second, change)
        }
        val debugger = listOf("stack", "registers", "svd").mapNotNull { name ->
            val before = left.incident?.section(name)
            val after = right.incident?.section(name)
            if (before == null && after == null) null else name to compareSection(before, after)
        }.toMap()
        return ScopeDiagnosticComparison(leftRecord, rightRecord, channels,
            compareFreeRtos(left, right), debugger)
    }

    private fun compareSection(before: ScopeMcpSnapshotSection?, after: ScopeMcpSnapshotSection?): ScopeDiagnosticSectionComparison {
        val changes = mutableListOf<ScopeDiagnosticFieldChange>()
        val compareMissing = before?.state == "ok" && after?.state == "ok"
        fun compare(path: String, left: JsonElement?, right: JsonElement?, depth: Int) {
            if (changes.size > 128 || left == right || (!compareMissing && (left == null || right == null))) return
            fun child(key: String) = "$path/${key.replace("~", "~0").replace("/", "~1")}"
            when {
                depth < 12 && left is JsonObject && right is JsonObject -> (left.keySet() + right.keySet()).sorted()
                    .filterNot { depth == 0 && it == "sessionId" }
                    .forEach { compare(child(it), left.get(it), right.get(it), depth + 1) }
                depth < 12 && left is JsonArray && right is JsonArray -> {
                    val a = namedEntries(left)
                    val b = namedEntries(right)
                    if (a != null && b != null) {
                        (a.keys + b.keys).sorted().forEach { compare(child(it), a[it], b[it], depth + 1) }
                    } else {
                        repeat(maxOf(left.size(), right.size())) { index ->
                            compare(child(index.toString()), left.getOrNull(index), right.getOrNull(index), depth + 1)
                        }
                    }
                }
                else -> changes += ScopeDiagnosticFieldChange(path, left?.preview(), right?.preview())
            }
        }
        if (before?.result != null && after?.result != null) compare("", before.result, after.result, 0)
        return ScopeDiagnosticSectionComparison(before?.state ?: "not_recorded", after?.state ?: "not_recorded",
            changes.take(128), changes.size > 128)
    }

    private fun namedEntries(values: JsonArray): Map<String, JsonElement>? {
        val named = linkedMapOf<String, JsonElement>()
        for (element in values) {
            val name = (element as? JsonObject)?.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString?.takeIf { it.isNotBlank() } ?: return null
            if (named.put(name, element) != null) return null
        }
        return named
    }

    private fun JsonArray.getOrNull(index: Int) = if (index < size()) get(index) else null

    private fun JsonElement.preview(): String = toString().let { if (it.length > 512) it.take(511) + "…" else it }

    private fun ScopeMcpIncident.section(name: String): ScopeMcpSnapshotSection? = collected?.get(name)
        ?: clientSuppliedResults[McpDebugSnapshot.namesBySection.getValue(name)]?.let { ScopeMcpSnapshotSection("ok", it) }

    private fun compareFreeRtos(left: ScopeMcpFrame, right: ScopeMcpFrame): List<ScopeDiagnosticObjectChange> {
        fun values(frame: ScopeMcpFrame): JsonObject? = frame.incident?.let {
            it.collected?.get("freertos")?.result ?: it.clientSuppliedResults["xdebug_read_freertos_objects"]
        }
        val first = values(left) ?: return emptyList()
        val second = values(right) ?: return emptyList()
        return listOf(
            "tasks" to listOf("state", "currentPriority", "stackHighWaterMark", "eventObject"),
            "queues" to listOf("type", "currentLength", "maxLength", "waitingToReceive", "waitingToSend"),
            "timers" to listOf("period", "status", "callback"),
        ).flatMap { (kind, keys) ->
            fun objects(value: JsonObject) = value.get(kind)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
                val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val name = item.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                name to keys.mapNotNull { key -> item.get(key)?.takeIf { it.isJsonPrimitive }?.let { key to it.asString } }.toMap()
            }.orEmpty().groupBy({ it.first }, { it.second })
            val a = objects(first)
            val b = objects(second)
            (a.keys + b.keys).mapNotNull { name ->
                if ((a[name]?.size ?: 0) > 1 || (b[name]?.size ?: 0) > 1) return@mapNotNull null
                val before = a[name]?.singleOrNull()
                val after = b[name]?.singleOrNull()
                if (before == after) null else ScopeDiagnosticObjectChange(kind, name, before, after)
            }
        }.take(128)
    }

    private fun <T> open(id: String, read: (ZipFile, Manifest) -> T): T {
        val path = file(id)
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Diagnostic record is unavailable in this project." }
        return ZipFile(path.toFile()).use { read(it, manifest(it, id)) }
    }

    private fun manifest(zip: ZipFile, id: String): Manifest {
        val result = try {
            boundedEntryStream(zip, MANIFEST, MANIFEST_LIMIT.toLong()).bufferedReader(Charsets.UTF_8).use {
                gson.fromJson(it, Manifest::class.java)
            }
        } catch (_: JsonParseException) {
            throw IllegalArgumentException("Invalid diagnostic record manifest.")
        }
        require(result != null && result.schema == SCHEMA) { "Unsupported diagnostic record." }
        val record = requireNotNull(result.record) { "Missing diagnostic record metadata." }
        val frame = requireNotNull(result.frame) { "Missing diagnostic scope context." }
        val bounds = requireNotNull(record.bounds) { "Missing diagnostic record bounds." }
        // Gson 反射反序列化会绕过 Kotlin 非空声明：逐项校验反序列化后所有非空字段，防 NPE / 坏档污染
        @Suppress("SENSELESS_COMPARISON")
        require(
            record.recordId == id &&
                record.title != null &&
                record.captureId != null &&
                record.channels != null &&
                record.channels.all { it != null } &&
                frame.id != null &&
                frame.state != null &&
                frame.selectedSource != null &&
                frame.channels != null &&
                frame.captureBounds == bounds &&
                bounds.fromNs >= 0 &&
                bounds.toNs >= bounds.fromNs &&
                frame.channels.all { ch ->
                    ch != null && ch.id != null && ch.name != null && ch.format != null && ch.samples != null
                } &&
                (frame.timeline == null || frame.timeline.all {
                    it != null && it.streamId != null && it.kind != null && it.clock != null && it.detail != null
                }),
        ) { "Invalid diagnostic record metadata." }
        ScopeMcpData.validateChannels(frame.channels.map { it.id })
        return result
    }

    /** 读取 ZIP 条目并按实际解压字节数强制封顶，防御伪造 ZipEntry.size 头的解压炸弹。 */
    private fun boundedEntryStream(zip: ZipFile, name: String, maxBytes: Long): InputStream {
        val entry = requireNotNull(zip.getEntry(name)?.takeIf { !it.isDirectory && it.size != 0L && it.size <= maxBytes }) {
            "Invalid diagnostic archive entry $name."
        }
        return BoundedInputStream(zip.getInputStream(entry), maxBytes, name)
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val limit: Long,
        private val entryName: String,
    ) : InputStream() {
        private var readBytes = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) {
                readBytes++
                if (readBytes > limit) throw IllegalArgumentException("Diagnostic archive entry $entryName exceeds size limit.")
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val remaining = limit - readBytes
            val toRead = if (remaining < 0) 1 else minOf(len.toLong(), remaining + 1).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) {
                readBytes += n
                if (readBytes > limit) throw IllegalArgumentException("Diagnostic archive entry $entryName exceeds size limit.")
            }
            return n
        }

        override fun close() = delegate.close()
    }

    private fun file(id: String): Path {
        require(RECORD_ID.matches(id)) { "Invalid diagnostic record ID." }
        return directory.resolve(id + SUFFIX)
    }

    companion object {
        private val gson = GsonBuilder().serializeNulls().create()
        private const val SCHEMA = 1
        private const val MAX_RECORDS = 100
        private const val MANIFEST = "manifest.json"
        private const val MANIFEST_LIMIT = 8 * 1024 * 1024
        private const val SAMPLES = "samples.bin"
        private const val SAMPLES_LIMIT = 16_777_216L
        private const val SUFFIX = ".edt-record.zip"
        private val RECORD_ID = Regex("record-[0-9a-f-]{36}")
        private val RECORD_FILE = Regex(RECORD_ID.pattern + Regex.escape(SUFFIX))
    }
}

@Service(Service.Level.PROJECT)
internal class ScopeDiagnostics(project: Project) {
    val store: ScopeDiagnosticStore = ScopeDiagnosticStore(Path.of(PathManager.getConfigPath(), "embedded-monitor", "diagnostics",
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            (project.presentableUrl ?: project.name).toByteArray(Charsets.UTF_8),
        ))))

    companion object {
        fun getInstance(project: Project): ScopeDiagnostics = project.service()
    }
}
