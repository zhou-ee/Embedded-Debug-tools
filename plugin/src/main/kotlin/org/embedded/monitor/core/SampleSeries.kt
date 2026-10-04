package org.embedded.monitor.core

import java.util.AbstractList
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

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

    private val chunks = CopyOnWriteArrayList<Array<ScopeSample>>()

    @Volatile
    private var tail: Array<ScopeSample?> = arrayOfNulls(chunkSize)

    @Volatile
    private var tailCount = 0

    private val appended = AtomicLong(0)

    /** 采样追加入口：缺样解码 + 空档判定 + 容量淘汰（语义同 ScopeSamples.append，
     *  返回值从布尔改为淘汰样本数）。需在 bufLock 内调用。 */
    fun appendSample(
        timestampNanos: Long, bytes: ByteArray?, variable: ScopeVariable,
        periodNanos: Long, capacity: Int,
    ): Int {
        val missing = bytes == null || bytes.size != variable.size
        val value = if (missing) Float.NaN else variable.format.decode(bytes)
        val previous = lastSample()
        val gap = previous != null &&
            ScopeSamples.isLongGap(previous.timestampNanos, timestampNanos, periodNanos)
        return append(ScopeSample(timestampNanos, value, gap), capacity)
    }

    /** 追加一个样本（需在 bufLock 内调用）；返回因容量淘汰的样本数。 */
    fun append(sample: ScopeSample, capacity: Int): Int {
        val t = tail
        val c = tailCount
        t[c] = sample
        tailCount = c + 1
        appended.incrementAndGet()
        if (c + 1 >= chunkSize) {
            @Suppress("UNCHECKED_CAST")
            chunks.add(t as Array<ScopeSample>)
            tail = arrayOfNulls(chunkSize)
            tailCount = 0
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
        val last = chunks.lastOrNull() ?: return null
        return last.lastOrNull()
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
            i = chunk.size - 1
            while (i >= 0) {
                val v = chunk[i]
                if (!v.value.isNaN()) return v.value
                i--
            }
        }
        return null
    }

    override val size: Int
        get() = chunks.size * chunkSize + tailCount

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
        if (c < cs.size) return cs[c][off]
        // 落在尾块：并发增长/旋转下的空槽回退（钳到当前最后有效样本）
        val t = tail
        val tc = tailCount
        (if (off < tc) t[off] else if (tc > 0) t[tc - 1] else null)?.let { return it }
        cs.lastOrNull()?.lastOrNull()?.let { return it }
        throw IndexOutOfBoundsException("index=$index size=$sz")
    }
}
