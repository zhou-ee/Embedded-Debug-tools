package org.embedded.monitor.agent

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Compute each relative edit after the preceding full-set request has finished. */
internal class DwtWatchpointEdits(private val executor: Executor) {
    @Volatile private var entries = emptyMap<Long, String?>()
    private var tail = CompletableFuture.completedFuture(Unit)

    val addresses: Set<Long> get() = entries.keys
    fun label(address: Long): String? = entries[address]

    @Synchronized
    fun enqueue(
        apply: (List<Long>) -> CompletableFuture<Boolean>,
        edit: (Map<Long, String?>) -> Map<Long, String?>?,
    ): CompletableFuture<Boolean> {
        val next = tail.thenComposeAsync({
            val current = entries
            val updated = edit(current) ?: return@thenComposeAsync CompletableFuture.completedFuture(false)
            if (updated === current) return@thenComposeAsync CompletableFuture.completedFuture(true)
            apply(updated.keys.toList()).thenApply { accepted ->
                if (accepted) entries = updated.toMap()
                accepted
            }
        }, executor)
        tail = next.handle { _, _ -> Unit }
        return next.copy()
    }
}
