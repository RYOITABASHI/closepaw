package ai.closepaw.spike

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * B2-0 measurement spike entry point (design §8, M1(b)/M2). This class only
 * exists in builds made with `-PpullSpike=true`; production builds neither
 * contain it nor reference it directly (McpServerController reaches it via
 * reflection behind a compile-time-false BuildConfig flag).
 *
 * Residency rides [ai.closepaw.app.McpServerController.sync], the same hook
 * the RPC channel uses: [sync] is invoked whenever that controller syncs,
 * regardless of whether the MCP toggle or the RPC channel is enabled.
 */
object PullSpikeResidency {

    private const val TAG = "PullSpike"

    @Volatile private var runtime: PullSpikeRuntime? = null

    fun sync(context: Context) {
        if (runtime != null) return
        synchronized(this) {
            if (runtime != null) return
            val rt = PullSpikeRuntime(context.applicationContext)
            runtime = rt
            rt.start()
            Log.i(TAG, "pull spike started (port ${PullSpikeLogic.PORT})")
        }
    }
}

/**
 * TLS test listener on the tailnet interface only (port
 * [PullSpikeLogic.PORT]) plus a 60 s liveness log at
 * `filesDir/pull_spike/liveness.jsonl`. Both loops retry forever: the point
 * of the spike is to measure how this residency form survives Doze, app
 * updates and reboots under normal use, so every failure mode must surface
 * as a gap or an `unbound` record in the liveness log, never as silence
 * caused by the spike giving up.
 */
internal class PullSpikeRuntime(private val app: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startElapsedMs = SystemClock.elapsedRealtime()
    private val livenessFile: File =
        File(File(app.filesDir, LIVENESS_DIR), LIVENESS_FILE)

    @Volatile private var listenerState: String = STATE_UNBOUND
    @Volatile private var listenerDetail: String = "not_started"

    fun start() {
        scope.launch { serverLoop() }
        scope.launch { livenessLoop() }
    }

    // -- server ------------------------------------------------------------

    private suspend fun serverLoop() {
        val sslContext = runCatching { PullSpikeTls.buildServerContext() }
            .onFailure { Log.w(TAG, "TLS init failed: ${it.javaClass.simpleName}") }
            .getOrNull()
        if (sslContext == null) {
            listenerDetail = "tls_init_failed"
            return
        }
        while (scope.isActive) {
            val address = PullSpikeLogic.selectBindAddress(currentCandidates())
            if (address == null) {
                listenerState = STATE_UNBOUND
                listenerDetail = "no_tailnet_address"
                delay(RETRY_NO_ADDRESS_MS)
                continue
            }
            var server: SSLServerSocket? = null
            try {
                server = (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(address, PullSpikeLogic.PORT), BACKLOG)
                    soTimeout = ACCEPT_TIMEOUT_MS
                }
                listenerState = STATE_BOUND
                listenerDetail = "${address.hostAddress}:${PullSpikeLogic.PORT}"
                acceptLoop(server, address.hostAddress)
            } catch (e: Exception) {
                listenerState = STATE_UNBOUND
                listenerDetail = "bind_failed:${e.javaClass.simpleName}"
                delay(RETRY_BIND_FAILED_MS)
            } finally {
                runCatching { server?.close() }
            }
        }
    }

    private suspend fun acceptLoop(server: SSLServerSocket, boundHost: String?) {
        while (scope.isActive) {
            val client = try {
                server.accept() as SSLSocket
            } catch (e: SocketTimeoutException) {
                // Wake-up tick: if the tailnet address moved, drop back to
                // serverLoop and rebind to the current one.
                val current = PullSpikeLogic.selectBindAddress(currentCandidates())
                if (current?.hostAddress != boundHost) return
                continue
            }
            scope.launch { handleQuietly(client) }
        }
    }

    private fun handleQuietly(client: SSLSocket) {
        try {
            client.soTimeout = READ_TIMEOUT_MS
            client.use { socket ->
                val head = readHead(socket) ?: return
                val requestLine = head.lineSequence().firstOrNull().orEmpty()
                val parts = requestLine.split(" ")
                val (status, body) = if (parts.size >= 2) {
                    PullSpikeLogic.responseFor(parts[0], parts[1].substringBefore("?"))
                } else {
                    400 to """{"error":"bad request"}"""
                }
                writeResponse(socket, status, body)
            }
        } catch (e: Exception) {
            // A failed probe connection is measurement noise, not an error.
            Log.d(TAG, "connection dropped: ${e.javaClass.simpleName}")
        }
    }

    /** Reads the request head up to the blank line; null if oversized/EOF. */
    private fun readHead(socket: SSLSocket): String? {
        val input = socket.getInputStream()
        val buf = StringBuilder()
        var matched = 0 // matched bytes of "\r\n\r\n"
        while (buf.length < MAX_HEAD_BYTES) {
            val b = input.read()
            if (b < 0) return null
            buf.append(b.toChar())
            matched = when {
                b == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                b == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return buf.toString()
        }
        return null
    }

    private fun writeResponse(socket: SSLSocket, status: Int, body: String) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Status"
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(bodyBytes)
        out.flush()
    }

    private fun currentCandidates(): List<PullSpikeLogic.IfaceAddr> {
        val result = mutableListOf<PullSpikeLogic.IfaceAddr>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return result
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                result += PullSpikeLogic.IfaceAddr(iface.name, addresses.nextElement())
            }
        }
        return result
    }

    // -- liveness ----------------------------------------------------------

    private suspend fun livenessLoop() {
        while (scope.isActive) {
            runCatching { appendLiveness() }
                .onFailure { Log.w(TAG, "liveness append failed: ${it.javaClass.simpleName}") }
            delay(PullSpikeLogic.LIVENESS_INTERVAL_MS)
        }
    }

    private fun appendLiveness() {
        val nowSec = System.currentTimeMillis() / 1000
        val uptimeSec = (SystemClock.elapsedRealtime() - startElapsedMs) / 1000
        livenessFile.parentFile?.mkdirs()
        livenessFile.appendText(
            PullSpikeLogic.livenessLine(nowSec, uptimeSec, listenerState, listenerDetail) + "\n",
        )
        if (livenessFile.length() > TRIM_THRESHOLD_BYTES) {
            val kept = PullSpikeLogic.trimLiveness(livenessFile.readLines(), nowSec)
            val tmp = File(livenessFile.parentFile, "$LIVENESS_FILE.tmp")
            tmp.writeText(kept.joinToString(separator = "\n", postfix = "\n"))
            if (!tmp.renameTo(livenessFile)) {
                tmp.delete()
            }
        }
    }

    companion object {
        private const val TAG = "PullSpike"
        private const val LIVENESS_DIR = "pull_spike"
        private const val LIVENESS_FILE = "liveness.jsonl"
        private const val STATE_BOUND = "bound"
        private const val STATE_UNBOUND = "unbound"
        private const val BACKLOG = 8
        private const val ACCEPT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_HEAD_BYTES = 8 * 1024
        private const val RETRY_NO_ADDRESS_MS = 15_000L
        private const val RETRY_BIND_FAILED_MS = 5_000L
        // 60 s cadence x ~110 B/line x 14 days ~= 2.2 MB; trim above 3 MB.
        private const val TRIM_THRESHOLD_BYTES = 3L * 1024 * 1024
    }
}
