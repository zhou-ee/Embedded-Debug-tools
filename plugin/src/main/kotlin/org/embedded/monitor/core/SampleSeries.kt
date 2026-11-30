package org.embedded.monitor.core

import java.util.AbstractList
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 采样序列：分块不可变 + 尾块预分配的追加型 [List]<[ScopeSample]>。
 *
 * 解决快照克隆 GC churn（治本）：旧实现 30-20Hz 全量 ArrayList 克隆
 * （最多 15 万点引用/次，~36MB/s 分配率）引发频繁新生代 GC——整机卡顿。
 * 现在快照直接共享本实例（零拷贝），并发安全由结构保证：
 * - 冻结块：写满即冻结为不可变数组，进入 CopyOnWriteArrayList（头淘汰 O(n/块)）；
 * - 尾块：预分配数组 + [volatile] count，append 只写槽位（无结构变更），
 *   JMM 上 volatile count 释放保证槽位写入对无锁读方（EDT 绘制）可见；
 * - [get] 对并发头淘汰/增长做钳位与空槽回退，迭代永不越界不抛 CME。
 *
 * 容量淘汰为分块粒度（chunkSize 对齐），返回给调用方的 dropped 计数按块计。
 */
class SampleSeries(private val chunkSize: Int = 1024) : AbstractList<ScopeSample>() {

    /** 冻结块：不可变样本数组 + 块内时间戳极值（乱序防御语义与全扫严格一致：
     *  全局 min/max = 各块 min/max 与尾块运行极值的合并）。 */
    private class FrozenChunk(val samples: Array<ScopeSample>, val minNanos: Long, val maxNanos: Long)

    private val chunks = CopyOnWriteArrayList<FrozenChunk>()

    @Volatile
    private var tail: Array<ScopeSample?> = arrayOfNulls(chunkSize)

    @Volatile
    private var tailCount = 0

    /** 尾块运行极值（append 时增量维护） */
    @Volatile private var tailMinNanos = Long.MAX_VALUE
    @Volatile private var tailMaxNanos = Long.MIN_VALUE
    private var previousCounterBits = 0L
    private var previousCounterTime = 0L
    private var counterStarted = false
    private var elapsedTicks = 0L
    private var counterGapNanos = 0L

    /** 采样追加入口：缺样解码 + 空档判定 + 容量淘汰。需在 bufLock 内调用。
     *  返回值 = 真实缺样周期数（长跳档按节拍折算 + 引擎显式 NaN 标记）；
     *  容量淘汰是环形缓冲的正常滚动，不计入缺样——此前把淘汰计入导致
     *  系列填满（50s@1kHz）后"缺样"以 1024/秒 永久虚增。 */
    fun appendSample(
        timestampNanos: Long, bytes: ByteArray?, variable: ScopeVariable,
        periodNanos: Long, capacity: Int, breakBefore: Boolean = false,
    ): Int {
        val raw = bytes?.takeIf { it.size == variable.size }
        val missing = raw == null
        val format = variable.format
        val previous = lastSample()
        val gap = previous != null &&
            (breakBefore || ScopeSamples.isLongGap(previous.timestampNanos, timestampNanos, periodNanos))
        // 真实缺样 = 与前有效点之间按节拍折算的跳档周期数（2ms/3ms 间隔
        // 在 1kHz 下分别缺 1/2 点）+ 引擎显式 NaN 标记。不再以 isLongGap
        // 为门控——短空档曾全部漏计
        val missed = if (previous != null && periodNanos > 0 && !breakBefore) {
            val skippedPeriods =
                ((timestampNanos - previous.timestampNanos) / periodNanos - 1)
                    .coerceAtLeast(0)
            skippedPeriods.toInt() + if (missing) 1 else 0
        } else {
            if (missing) 1 else 0
        }
        val sample = when {
            raw == null -> ScopeSample(timestampNanos, Float.NaN, gap)
            !format.isInteger -> ScopeSample(timestampNanos, format.decode(raw), gap)
            else -> {
                val bits = format.counterBits(raw)
                if (counterStarted) {
                    val mask = if (format.byteSize == 8) -1L else (1L shl (format.byteSize * 8)) - 1
                    val delta = (bits - previousCounterBits) and mask
                    // A natural wrap has a small forward modular delta. A known rebind
                    // or a backward jump starts a new segment, bridged by elapsed host time.
                    if (breakBefore || delta < 0 || delta > mask.ushr(1)) {
                        counterGapNanos = addCounterPosition(counterGapNanos, (timestampNanos - previousCounterTime).coerceAtLeast(0))
                    } else {
                        elapsedTicks = addCounterPosition(elapsedTicks, delta)
                    }
                }
                counterStarted = true
                previousCounterBits = bits
                previousCounterTime = timestampNanos
                ScopeSample(timestampNanos, format.integerAsFloat(bits), gap, elapsedTicks, counterGapNanos)
            }
        }
        append(sample, capacity)
        return missed
    }

