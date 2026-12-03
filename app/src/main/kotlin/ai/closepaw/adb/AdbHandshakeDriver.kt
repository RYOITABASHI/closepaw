package ai.closepaw.adb

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.Principal
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * What the handshake driver saw on the wire, counted by the driver itself
 * rather than inferred from TLS-stack callbacks. Audit-safe: byte counts and
 * booleans only.
 *
 * - [rxBytes] / [txBytes]: TLS record bytes read from / written to the socket.
 * - [certificateRequested]: the TLS stack asked our key manager for a client
 *   identity (the server sent a CertificateRequest).
 * - [certificateFlightBytes]: bytes *written to the socket* after the stack
 *   took our certificate chain from the key manager. Non-zero means the
 *   flight carrying our certificate has left this process — the direct
 *   observation the phase classification rests on.
 * - [emptyCertificateFlight]: the stack wrote its post-request flight without
 *   ever taking our chain, i.e. it answered the CertificateRequest with an
 *   empty Certificate. That is a client-side defect, never trust evidence.
 */
internal data class AdbHandshakeTrace(
    val rxBytes: Long,
    val txBytes: Long,
    val certificateRequested: Boolean,
    val certificateFlightBytes: Long,
    val emptyCertificateFlight: Boolean,
) {
    val certificateOnWire: Boolean get() = certificateFlightBytes > 0

    fun auditFields(): String =
        "probe_rx=$rxBytes probe_tx=$txBytes " +
            "probe_cert_req=${if (certificateRequested) 1 else 0} " +
            "probe_cert_flight=$certificateFlightBytes" +
            if (emptyCertificateFlight) " probe_empty_cert=1" else ""
}

/**
 * Drives a client TLS handshake with an [SSLEngine] over a plain socket, so
 * every flight is produced and written by this code and its position in the
 * exchange is known exactly.
 *
 * The earlier socket-based probe inferred "our certificate was presented" from
 * key-manager callbacks; in the field (build 219) it reported a pre-certificate
 * failure while adbd logged CERTIFICATE_VERIFY_FAILED for the same
 * connections, i.e. adbd had received and rejected the certificate. Here the
 * certificate is "presented" only when bytes produced after the stack took our
 * chain were actually written to the socket.
 */
internal object AdbHandshakeDriver {

    /** Everything one probe run produced; the classifier consumes it as [AdbProbeSignals]. */
    data class Run(val signals: AdbProbeSignals)

    fun run(
        privateKey: PrivateKey,
        certificate: X509Certificate,
        host: String,
        port: Int,
        timeoutMs: Int,
        postHandshakeReadMs: Int,
        sslContextFactory: () -> SSLContext = { SSLContext.getInstance("TLS") },
    ): Run {
        val keyManager = ObservingKeyManager(privateKey, certificate)
        val context = try {
            sslContextFactory().apply {
                init(arrayOf(keyManager), arrayOf<TrustManager>(AcceptingTrustManager), SecureRandom())
            }
        } catch (e: Exception) {
            return Run(AdbProbeSignals(false, false, false, false, e))
        }

        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
        } catch (e: Exception) {
            runCatching { socket.close() }
            return Run(AdbProbeSignals(false, false, false, false, e))
        }

