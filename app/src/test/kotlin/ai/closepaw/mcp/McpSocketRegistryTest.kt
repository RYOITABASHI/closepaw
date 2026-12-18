package ai.closepaw.mcp

import java.io.IOException
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSocketRegistryTest {
    private class Client(private val fail: Boolean = false) : Socket() {
        var closes = 0
        override fun close() {
            closes++
            if (fail) throw IOException()
        }
    }

    private var now = 100L
    private val registry = McpSocketRegistry { now }

    @Test fun sessionBudgetCoversActionTimeoutAndResultBudgetCoversPoll() {
        assertTrue(McpSocketDeadlines.forTool("wait") > 120_000L)
        assertEquals(McpSocketDeadlines.SESSION_MS, McpSocketDeadlines.forTool("start_session"))
        assertTrue(McpSocketDeadlines.forTool("get_run_result") > 20_000L)
        for (name in listOf(null, "stop_run", "closepaw_status", "unknown")) {
            assertEquals(McpSocketDeadlines.DEFAULT_MS, McpSocketDeadlines.forTool(name))
        }
    }

    @Test fun routingUsesDecodedToolNameAndIgnoresNestedNames() {
        val body = """{"method":"tools/call","params":{"name":"w\u0061it","arguments":{"name":"stop_run"}}}"""
        val name = McpStopClassification.toolName(body)
        assertEquals("wait", name)
        assertEquals(McpSocketDeadlines.SESSION_MS, McpSocketDeadlines.forTool(name))
    }

    @Test fun reaperAndLateCompletionCloseOnce() {
        val parser = Client()
        val worker = Client()
        assertTrue(registry.register(parser))
        assertTrue(registry.register(worker))
        now += 10
        assertTrue(registry.route(worker, "wait"))
        now += McpSocketDeadlines.PARSE_MS - 10
        registry.reap()
        assertEquals(1, parser.closes)
        assertFalse(registry.route(parser, "wait"))
        assertEquals(1, registry.size)
        now = 110L + McpSocketDeadlines.SESSION_MS - 1
        registry.reap()
        assertEquals(0, worker.closes)
        now++
        registry.reap()
        registry.release(worker)
        assertEquals(1, worker.closes)
        assertEquals(0, registry.size)
    }

    @Test fun expiredParserCannotExtendBeforeNextSweep() {
        val client = Client()
        registry.register(client)
        now += McpSocketDeadlines.PARSE_MS
        assertFalse(registry.route(client, "wait"))
        registry.release(client)
        assertEquals(1, client.closes)
    }

    @Test fun shutdownDrainsAllLanesDespiteCloseFailureAndRejectsLateAccept() {
        val clients = listOf(Client(), Client(true), Client(), Client(), Client())
        clients.take(4).forEach { registry.register(it) }
        registry.release(clients[0])
        registry.route(clients[1], "stop_run")
        registry.route(clients[2], "observe")
        registry.stop()
        assertFalse(registry.register(clients.last()))
        clients.forEach { registry.release(it) }
        registry.stop()
        assertEquals(0, registry.size)
        clients.forEach { assertEquals(1, it.closes) }
    }
}