    private fun addCounterPosition(current: Long, delta: Long): Long =
        current + delta.coerceAtMost(Long.MAX_VALUE - current)

    /** 追加一个样本（需在 bufLock 内调用）；返回因容量淘汰的样本数。 */
    fun append(sample: ScopeSample, capacity: Int): Int {
        val t = tail
        val c = tailCount
        t[c] = sample
        tailCount = c + 1
        if (sample.timestampNanos < tailMinNanos) tailMinNanos = sample.timestampNanos
        if (sample.timestampNanos > tailMaxNanos) tailMaxNanos = sample.timestampNanos
        if (c + 1 >= chunkSize) {
            @Suppress("UNCHECKED_CAST")
            val frozen = t as Array<ScopeSample>
            var lo = Long.MAX_VALUE
            var hi = Long.MIN_VALUE
            for (s in frozen) {
                if (s.timestampNanos < lo) lo = s.timestampNanos
                if (s.timestampNanos > hi) hi = s.timestampNanos
            }
            chunks.add(FrozenChunk(frozen, lo, hi))
            tail = arrayOfNulls(chunkSize)
            tailCount = 0
            tailMinNanos = Long.MAX_VALUE
            tailMaxNanos = Long.MIN_VALUE
        }
        return trimTo(capacity)
    }

    private fun trimTo(capacity: Int): Int {
        var dropped = 0
        while (chunks.isNotEmpty() && chunks.size * chunkSize + tailCount > capacity) {
            chunks.removeAt(0)
            dropped += chunkSize
        }
        return dropped
    }

    /** 末样本（含 NaN），空序列返回 null——空档判定用前一时间戳。 */
    fun lastSample(): ScopeSample? {
        val c = tailCount
        if (c > 0) return tail[c - 1]
        return chunks.lastOrNull()?.samples?.lastOrNull()
    }

    /** 末有效值（跳过 NaN），O(尾块长度)——表格快速查询。 */
    fun lastValidValue(): Float? {
        val c = tailCount
        var i = c - 1
        val t = tail
        while (i >= 0) {
            t[i]?.let { if (!it.value.isNaN()) return it.value }
            i--
        }
        for (chunk in chunks.asReversed()) {
            i = chunk.samples.size - 1
            while (i >= 0) {
                val v = chunk.samples[i]
                if (!v.value.isNaN()) return v.value
                i--
            }
        }
        return null
    }

    override val size: Int
        get() = chunks.size * chunkSize + tailCount

    /** Capture a stable view while the caller holds the same lock used for append. */
    fun freeze(): List<ScopeSample> {
        val frozen = chunks.toTypedArray()
        val remainder = tail.copyOf(tailCount)
        val frozenSize = frozen.size * chunkSize
        return object : AbstractList<ScopeSample>(), RandomAccess {
            override val size: Int = frozenSize + remainder.size

            override fun get(index: Int): ScopeSample {
                java.util.Objects.checkIndex(index, size)
                return if (index < frozenSize) frozen[index / chunkSize].samples[index % chunkSize]
                    else checkNotNull(remainder[index - frozenSize])
            }
        }
    }

    /** 全序列时间戳极值（O(块数)）：乱序数据下与逐点全扫严格一致。 */
    fun nanosRange(): Pair<Long, Long>? {
        var lo = tailMinNanos
        var hi = tailMaxNanos
        for (chunk in chunks) {
            if (chunk.minNanos < lo) lo = chunk.minNanos
            if (chunk.maxNanos > hi) hi = chunk.maxNanos
        }
        return if (lo == Long.MAX_VALUE || hi == Long.MIN_VALUE) null else lo to hi
    }

    override fun get(index: Int): ScopeSample {
        val sz = size
        require(sz > 0) { "empty SampleSeries" }
        val i = when {
            index < 0 -> 0
            index >= sz -> sz - 1
            else -> index
        }
        val c = i / chunkSize
        val off = i % chunkSize
        val cs = chunks
        if (c < cs.size) return cs[c].samples[off]
        // 落在尾块：并发增长/旋转下的空槽回退（钳到当前最后有效样本）
        val t = tail
        val tc = tailCount
        (if (off < tc) t[off] else if (tc > 0) t[tc - 1] else null)?.let { return it }
        cs.lastOrNull()?.samples?.lastOrNull()?.let { return it }
        throw IndexOutOfBoundsException("index=$index size=$sz")
    }
}
