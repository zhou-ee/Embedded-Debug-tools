package org.embedded.monitor.core

import java.io.Writer
import java.math.BigDecimal
import java.util.PriorityQueue

/** 按实际时间戳合并通道，缺失格留空，原始值不经过显示滤波。 */
object ScopeCsv {
    private class Cursor(val channel: Int, val series: List<ScopeSample>, var index: Int = 0) {
        val sample get() = series[index]
    }

    fun write(writer: Writer, variables: List<ScopeVariable>, snapshot: Map<Long, List<ScopeSample>>): Int =
        write(writer, variables, snapshot, null)

    internal fun write(writer: Writer, variables: List<ScopeVariable>, snapshot: Map<Long, List<ScopeSample>>, xAxis: ScopeXAxis?): Int {
        fun quoted(value: String): String =
            if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' })
                "\"${value.replace("\"", "\"\"")}\"" else value
        writer.write((listOf(quoted(xAxis?.channel?.name ?: "time")) + variables.map { quoted(it.name) }).joinToString(",") + "\n")
        val cursors = PriorityQueue<Cursor>(compareBy { it.sample.timestampNanos })
        variables.forEachIndexed { i, variable ->
            snapshot[variable.channelId]?.takeIf { it.isNotEmpty() }?.let { cursors.add(Cursor(i, it)) }
        }
        var rows = 0
        while (cursors.isNotEmpty()) {
            val timestamp = cursors.peek().sample.timestampNanos
            val cells = Array(variables.size) { "" }
            while (cursors.isNotEmpty() && cursors.peek().sample.timestampNanos == timestamp) {
                val cursor = cursors.remove()
                formatSampleCell(cursor.sample, variables[cursor.channel].format)?.let { cells[cursor.channel] = it }
                cursor.index++
                if (cursor.index < cursor.series.size) cursors.add(cursor)
            }
            val x = if (xAxis == null) BigDecimal.valueOf(timestamp, 9).toPlainString() else xAxis.valueAt(timestamp) ?: continue
            writer.write(x)
            writer.write("," + cells.joinToString(",") + "\n")
            rows++
        }
        return rows
    }

    /** 优先从无损 rawBits + 通道格式还原精确文本，避免 I32/U32/I64/U64/F64 被 Float 截断精度。 */
    private fun formatSampleCell(sample: ScopeSample, format: ValueFormat): String? {
        val bits = sample.rawBits
        if (bits != null) {
            return when (format) {
                ValueFormat.I8 -> bits.toByte().toString()
                ValueFormat.U8 -> (bits and 0xFFL).toString()
                ValueFormat.I16 -> bits.toShort().toString()
                ValueFormat.U16 -> (bits and 0xFFFFL).toString()
                ValueFormat.I32 -> bits.toInt().toString()
                ValueFormat.U32 -> (bits and 0xFFFF_FFFFL).toString()
                ValueFormat.I64 -> bits.toString()
                ValueFormat.U64 -> bits.toULong().toString()
                ValueFormat.F32 -> Float.fromBits(bits.toInt()).takeIf { it.isFinite() }?.toString()
                ValueFormat.F64 -> Double.fromBits(bits).takeIf { it.isFinite() }?.toString()
            }
        }
        return sample.value.takeIf { it.isFinite() }?.toString()
    }
}
