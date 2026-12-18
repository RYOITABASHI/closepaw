package ai.closepaw.mcp

import java.io.IOException
import java.net.Socket

internal object McpSocketDeadlines {
    // Bound total parsing (including queue and trickle reads) beyond the idle read timeout.
    const val PARSE_MS = McpHttpServer.READ_TIMEOUT_MS + 5_000L
    // Ordinary calls, including stop and status, should return promptly. Allow for queueing.
    const val DEFAULT_MS = 30_000L
    // A run-result long poll can itself take 20s. Session actions can wait 120s before
    // McpBrainSessions returns a background outcome. Leave room to queue and write each.
    const val RESULT_MS = 45_000L
    const val SESSION_MS = 150_000L
    const val SWEEP_MS = 1_000L

    fun forTool(name: String?): Long = when {
        name == McpHandler.TOOL_GET_RUN_RESULT -> RESULT_MS
        name != null && name in McpHandler.SESSION_OP_NAMES -> SESSION_MS
        else -> DEFAULT_MS
    }
}

/** One listener generation. Only this registry closes clients, never a worker or its streams. */
internal class McpSocketRegistry(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val deadlines = mutableMapOf<Socket, Long>()
    private var stopped = false

    val size: Int get() = synchronized(this) { deadlines.size }

    @Synchronized
    fun register(client: Socket): Boolean {
        // accept() can return just before stop drains this generation.
        if (stopped) {
            closeQuietly(client)
            return false
        }
        deadlines[client] = nowMs() + McpSocketDeadlines.PARSE_MS
        return true
    }

    @Synchronized
    fun route(client: Socket, name: String?): Boolean {
        val deadline = deadlines[client] ?: return false
        val now = nowMs()
        if (now >= deadline) return false
        deadlines[client] = now + McpSocketDeadlines.forTool(name)
        return true
    }

    @Synchronized
    fun release(client: Socket) {
        if (deadlines.remove(client) != null) closeQuietly(client)
    }

    @Synchronized
    fun reap() {
        val now = nowMs()
        deadlines.filterValues { it <= now }.keys.forEach(::release)
    }

    @Synchronized
    fun stop() {
        stopped = true
        deadlines.keys.toList().forEach(::release)
    }

    private fun closeQuietly(client: Socket) {
        try {
            client.close()
        } catch (_: IOException) {
            // Keep draining the other clients.
        }
    }
}
