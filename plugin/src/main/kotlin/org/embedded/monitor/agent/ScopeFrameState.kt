package org.embedded.monitor.agent

/** Writers hold the sample buffer lock. Rendering can compare the published stamp without it. */
internal class ScopeFrameState {
    data class Stamp(val epoch: Long = 0, val version: Long = 0) {
        fun canReplace(displayed: Stamp?, current: Stamp): Boolean =
            epoch == current.epoch && (displayed?.epoch != epoch || version > displayed.version)
    }

    @Volatile var stamp = Stamp()
        private set

    fun samplesChanged() {
        stamp = stamp.copy(version = stamp.version + 1)
    }

    fun invalidate() {
        stamp = Stamp(epoch = stamp.epoch + 1, version = stamp.version + 1)
    }
}
