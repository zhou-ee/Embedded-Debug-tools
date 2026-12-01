package org.embedded.monitor.mcp

import org.embedded.monitor.core.ScopeSample
import java.io.Writer
import java.math.BigDecimal
import java.nio.file.Files
import java.util.PriorityQueue

internal data class ScopeMcpCsvExport(val path: String, val rows: Int, val timeOriginNs: Long)

internal object ScopeMcpCsv {
    fun export(capture: ScopeMcpFrame): ScopeMcpCsvExport {
        val path = Files.createTempFile("embedded-scope-", ".csv")
        try {
            val (rows, origin) = Files.newBufferedWriter(path).use { write(it, capture.channels) }
            return ScopeMcpCsvExport(path.toAbsolutePath().toString(), rows, origin)
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(path) }
            throw error
        }
    }

    private class Cursor(val channel: Int, val samples: List<ScopeSample>, var index: Int = 0) {
        val sample get() = samples[index]
    }

    /** Each timestamp is written once. Missing values stay empty and timestamps are never synthesized. */
    internal fun write(writer: Writer, channels: List<ScopeMcpChannel>): Pair<Int, Long> {
        val stream = Stream(writer, channels)
        stream.append(channels)
        return stream.rowCount to checkNotNull(stream.originNs)
    }

    /** Shares the historical CSV layout while writing bounded batches in timeline order. */
    internal class Stream(private val writer: Writer, private val channels: List<ScopeMcpChannel>) {
        private val row = arrayOfNulls<ScopeSample>(channels.size)
        var originNs: Long? = null
            private set
        var rowCount = 0
            private set

        init {
            val labels = channels.map { it.name }
            val headers = listOf("scope_time_ns", "time_s") + labels + labels.map { "$it.gap_before" } +
                channels.filter { it.format.isUnsigned }.map { "${it.name}.unsigned_wraps" }
            writer.write(headers.joinToString(",") { quote(it) } + "\n")
        }

        fun append(batch: List<ScopeMcpChannel>) {
            val pending = PriorityQueue<Cursor>(compareBy { it.sample.timestampNanos })
            batch.forEachIndexed { index, channel ->
                if (channel.samples.isNotEmpty()) pending.add(Cursor(index, channel.samples))
            }
            val origin = originNs ?: pending.peek()?.sample?.timestampNanos ?: return
            originNs = origin
            while (pending.isNotEmpty()) {
                val timestamp = pending.peek().sample.timestampNanos
                row.fill(null)
                while (pending.peek()?.sample?.timestampNanos == timestamp) {
                    val cursor = pending.remove()
                    row[cursor.channel] = cursor.sample
                    cursor.index++
                    if (cursor.index < cursor.samples.size) pending.add(cursor)
                }
                writeRow(timestamp, origin)
                rowCount++
            }
        }

        private fun writeRow(timestamp: Long, origin: Long) {
            writer.write("$timestamp,${BigDecimal.valueOf(timestamp - origin, 9).stripTrailingZeros().toPlainString()}")
            channels.forEachIndexed { index, channel ->
                val raw = row[index]?.rawBits
                writer.write("," + (raw?.let { ScopeMcpData.value(it, channel.format) }?.toString() ?: ""))
            }
            row.forEach { sample -> writer.write("," + (sample?.gapBefore?.let { if (it) "1" else "0" } ?: "")) }
            channels.forEachIndexed { index, channel ->
                if (channel.format.isUnsigned) writer.write("," + (row[index]?.unsignedWraps?.toString() ?: ""))
            }
            writer.write("\n")
        }
    }

    private fun quote(value: String): String = if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
        "\"${value.replace("\"", "\"\"")}\""
    } else value
}