        val wire = Wire(socket, keyManager)
        var handshakeError: Throwable? = null
        var terminated = false
        var terminatedError: Throwable? = null
        var completed = false
        try {
            socket.soTimeout = timeoutMs
            val engine = context.createSSLEngine(host, port).apply { useClientMode = true }
            wire.handshake(engine)
            completed = true
            socket.soTimeout = postHandshakeReadMs
            try {
                if (wire.awaitPeerVerdict(engine, postHandshakeReadMs)) terminated = true
            } catch (e: SocketTimeoutException) {
                // The peer is waiting for us to speak first: alive.
            } catch (e: Exception) {
                terminated = true
                terminatedError = e
            }
        } catch (e: Exception) {
            handshakeError = e
        } finally {
            runCatching { socket.close() }
        }
        val trace = wire.trace()
        return Run(
            AdbProbeSignals(
                tcpConnected = true,
                certificatePresented = trace.certificateOnWire,
                handshakeCompleted = completed,
                postHandshakeTerminated = terminated,
                error = handshakeError ?: terminatedError,
                trace = trace,
            ),
        )
    }

    /** Socket I/O for one engine, with the byte accounting the trace is built from. */
    private class Wire(socket: Socket, private val keyManager: ObservingKeyManager) {
        private val input: InputStream = socket.getInputStream()
        private val output: OutputStream = socket.getOutputStream()
        private var rx = 0L
        private var tx = 0L
        private var certFlight = 0L
        private var emptyFlight = false
        private var netIn: ByteBuffer = ByteBuffer.allocate(0)
        private var appIn: ByteBuffer = ByteBuffer.allocate(0)
        private val empty: ByteBuffer = ByteBuffer.allocate(0)

        fun trace() = AdbHandshakeTrace(
            rxBytes = rx,
            txBytes = tx,
            certificateRequested = keyManager.aliasRequested,
            certificateFlightBytes = certFlight,
            emptyCertificateFlight = emptyFlight,
        )

        fun handshake(engine: SSLEngine) {
            val session = engine.session
            netIn = ByteBuffer.allocate(session.packetBufferSize).also { it.flip() }
            appIn = ByteBuffer.allocate(session.applicationBufferSize)
            engine.beginHandshake()
            var status = engine.handshakeStatus
            while (true) {
                status = when (status) {
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> wrapOnce(engine)
                    SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> unwrapOnce(engine, eofIsHandshakeError = true)
                    SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                        while (true) engine.delegatedTask?.run() ?: break
                        engine.handshakeStatus
                    }
                    SSLEngineResult.HandshakeStatus.FINISHED,
                    SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING,
                    -> return
                    // NEED_UNWRAP_AGAIN (Java 9+, DTLS only) and anything newer.
                    else -> unwrapOnce(engine, eofIsHandshakeError = true)
                }
            }
        }

        /**
         * After the client side has finished, a trusting adbd waits for the
         * first protocol bytes while a rejecting one sends its verdict (alert)
         * or hangs up. Returns true on a clean hangup; throws on an alert or
         * reset; a [SocketTimeoutException] means the peer stayed on the line.
         */
        fun awaitPeerVerdict(engine: SSLEngine, budgetMs: Int): Boolean {
            val deadline = System.nanoTime() + budgetMs * 1_000_000L
            while (System.nanoTime() < deadline) {
                appIn.clear()
                if (!netIn.hasRemaining() && !fill()) return true
                val result = engine.unwrap(netIn, appIn)
                if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    if (!fill()) return true
                    continue
                }
                if (result.status == SSLEngineResult.Status.CLOSED) return true
                // Post-handshake messages (e.g. NewSessionTicket) carry no app data;
                // keep listening. Any app data means the peer is talking: alive.
                if (result.bytesProduced() > 0) throw SocketTimeoutException("peer spoke")
                while (true) engine.delegatedTask?.run() ?: break
                if (engine.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) wrapOnce(engine)
            }
            throw SocketTimeoutException("no verdict within budget")
        }

        private fun wrapOnce(engine: SSLEngine): SSLEngineResult.HandshakeStatus {
            val chainTakenBefore = keyManager.chainServed
            val out = ByteBuffer.allocate(engine.session.packetBufferSize)
            val result = engine.wrap(empty, out)
            out.flip()
            val n = out.remaining()
            if (n > 0) {
                output.write(out.array(), 0, n)
                output.flush()
                tx += n
                // Bytes produced once the stack has taken our chain carry the
                // client certificate flight (TLS 1.3: Certificate,
                // CertificateVerify, Finished; TLS 1.2: Certificate onward).
                if (chainTakenBefore || keyManager.chainServed) {
                    certFlight += n
                } else if (keyManager.aliasRequested) {
                    // Requested but answered without our chain: empty Certificate.
                    emptyFlight = true
                }
            }
            if (result.status == SSLEngineResult.Status.CLOSED) {
                throw SSLException("engine closed while wrapping")
            }
            return result.handshakeStatus
        }

        private fun unwrapOnce(engine: SSLEngine, eofIsHandshakeError: Boolean): SSLEngineResult.HandshakeStatus {
            if (!netIn.hasRemaining() && !fill()) {
                if (eofIsHandshakeError) throw EOFException("peer closed the connection during the handshake")
            }
            while (true) {
                appIn.clear()
                val result = engine.unwrap(netIn, appIn)
                when (result.status) {
                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                        if (!fill()) throw EOFException("peer closed the connection during the handshake")
                    }
                    SSLEngineResult.Status.CLOSED -> throw SSLException("peer closed the TLS session during the handshake")
                    else -> return result.handshakeStatus
                }
            }
        }

        /** Reads more socket bytes into [netIn]; false on EOF. */
        private fun fill(): Boolean {
            netIn.compact()
            if (!netIn.hasRemaining()) {
                val bigger = ByteBuffer.allocate(netIn.capacity() * 2)
                netIn.flip()
                bigger.put(netIn)
                netIn = bigger
            }
            val n = input.read(netIn.array(), netIn.arrayOffset() + netIn.position(), netIn.remaining())
            if (n < 0) {
                netIn.flip()
                return false
            }
            netIn.position(netIn.position() + n)
            netIn.flip()
            rx += n
            return true
        }
    }

    /**
     * Presents exactly one identity: the channel's stored key and certificate.
     * Both the socket and the engine selection paths are answered — the
     * default [X509ExtendedKeyManager.chooseEngineClientAlias] returns null,
     * which would make an engine-driven handshake send an empty Certificate.
     */
    private class ObservingKeyManager(
        private val privateKey: PrivateKey,
        private val certificate: X509Certificate,
    ) : X509ExtendedKeyManager() {
        private val chain = arrayOf(certificate)

        @Volatile var aliasRequested: Boolean = false
            private set

        @Volatile var chainServed: Boolean = false
            private set

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(ALIAS)

        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String {
            aliasRequested = true
            return ALIAS
        }

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String {
            aliasRequested = true
            return ALIAS
        }

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(ALIAS)

        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String = ALIAS

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String =
            ALIAS

        override fun getCertificateChain(alias: String?): Array<X509Certificate> {
            chainServed = true
            return chain
        }

        override fun getPrivateKey(alias: String?): PrivateKey {
            chainServed = true
            return privateKey
        }

        private companion object {
            const val ALIAS = "closepaw-channel"
        }
    }

    /** The only question is whether adbd accepts *our* certificate; the server side is not judged. */
    private object AcceptingTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
