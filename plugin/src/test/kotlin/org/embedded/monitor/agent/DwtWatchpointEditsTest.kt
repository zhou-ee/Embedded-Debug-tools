package org.embedded.monitor.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture

class DwtWatchpointEditsTest {
    private val edits = DwtWatchpointEdits { it.run() }
    private val requests = mutableListOf<List<Long>>()
    private val replies = mutableListOf<CompletableFuture<Boolean>>()

    private fun submit(targets: List<Long>): CompletableFuture<Boolean> {
        requests += targets
        return CompletableFuture<Boolean>().also { replies += it }
    }

    @Test
    fun queuedAddAndRemoveUseThePriorAcknowledgedSet() {
        val first = edits.enqueue(::submit) { it + (1L to "one") }
        val second = edits.enqueue(::submit) { it + (2L to "two") }
        val remove = edits.enqueue(::submit) { it - 1L }
        assertEquals(listOf(listOf(1L)), requests)

        replies[0].complete(true)
        assertTrue(first.join())
        assertEquals(listOf(1L, 2L), requests[1])
        replies[1].complete(true)
        assertTrue(second.join())
        assertEquals(listOf(2L), requests[2])
        replies[2].complete(true)
        assertTrue(remove.join())
        assertEquals(setOf(2L), edits.addresses)
        assertEquals("two", edits.label(2L))
    }

    @Test
    fun cancelledCallerAndRejectedEditDoNotAdvanceTheAcknowledgedSet() {
        val first = edits.enqueue(::submit) { it + (1L to "one") }
        val second = edits.enqueue(::submit) { it + (2L to "two") }
        first.cancel(false)
        assertEquals(listOf(listOf(1L)), requests)
        assertFalse(second.isDone)

        replies[0].complete(false)
        assertEquals(listOf(2L), requests[1])
        replies[1].complete(true)
        assertTrue(second.join())
        assertEquals(setOf(2L), edits.addresses)
    }
}
