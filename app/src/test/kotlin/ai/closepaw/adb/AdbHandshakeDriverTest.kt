package ai.closepaw.adb

import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.After
import org.junit.Test

/**
 * Drives the probe against real TLS 1.3 servers that require a client
 * certificate, so the phase is checked against what actually crossed the
 * wire rather than against hand-built signals.
 */
class AdbHandshakeDriverTest {

    private enum class Verdict {
        /** Accept the client certificate and wait for the client to speak. */
        TRUST,

        /** Reject the client certificate with a TLS alert. */
        REJECT_WITH_ALERT,

        /**
         * Reject the client certificate by hanging up without a readable
         * alert — the build 219 field shape (adbd logged
         * CERTIFICATE_VERIFY_FAILED; the client saw only EOF).
         */
        REJECT_SILENTLY,

        /** Hang up right after the ClientHello, before any certificate exchange. */
        CLOSE_AFTER_HELLO,

        /** Answer the CNXN with AUTH instead of STLS (no TLS on this port). */
        ANSWER_AUTH,

        /** adbd's observed reaction to a raw ClientHello: read it and close, never answering. */
        DROP_WITHOUT_ANSWER,
    }

    private val client = identity("CN=closepaw-spike")
    private val server = identity("CN=adbd")
    private var listener: ServerSocket? = null
    private var serverThread: Thread? = null

    @After fun tearDown() {
        runCatching { listener?.close() }
        serverThread?.join(TimeUnit.SECONDS.toMillis(5))
    }

