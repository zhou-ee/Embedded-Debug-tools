package org.embedded.monitor.agent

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
}
