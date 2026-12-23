package ai.closepaw.app

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One exchange against the listener's normal parser and worker lane. Never use a proxy or auth. */
internal class McpLoopbackProbe(private val port: Int) {
    private val socket = Socket(Proxy.NO_PROXY)

    @Volatile var connected = false
        private set

    private var receivedBytes = 0

    fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    suspend fun run(): ProbeOutcome = try {
        withContext(Dispatchers.IO) {
            val start = System.nanoTime()
            withTimeoutOrNull<ProbeOutcome>(DEADLINE_MS) {
                // Blocking Socket I/O doesn't observe Job cancellation. Install the close hook
                // before connect so the timeout also covers a blocked write or a trickling peer.
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { close() }
                    val outcome = try {
                        exchange(start)
                    } catch (_: IOException) {
                        failure()
                    }
                    continuation.resume(outcome)
                }
            } ?: failure()
        }
    } finally {
        close()
    }

    private fun failure() = if (receivedBytes == 0) {
        ProbeOutcome.TRANSPORT_SILENCE
    } else {
        ProbeOutcome.UNEXPECTED_RESPONSE
    }

    private fun exchange(start: Long): ProbeOutcome {
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val connectStart = System.nanoTime()
        socket.connect(InetSocketAddress(address, port), CONNECT_MS)
        if (System.nanoTime() - connectStart > CONNECT_MS * NANOS_PER_MS) return failure()
        connected = true
        val request = "GET /__closepaw_probe HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))

        // McpHandler's pre-auth 404 is deterministic. Read at most its wire length plus
        // one byte to reject trailing data, and require EOF for Connection: close.
        val response = ByteArray(EXPECTED.size + 1)
        val input = socket.getInputStream()
        while (receivedBytes < response.size) {
            val remaining = DEADLINE_MS * NANOS_PER_MS - (System.nanoTime() - start)
            if (remaining <= 0) return failure()
            socket.soTimeout = ((remaining + NANOS_PER_MS - 1) / NANOS_PER_MS).toInt()
            val n = input.read(response, receivedBytes, response.size - receivedBytes)
            if (n < 0) {
                return if (receivedBytes == EXPECTED.size && System.nanoTime() - start <= DEADLINE_MS * NANOS_PER_MS) {
                    ProbeOutcome.SUCCESS
                } else {
                    failure()
                }
            }
            receivedBytes += n
            for (i in receivedBytes - n until receivedBytes) {
                if (i >= EXPECTED.size || response[i] != EXPECTED[i]) return ProbeOutcome.UNEXPECTED_RESPONSE
            }
        }
        return ProbeOutcome.UNEXPECTED_RESPONSE
    }

    private companion object {
        const val CONNECT_MS = 2_000
        const val DEADLINE_MS = 5_000L
        const val NANOS_PER_MS = 1_000_000L
        const val BODY = """{"error":"not found"}"""
        val EXPECTED = (
            "HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${BODY.length}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n$BODY"
        ).toByteArray(Charsets.US_ASCII)
    }
}
