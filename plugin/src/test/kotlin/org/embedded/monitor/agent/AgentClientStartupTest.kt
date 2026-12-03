package org.embedded.monitor.agent

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

class AgentClientStartupTest {
    @Test
    fun socketClosingBeforeHelloReplyFailsStartup() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val proc = TestAgentProcess(
                "CLION_AGENT_READY port=${server.localPort} pid=1 proto=1 token=1234\n".byteInputStream(),
            )
            val receiveHello = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val hello = JsonParser.parseString(socket.getInputStream().bufferedReader().readLine()).asJsonObject
                    assertEquals("hello", hello.get("method").asString)
                    assertEquals("1234", hello.getAsJsonObject("params").get("token").asString)
                }
            }
            try {
                AgentClient("unused").use { client ->
                    val error = assertThrows(IllegalStateException::class.java) { client.start { proc } }
                    assertTrue(error.message.orEmpty().contains("握手失败"))
                    assertFalse(client.isConnected)
                    receiveHello.get(5, SECONDS)
                }
            } finally {
                proc.destroy()
            }
        }
    }

    @Test
    fun lostSocketInvalidatesAnAcknowledgedClientEvenIfItsProcessIsAlive() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val proc = TestAgentProcess(
                "CLION_AGENT_READY port=${server.localPort} pid=1 proto=1 token=1234\n".byteInputStream(),
            )
            val disconnect = CountDownLatch(1)
            val lost = CountDownLatch(1)
            val serve = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val hello = JsonParser.parseString(socket.getInputStream().bufferedReader().readLine()).asJsonObject
                    val id = hello.get("id").asLong
                    socket.getOutputStream().write("""{"id":$id,"ok":true}""".plus("\n").toByteArray(UTF_8))
                    assertTrue(disconnect.await(5, SECONDS))
                }
            }
            try {
                AgentClient("unused", onProcessExit = { lost.countDown() }).use { client ->
                    client.start { proc }
                    assertTrue(client.isConnected)
                    disconnect.countDown()
                    assertTrue(lost.await(5, SECONDS))
                    assertTrue(proc.isAlive)
                    assertFalse(client.isConnected)
                    serve.get(5, SECONDS)
                }
            } finally {
                disconnect.countDown()
                proc.destroy()
            }
        }
    }
}

internal class TestAgentProcess(private val stdout: InputStream = InputStream.nullInputStream()) : Process() {
    private val exit = CountDownLatch(1)

    override fun getOutputStream() = OutputStream.nullOutputStream()
    override fun getInputStream() = stdout
    override fun getErrorStream() = InputStream.nullInputStream()
    override fun waitFor(): Int {
        exit.await()
        return 0
    }
    override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
    override fun destroy() = exit.countDown()
    override fun isAlive() = exit.count != 0L
    override fun pid() = 1L
}
