package org.embedded.monitor.core

import java.util.AbstractList
import kotlin.math.abs

/** Immutable projected samples with a reusable index for each acquisition-order block. */
internal class ScopeXYSeries(
    private val samples: List<ScopeSample>,
    private val blocks: List<Block>,
) : AbstractList<ScopeSample>(), RandomAccess {
    override val size: Int get() = samples.size
    override fun get(index: Int): ScopeSample = samples[index]

    internal class Block(val samples: List<ScopeSample>) {
        val minX: Double
        val maxX: Double
        val minY: Float
        val maxY: Float
        private val byX: IntArray

        init {
            var xMin = Double.POSITIVE_INFINITY
            var xMax = Double.NEGATIVE_INFINITY
            var yMin = Float.POSITIVE_INFINITY
            var yMax = Float.NEGATIVE_INFINITY
            val valid = ArrayList<Int>(samples.size)
            for ((index, sample) in samples.withIndex()) {
                if (!sample.plotX.isFinite()) continue
                xMin = minOf(xMin, sample.plotX)
                xMax = maxOf(xMax, sample.plotX)
                if (!sample.value.isNaN()) {
                    yMin = minOf(yMin, sample.value)
                    yMax = maxOf(yMax, sample.value)
                }
                if (sample.value.isFinite()) valid.add(index)
            }
            minX = xMin
            maxX = xMax
            minY = yMin
            maxY = yMax

            // Stable sort, then keep the most recent sample at each coordinate.
            valid.sortWith { a, b ->
                val xA = samples[a].plotX
                val xB = samples[b].plotX
                if (xA == xB) 0 else xA.compareTo(xB)
            }
            val indices = IntArray(valid.size)
            var count = 0
            for (index in valid) {
                if (count == 0 || samples[indices[count - 1]].plotX != samples[index].plotX) count++
                indices[count - 1] = index
            }
            byX = if (count == indices.size) indices else indices.copyOf(count)
        }

        fun intersects(left: Double, right: Double): Boolean = minX <= right && maxX >= left

        fun nearest(x: Double, tolerance: Double): ScopeSample? {
            if (byX.isEmpty() || abs(x - x.coerceIn(minX, maxX)) > tolerance) return null
            var lo = 0
            var hi = byX.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (samples[byX[mid]].plotX < x) lo = mid + 1 else hi = mid
            }

            var lower = lo - 1
            var upper = lo
            var nearest = -1
            var distance = tolerance
            // Walk equal-distance neighbors too. Very close coordinates can round to the same distance.
            while (lower >= 0 || upper < byX.size) {
                val left = if (lower >= 0) abs(samples[byX[lower]].plotX - x) else Double.POSITIVE_INFINITY
                val right = if (upper < byX.size) abs(samples[byX[upper]].plotX - x) else Double.POSITIVE_INFINITY
                val takeLeft = lower >= 0 && left <= right
                val dx = if (takeLeft) left else right
                if (dx > distance) break
                val index = if (takeLeft) byX[lower--] else byX[upper++]
                if (dx < distance || index > nearest) {
                    distance = dx
                    nearest = index
                }
            }
            return samples.getOrNull(nearest)
        }
    }

    fun nearestValue(x: Double, tolerance: Double): Float? {
        if (!x.isFinite() || !(tolerance >= 0.0)) return null
        var nearest: ScopeSample? = null
        var distance = tolerance
        for (block in blocks.asReversed()) {
            val sample = block.nearest(x, distance) ?: continue
            val dx = abs(sample.plotX - x)
            // More recent blocks are visited first and win ties.
            if (nearest == null || dx < distance) {
                nearest = sample
                distance = dx
                if (dx == 0.0) break
            }
        }
        return nearest?.value
    }

    fun valueRange(left: Double, right: Double): Pair<Double, Double>? {
        var low = Float.POSITIVE_INFINITY
        var high = Float.NEGATIVE_INFINITY
        for (block in blocks) {
            if (!block.intersects(left, right)) continue
            if (left <= block.minX && block.maxX <= right) {
                low = minOf(low, block.minY)
                high = maxOf(high, block.maxY)
            } else {
                for (sample in block.samples) {
                    if (sample.plotX >= left && sample.plotX <= right && !sample.value.isNaN()) {
                        low = minOf(low, sample.value)
                        high = maxOf(high, sample.value)
                    }
                }
            }
        }
        return if (low <= high) low.toDouble() to high.toDouble() else null
    }

    /** Keep acquisition order. Connected paths need crossing edges and neighboring control points. */
    fun visibleRanges(left: Double, right: Double, contextPoints: Int): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        fun include(start: Int, end: Int) {
            val first = (start - contextPoints).coerceAtLeast(0)
            val last = (end - 1 + contextPoints).coerceAtMost(size - 1)
            val previous = ranges.lastOrNull()
            if (previous != null && first <= previous.last + 1) {
                ranges[ranges.lastIndex] = previous.first..maxOf(previous.last, last)
            } else {
                ranges.add(first..last)
            }
        }

        var start = 0
        for (block in blocks) {
            if (contextPoints > 0 && start > 0) {
                val a = samples[start - 1]
                val b = samples[start]
                if (!b.gapBefore && a.value.isFinite() && b.value.isFinite() &&
                    minOf(a.plotX, b.plotX) <= right && maxOf(a.plotX, b.plotX) >= left
                ) include(start - 1, start + 1)
            }
            val end = start + block.samples.size
            if (block.intersects(left, right)) include(start, end)
            start = end
        }
        return ranges
    }

    companion object {
        const val BLOCK_SIZE = 256

        fun index(samples: List<ScopeSample>): ScopeXYSeries = ScopeXYSeries(
            samples,
            samples.indices.step(BLOCK_SIZE).map { start ->
                Block(samples.subList(start, minOf(start + BLOCK_SIZE, samples.size)))
            },
        )
    }
}
