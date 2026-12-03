package org.embedded.monitor.agent

import org.embedded.monitor.core.ScopeVariable

/** The caller serializes updates with the sample buffer; readers see one generation and pause state. */
internal class ScopeTargetState {
    data class Stamp(val generation: Long = 0, val suspended: Boolean = false) {
        fun accepts(sampleGeneration: Long?): Boolean =
            !suspended && (sampleGeneration == null || sampleGeneration == generation)
    }

    @Volatile var stamp = Stamp()
        private set

    fun invalidate() {
        stamp = stamp.copy(generation = stamp.generation + 1)
    }

    fun setSuspended(suspended: Boolean): Boolean {
        if (stamp.suspended == suspended) return false
        stamp = Stamp(stamp.generation + 1, suspended)
        return true
    }

    companion object {
        // Match the Agent's set_scope_targets limits. 64 × 64 also respects its total byte limit.
        const val MAX_TARGETS = 64
        private const val MAX_TARGET_BYTES = 64

        fun validTarget(address: Long, size: Int): Boolean =
            size in 1..MAX_TARGET_BYTES && address in 0x1000L..(0x1_0000_0000L - size)

        fun readSizes(channels: List<ScopeVariable>): Map<Long, Int> = buildMap {
            for (channel in channels) {
                if (!channel.resolved || !validTarget(channel.address, channel.size)) continue
                val previous = get(channel.address)
                if (previous != null || size < MAX_TARGETS) {
                    put(channel.address, maxOf(previous ?: 0, channel.size))
                }
            }
        }
    }
}
