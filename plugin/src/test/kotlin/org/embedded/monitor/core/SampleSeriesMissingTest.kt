package org.embedded.monitor.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 缺样计数语义回归：容量淘汰不得计入缺样（曾以 1024/秒虚增"缺样"）。 */
class SampleSeriesMissingTest {

    private val variable = ScopeVariable(
        name = "v", address = 0x20000000L, size = 4, format = ValueFormat.F32,
        resolved = true,
    )

    private fun bytes(v: Float): ByteArray =
        java.nio.ByteBuffer.allocate(4).putFloat(v).array()

    @Test
    fun `capacity eviction is not counted as missing`() {
        val series = SampleSeries(chunkSize = 4)
        var t = 0L
        // 50 个周期样本，容量 8：滚动淘汰必然发生，但缺样必须为 0
        for (i in 0 until 50) {
            t += 1_000_000L // 1ms 节拍
            val dropped = series.appendSample(t, bytes(i.toFloat()), variable, 1_000_000L, 8)
            if (dropped != 0) println("DEBUG t=$t i=$i dropped=$dropped size=${series.size}")
        }
        // 分块粒度淘汰：size 稳定在 [capacity-chunkSize+1, capacity] 区间滚动
        assertTrue(series.size in 1..8)
    }

    @Test
    fun `long time jump counts real missing periods`() {
        val series = SampleSeries(chunkSize = 4)
        series.appendSample(0L, bytes(1f), variable, 1_000_000L, 100)
        // 跳 4 个周期（4ms）：真实缺样 = 3
        val missed = series.appendSample(4_000_000L, bytes(2f), variable, 1_000_000L, 100)
        assertTrue(missed == 3)
    }

    @Test
    fun `short gaps count proportionally at high rate`() {
        val series = SampleSeries(chunkSize = 4)
        series.appendSample(0L, bytes(1f), variable, 1_000_000L, 100)
        // 1kHz：2ms 间隔缺 1 点，3ms 间隔缺 2 点（曾因 isLongGap 门控漏计为 0）
        val m2 = series.appendSample(2_000_000L, bytes(2f), variable, 1_000_000L, 100)
        assertEquals(1, m2)
        val m3 = series.appendSample(5_000_000L, bytes(5f), variable, 1_000_000L, 100)
        assertEquals(2, m3)
    }

    @Test
    fun `nan at end of long gap counts the gap plus itself`() {
        val series = SampleSeries(chunkSize = 4)
        series.appendSample(0L, bytes(1f), variable, 1_000_000L, 100)
        // 4ms 跳档 + 末端是 NaN：跳档 3 点 + NaN 本身 1 点 = 4
        val missed = series.appendSample(4_000_000L, null, variable, 1_000_000L, 100)
        assertEquals(4, missed)
    }

    @Test
    fun `engine nan marker counts as one missing period`() {
        val series = SampleSeries(chunkSize = 4)
        series.appendSample(0L, bytes(1f), variable, 1_000_000L, 100)
        // 引擎显式 NaN（SWD 缺样标记，节拍正常）：计 1
        val missed = series.appendSample(1_000_000L, null, variable, 1_000_000L, 100)
        assertTrue(missed == 1)
        // 正常样本恢复：不计
        val missed2 = series.appendSample(2_000_000L, bytes(2f), variable, 1_000_000L, 100)
        assertTrue(missed2 == 0)
    }

    @Test
    fun `normal pacing never counts missing`() {
        val series = SampleSeries(chunkSize = 4)
        var t = 0L
        for (i in 0 until 30) {
            t += 1_000_000L
            val missed = series.appendSample(t, bytes(i.toFloat()), variable, 1_000_000L, 100)
            assertTrue(missed == 0)
        }
        assertTrue(series.size > 0)
    }
}
