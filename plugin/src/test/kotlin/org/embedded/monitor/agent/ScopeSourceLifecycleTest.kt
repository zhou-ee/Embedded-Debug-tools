package org.embedded.monitor.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ProjectRule
import org.embedded.monitor.scope.ScopePanel
import org.embedded.monitor.settings.EmbeddedMonitorSettings
import org.embedded.monitor.watch.LiveWatchPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.awt.EventQueue
import java.io.BufferedWriter
import java.io.StringWriter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ScopeSourceLifecycleTest {
    @get:Rule
    val projectRule = ProjectRule()

    @Test
    fun exceedingTheChannelLimitKeepsTheCurrentScopeGeneration() {
        val service = AgentService.getInstance(projectRule.project)
        service.clearScopeVariables()
        fun add(index: Int) = service.addScopeVariable("v$index", 0x2000_0000L + 4 * index, 4, "unsigned", fixedAddress = true)
        try {
            val channels = List(ScopeTargetState.MAX_TARGETS) { checkNotNull(add(it)) }
            val generation = service.scopeMcpFrame().id

            assertNull(add(channels.size))
            assertEquals(generation, service.scopeMcpFrame().id)
            assertEquals(channels.size, service.scopeMcpFrame().channels.size)

            service.removeScopeVariable(channels.first().channelId)
            assertTrue(add(channels.size) != null)
        } finally {
            service.clearScopeVariables()
        }
    }

    @Test
    fun closingPanelsRemovesTheirSourceSubscriptions() {
        val project = projectRule.project
        val service = AgentService.getInstance(project)
        EventQueue.invokeAndWait {
            val initialCount = service.scopeSourceListenerCount
            repeat(3) {
                val scope = ScopePanel(project)
                val watch = LiveWatchPanel(project)
                try {
                    assertEquals(initialCount + 2, service.scopeSourceListenerCount)
                } finally {
                    Disposer.dispose(watch)
                    Disposer.dispose(scope)
                }
                assertEquals(initialCount, service.scopeSourceListenerCount)
            }
        }
    }

    @Test
    fun rapidOfflineSelectionsDeliverOnlyTheLatestSourceToLiveListeners() {
        val project = projectRule.project
        val service = AgentService.getInstance(project)
        val settings = EmbeddedMonitorSettings.getInstance(project)
        val active = Disposer.newDisposable()
        val closing = Disposer.newDisposable()
        val delivered = mutableListOf<String>()
        val afterClose = mutableListOf<String>()
        try {
            EventQueue.invokeAndWait {
                service.addScopeSourceListener(active) { delivered.add(it) }
                service.addScopeSourceListener(closing) { afterClose.add(it) }
                service.setScopeSource("rtt")
                service.setScopeSource("uart")
                service.setScopeSource("rtt")
                Disposer.dispose(closing)
                assertEquals("rtt", settings.scopeSource)
                assertFalse(service.agentRunning)
                assertEquals("disconnected", service.engineState)
            }
            // AWT enqueues source updates ahead of this assertion.
            EventQueue.invokeAndWait {
                assertEquals(listOf("rtt"), delivered)
                assertEquals(emptyList<String>(), afterClose)
            }
        } finally {
            Disposer.dispose(active)
        }
    }

    @Test
    fun lateLegacyAcknowledgmentCannotSetTheFrequencyAfterReselectingTheSameSource() {
        val project = projectRule.project
        val service = AgentService.getInstance(project)
        val settings = EmbeddedMonitorSettings.getInstance(project)
        FakeAgent(service).use { agent ->
            settings.setScopeFrequency("rtt", 500.0)
            val firstRtt = agent.select("rtt")
            val uart = agent.select("uart")
            val lastRtt = agent.select("rtt")
            agent.flushSender()

            agent.reply(firstRtt)
            agent.reply(uart)
            agent.flushSender()
            assertNull(agent.writes.poll())

            agent.reply(lastRtt)
            val rateRequest = agent.nextRequest("set_scope_freq")
            assertEquals(500.0, rateRequest.getAsJsonObject("params").get("freq").asDouble, 0.0)
            agent.reply(rateRequest)
        }
    }

    @Test
    fun changingRttReadLimitUpdatesTheRunningAgent() {
        val project = projectRule.project
        val service = AgentService.getInstance(project)
        val settings = EmbeddedMonitorSettings.getInstance(project)
        FakeAgent(service, running = true).use { agent ->
            settings.update { it.rttReadLimitBytes = 64 }
            service.pushRttReadLimit()
            val update = agent.nextRequest("set_rtt_read_limit")
            assertEquals(64, update.getAsJsonObject("params").get("rttReadLimitBytes").asInt)
            agent.reply(update)
        }
    }

    @Test
    fun sourceChangedDuringConnectIsRetriedAndStoppingInvalidatesItsReply() {
        val project = projectRule.project
        val service = AgentService.getInstance(project)
        val settings = EmbeddedMonitorSettings.getInstance(project)
        settings.setScopeSource("uart")
        settings.update {
            it.backend = "openocd"
            it.autoSwitchBackendOnDebug = false
            it.attachOnly = false
            it.tclPort = 0
            it.rttReadLimitBytes = 192
        }
        FakeAgent(service, running = true).use { agent ->
            val connection = service.connectEngine()
            val first = agent.nextRequest("connect")
            assertEquals("sim", first.getAsJsonObject("params").get("backend").asString)
            assertEquals(192, first.getAsJsonObject("params").get("rttReadLimitBytes").asInt)
            agent.reply(agent.select("swd"), rateApplied = true)
            agent.reply(first, success = false)

            val replacement = agent.nextRequest("connect")
            assertEquals("openocd", replacement.getAsJsonObject("params").get("backend").asString)
            assertEquals(192, replacement.getAsJsonObject("params").get("rttReadLimitBytes").asInt)
            EventQueue.invokeAndWait { service.disconnectEngine() }
            agent.reply(agent.nextRequest("disconnect"))
            agent.reply(replacement, success = false)

            connection.get(5, TimeUnit.SECONDS)
            agent.flushSender()
            assertEquals("disconnected", service.engineState)
            assertNull(service.lastEngineError)
            assertNull(agent.writes.poll())
        }
    }

    private class FakeAgent(private val service: AgentService, running: Boolean = false) : AutoCloseable {
        private val client = AgentClient("")
        private val process = TestAgentProcess()
        private val clientRef = field<AtomicReference<AgentClient?>>(service, "clientRef")
        private val pending = field<ConcurrentHashMap<Long, CompletableFuture<JsonObject>>>(client, "pending")
        private val sender = field<ScheduledExecutorService>(service, "pushExecutor")
        val writes = LinkedBlockingQueue<JsonObject>()

        init {
            val sink = StringWriter()
            val writer = object : BufferedWriter(sink) {
                override fun flush() {
                    super.flush()
                    writes.add(JsonParser.parseString(sink.toString()).asJsonObject)
                    sink.buffer.setLength(0)
                }
            }
            client.javaClass.getDeclaredField("writer").apply {
                isAccessible = true
                set(client, writer)
            }
            client.javaClass.getDeclaredField("process").apply {
                isAccessible = true
                set(client, process)
            }
            assertTrue(clientRef.compareAndSet(null, client))
            setRunning(running)
        }

        fun nextRequest(method: String): JsonObject {
            val request = checkNotNull(writes.poll(5, TimeUnit.SECONDS)) { "Missing $method request" }
            assertEquals(method, request.get("method").asString)
            return request
        }

        fun select(kind: String): JsonObject {
            EventQueue.invokeAndWait { service.setScopeSource(kind) }
            val request = nextRequest("set_scope_source")
            assertEquals(kind, request.getAsJsonObject("params").get("kind").asString)
            return request
        }

        fun reply(request: JsonObject, success: Boolean = true, rateApplied: Boolean = false) {
            val response = checkNotNull(pending.remove(request.get("id").asLong))
            assertTrue(response.complete(JsonObject().apply {
                addProperty("ok", success)
                if (rateApplied) add("result", JsonObject().apply { addProperty("rateApplied", true) })
            }))
        }

        fun flushSender() {
            sender.submit { }.get(5, TimeUnit.SECONDS)
        }

        override fun close() {
            clientRef.compareAndSet(client, null)
            setRunning(false)
            process.destroy()
            client.close()
        }

        private fun setRunning(value: Boolean) {
            service.javaClass.getDeclaredField("agentRunning").apply {
                isAccessible = true
                setBoolean(service, value)
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun <T> field(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(owner) as T
        }
    }
}