    @Test
    fun `a trusting server is classified trusted after our certificate went out`() {
        val result = probeAgainst(Verdict.TRUST)

        assertThat(result.trust).isEqualTo(AdbTlsTrust.TRUSTED)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.HANDSHAKE_COMPLETE)
        assertThat(result.observation.trace!!.certificateOnWire).isTrue()
    }

    @Test
    fun `a server that rejects our certificate with an alert is trust loss`() {
        val result = probeAgainst(Verdict.REJECT_WITH_ALERT)

        assertThat(result.trust).isEqualTo(AdbTlsTrust.CERT_REJECTED)
        assertThat(result.observation.phase).isNotEqualTo(AdbProbePhase.HANDSHAKE_BEFORE_CERT)
        assertThat(result.observation.trace!!.certificateRequested).isTrue()
        assertThat(result.observation.trace!!.certificateOnWire).isTrue()
    }

    @Test
    fun `a server that hangs up after verifying our certificate is trust loss`() {
        // The field failure: the server received and rejected the certificate,
        // the client saw a bare hangup. The old callback-based probe called
        // this "handshake_before_cert" and stayed inconclusive.
        val result = probeAgainst(Verdict.REJECT_SILENTLY)

        assertThat(result.trust).isEqualTo(AdbTlsTrust.CERT_REJECTED)
        assertThat(result.observation.phase).isNotEqualTo(AdbProbePhase.HANDSHAKE_BEFORE_CERT)
        assertThat(result.observation.trace!!.certificateOnWire).isTrue()
        assertThat(result.observation.trace!!.certificateFlightBytes)
            .isGreaterThan(client.second.encoded.size.toLong())
    }

    @Test
    fun `a silent rejection reproduces identically on a second probe`() {
        val first = probeAgainst(Verdict.REJECT_SILENTLY)
        tearDown()
        val second = probeAgainst(Verdict.REJECT_SILENTLY)

        assertThat(confirmProbeTrustLoss(first, second, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.CONFIRMED_TRUST_LOSS)
    }

    @Test
    fun `a hangup before the certificate exchange stays inconclusive`() {
        val result = probeAgainst(Verdict.CLOSE_AFTER_HELLO)

        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.HANDSHAKE_BEFORE_CERT)
        assertThat(result.observation.trace!!.certificateOnWire).isFalse()
        assertThat(result.observation.trace!!.txBytes).isGreaterThan(0L)
    }

    @Test
    fun `the probe speaks the adb preamble before tls`() {
        // A server that drops a raw ClientHello (adbd's measured behaviour) would
        // never answer; the probe must reach TLS only via CNXN -> STLS.
        val result = probeAgainst(Verdict.REJECT_SILENTLY)

        assertThat(result.observation.trace!!.preamble).isEqualTo("stls")
        assertThat(probeAuditEvidence(result, port = 1)).contains("probe_preamble=stls")
    }

    @Test
    fun `a peer that drops the connection without answering stays inconclusive before tls`() {
        val result = probeAgainst(Verdict.DROP_WITHOUT_ANSWER)

        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.PRE_TLS)
        assertThat(result.observation.form).isEqualTo("preamble_eof")
    }

    @Test
    fun `an auth answer to the preamble stays inconclusive before tls`() {
        val result = probeAgainst(Verdict.ANSWER_AUTH)

        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.form).isEqualTo("preamble_auth")
    }

    @Test
    fun `alert and silent rejections confirm together under the relaxed rule`() {
        val first = probeAgainst(Verdict.REJECT_WITH_ALERT)
        tearDown()
        val second = probeAgainst(Verdict.REJECT_SILENTLY)

        assertThat(confirmProbeTrustLoss(first, second, portChanged = false))
            .isEqualTo(AdbProbeConfirmation.CONFIRMED_TRUST_LOSS)
    }

    @Test
    fun `a closed port stays inconclusive before tls`() {
        val port = ServerSocket(0).use { it.localPort }
        val result = AdbTrustProbe.probeIdentity(client.first.private, client.second, LOOPBACK, port, 2_000, 500)

        assertThat(result.trust).isEqualTo(AdbTlsTrust.INCONCLUSIVE)
        assertThat(result.observation.phase).isEqualTo(AdbProbePhase.PRE_TLS)
    }

    @Test
    fun `audit evidence carries the wire counts`() {
        val result = probeAgainst(Verdict.REJECT_SILENTLY)
        val evidence = probeAuditEvidence(result, port = 40229)

        assertThat(evidence).contains("probe_cert_req=1")
        assertThat(evidence).containsMatch("probe_cert_flight=[1-9][0-9]*")
        assertThat(evidence).containsMatch("probe_rx=[1-9][0-9]*")
        assertThat(evidence).contains("probe_port=40229")
    }

    @Test
    fun `a short local alert after the chain was taken is not a certificate flight`() {
        // A client-side failure after the key manager served the chain (e.g. the
        // key cannot sign CertificateVerify) emits only a small alert record.
        val trace = AdbHandshakeTrace(
            rxBytes = 3000,
            txBytes = 400,
            certificateRequested = true,
            certificateFlightBytes = 24,
            emptyCertificateFlight = false,
            certificateDerBytes = 800,
            rxBeforeChainServed = 3000,
        )
        assertThat(trace.certificateOnWire).isFalse()
    }

    @Test
    fun `a chain taken before any server bytes is not a certificate flight`() {
        // A stack that loads the client chain eagerly would otherwise count the
        // ClientHello as the certificate flight.
        val trace = AdbHandshakeTrace(
            rxBytes = 0,
            txBytes = 2000,
            certificateRequested = false,
            certificateFlightBytes = 2000,
            emptyCertificateFlight = false,
            certificateDerBytes = 800,
            rxBeforeChainServed = 0,
        )
        assertThat(trace.certificateOnWire).isFalse()
    }

    // --- harness ---

    private fun probeAgainst(verdict: Verdict): AdbProbeResult {
        val port = startServer(verdict)
        return AdbTrustProbe.probeIdentity(client.first.private, client.second, LOOPBACK, port, 5_000, 1_000)
    }

    private fun startServer(verdict: Verdict): Int {
        val socket = ServerSocket(0, 1, InetAddress.getByName(LOOPBACK))
        listener = socket
        serverThread = Thread {
            runCatching { socket.accept() }.getOrNull()?.use { raw -> serve(raw, verdict) }
        }.apply {
            isDaemon = true
            start()
        }
        return socket.localPort
    }

    private fun serve(raw: Socket, verdict: Verdict) {
        raw.soTimeout = 5_000
        val input = raw.getInputStream()
        val output = raw.getOutputStream()
        if (verdict == Verdict.DROP_WITHOUT_ANSWER) {
            input.read(ByteArray(4096))
            return
        }
        // adbd's wireless-debugging preamble: CNXN in, STLS out, client's STLS in.
        val cnxn = readMessage(input)
        check(cnxn.first == A_CNXN) { "expected CNXN" }
        if (verdict == Verdict.ANSWER_AUTH) {
            output.write(message(A_AUTH, 1, 0))
            output.flush()
            return
        }
        output.write(message(A_STLS, 0x01000000, 0))
        output.flush()
        check(readMessage(input).first == A_STLS) { "expected client STLS" }
        if (verdict == Verdict.CLOSE_AFTER_HELLO) {
            input.read(ByteArray(4096))
            return
        }
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                when (verdict) {
                    Verdict.TRUST -> Unit
                    Verdict.REJECT_WITH_ALERT -> throw CertificateException("key not in adb_keys")
                    Verdict.REJECT_SILENTLY -> {
                        // Hang up without letting the TLS stack send its alert.
                        raw.shutdownOutput()
                        throw CertificateException("key not in adb_keys")
                    }
                    else -> error("unreachable")
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("adbd", server.first.private, PASSWORD, arrayOf(server.second))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, PASSWORD)
        }
        val context = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(trustManager), SecureRandom()) }
        val tls = context.socketFactory.createSocket(raw, LOOPBACK, raw.port, false) as SSLSocket
        tls.useClientMode = false
        tls.needClientAuth = true
        tls.enabledProtocols = arrayOf("TLSv1.3")
        try {
            tls.startHandshake()
            // Trusted: behave like adbd waiting for the client's first bytes.
            tls.inputStream.read()
        } catch (e: IOException) {
            // Rejection paths and client hangups end here.
        }
    }

    private fun readMessage(input: java.io.InputStream): Pair<Int, ByteArray> {
        val header = ByteArray(24)
        var read = 0
        while (read < header.size) {
            val n = input.read(header, read, header.size - read)
            check(n >= 0) { "eof in adb header" }
            read += n
        }
        val buf = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val command = buf.getInt(0)
        val length = buf.getInt(12)
        val data = ByteArray(length)
        read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            check(n >= 0) { "eof in adb payload" }
            read += n
        }
        return command to data
    }

    private fun message(command: Int, arg0: Int, arg1: Int): ByteArray =
        java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(0).putInt(0).putInt(command xor -1)
            .array()

    private fun identity(dn: String): Pair<KeyPair, X509Certificate> {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.generateKeyPair()
        val now = System.currentTimeMillis()
        val name = X500Principal(dn)
        val holder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.valueOf(now),
            Date(now - 60_000L),
            Date(now + 86_400_000L),
            name,
            keyPair.public,
        ).build(JcaContentSignerBuilder("SHA256withRSA").setProvider(BouncyCastleProvider()).build(keyPair.private))
        return keyPair to JcaX509CertificateConverter().getCertificate(holder)
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val A_CNXN = 0x4e584e43
        const val A_STLS = 0x534c5453
        const val A_AUTH = 0x48545541
        val PASSWORD = "test".toCharArray()
    }
}
