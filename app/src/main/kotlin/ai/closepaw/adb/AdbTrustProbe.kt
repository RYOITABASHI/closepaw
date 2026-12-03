package ai.closepaw.adb

import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/** Outcome of a diagnostic TLS handshake against the local adbd connect port. */
internal enum class AdbTlsTrust { TRUSTED, CERT_REJECTED, INCONCLUSIVE }

/**
 * Extracts the TLS alert description from an exception chain, normalized to
 * the underscored token form (`certificate_unknown`, `handshake_failure`, …),
 * or null when no known alert is mentioned. Conscrypt/BoringSSL surface
 * alerts inside exception messages in several spellings — "sslv3 alert
 * certificate unknown", `SSLV3_ALERT_CERTIFICATE_UNKNOWN`, "Received fatal
 * alert: certificate_unknown" — so the search runs over the normalized
 * (lowercased, underscores folded to spaces) message of every cause.
 */
internal fun tlsAlertToken(error: Throwable?): String? {
    var current = error
    while (current != null) {
        val message = current.message?.lowercase()?.replace('_', ' ').orEmpty()
        for (phrase in TLS_ALERT_PHRASES) {
            if (phrase in message) return phrase.replace(' ', '_')
        }
        current = current.cause
    }
    return null
}

// Longest first so a specific phrase wins over a shorter overlapping one.
private val TLS_ALERT_PHRASES = listOf(
    "unsupported certificate",
    "certificate unknown",
    "certificate expired",
    "certificate revoked",
    "certificate required",
    "handshake failure",
    "bad certificate",
    "no certificate",
    "protocol version",
    "illegal parameter",
    "internal error",
    "access denied",
    "decode error",
    "decrypt error",
    "unknown ca",
)

/**
 * Classifies a failed diagnostic handshake from its exception alone. adbd
 * aborts the handshake with a `certificate_unknown` alert when the presented
 * client key is not in its trust store; Conscrypt surfaces that alert in the
 * exception message chain (e.g. "SSL handshake aborted: ... sslv3 alert
 * certificate unknown" or the BoringSSL reason string
 * `SSLV3_ALERT_CERTIFICATE_UNKNOWN`). Anything else — refused connections,
 * timeouts, protocol errors — says nothing about trust and stays
 * [AdbTlsTrust.INCONCLUSIVE].
 *
 * Kept for the alert-only call sites; the repair flow uses the phase-aware
 * [classifyProbe], which also covers the TLS 1.3 shapes where no
 * certificate alert ever reaches the client.
 */
internal fun classifyAdbTlsFailure(error: Throwable?): AdbTlsTrust =
    if (tlsAlertToken(error) == "certificate_unknown") {
        AdbTlsTrust.CERT_REJECTED
    } else {
        AdbTlsTrust.INCONCLUSIVE
    }

/** How far a diagnostic probe got before its outcome was decided. */
internal enum class AdbProbePhase {
    /** The TCP connect itself never completed. */
    PRE_TLS,

    /** TLS started, but our certificate was never selected for presentation. */
    HANDSHAKE_BEFORE_CERT,

    /** Our certificate was presented; the failure is at/after verification. */
    CERT_PRESENTED,

    /** The handshake completed, then the server hung up immediately. */
    POST_HANDSHAKE_TERMINATED,

    /** The handshake completed and the peer stayed on the line. */
    HANDSHAKE_COMPLETE,
}

/**
 * What a probe observed, in audit-safe form: enum tokens, a stable form
 * string, the terminal exception's class name and the TLS alert token. Never
 * key material, certificate contents, or peer data.
 */
internal data class AdbProbeObservation(
    val phase: AdbProbePhase,
    val form: String,
    val exceptionClass: String?,
    val alert: String?,
)

internal data class AdbProbeResult(
    val trust: AdbTlsTrust,
    val observation: AdbProbeObservation,
)

/**
 * The raw signals one probe run produced. [AdbTrustProbe] gathers them from
 * a real socket; [classifyProbe] is pure over them so every shape is
 * unit-testable without a device.
 */
internal data class AdbProbeSignals(
    val tcpConnected: Boolean,
    val certificatePresented: Boolean,
    val handshakeCompleted: Boolean,
    val postHandshakeTerminated: Boolean,
    val error: Throwable?,
)

/**
 * Phase-aware classification of one probe.
 *
 * Trust loss (CERT_REJECTED) requires the failure to sit at or after the
 * certificate-verification phase:
 * - a `certificate_unknown` alert anywhere in the failure chain (the TLS 1.2
 *   shape, and the post-handshake alert shape in TLS 1.3);
 * - a handshake abort after our certificate was presented — in TLS 1.3 the
 *   server's verdict on the client certificate often arrives as a bare abort
 *   or reset rather than a readable alert;
 * - a completed handshake followed by immediate server termination — in
 *   TLS 1.3 the client finishes its side before the server has verified the
 *   certificate, so a rejecting adbd only becomes visible when it hangs up
 *   instead of waiting for the first protocol bytes.
 *
 * Never trust loss: failures before the TCP connect or before the
 * certificate was presented, and timeouts at any phase (a slow peer is not
 * evidence about trust). Even a CERT_REJECTED here is only a candidate —
 * pairing requires the reproduction rule in [confirmProbeTrustLoss].
 */
internal fun classifyProbe(signals: AdbProbeSignals): AdbProbeResult {
    val alert = tlsAlertToken(signals.error)
    val exceptionClass = deepestCause(signals.error)?.javaClass?.simpleName
    fun result(trust: AdbTlsTrust, phase: AdbProbePhase, form: String) =
        AdbProbeResult(trust, AdbProbeObservation(phase, form, exceptionClass, alert))

    if (alert == "certificate_unknown") {
        val phase = when {
            signals.handshakeCompleted -> AdbProbePhase.POST_HANDSHAKE_TERMINATED
            signals.certificatePresented -> AdbProbePhase.CERT_PRESENTED
            else -> AdbProbePhase.HANDSHAKE_BEFORE_CERT
        }
        return result(AdbTlsTrust.CERT_REJECTED, phase, "alert_certificate_unknown")
    }
    if (!signals.tcpConnected) {
        val form = when (signals.error) {
            is ConnectException -> "connect_refused"
            is SocketTimeoutException -> "connect_timeout"
            is SocketException -> "connect_reset"
            else -> "connect_failed"
        }
        return result(AdbTlsTrust.INCONCLUSIVE, AdbProbePhase.PRE_TLS, form)
    }
    val error = signals.error
    if (error is SocketTimeoutException && !signals.handshakeCompleted) {
        val phase = if (signals.certificatePresented) {
            AdbProbePhase.CERT_PRESENTED
        } else {
            AdbProbePhase.HANDSHAKE_BEFORE_CERT
        }
        return result(AdbTlsTrust.INCONCLUSIVE, phase, "handshake_timeout")
    }
    if (signals.handshakeCompleted) {
        return if (signals.postHandshakeTerminated) {
            val form = if (alert != null) "alert_$alert" else "post_handshake_terminated"
            result(AdbTlsTrust.CERT_REJECTED, AdbProbePhase.POST_HANDSHAKE_TERMINATED, form)
        } else {
            result(AdbTlsTrust.TRUSTED, AdbProbePhase.HANDSHAKE_COMPLETE, "handshake_ok")
        }
    }
    val phase = if (signals.certificatePresented) {
        AdbProbePhase.CERT_PRESENTED
    } else {
        AdbProbePhase.HANDSHAKE_BEFORE_CERT
    }
    if (signals.certificatePresented && error != null) {
        val form = if (alert != null) "alert_$alert" else "abort_after_cert"
        return result(AdbTlsTrust.CERT_REJECTED, phase, form)
    }
    val form = when {
        alert != null -> "alert_$alert"
        error is SocketException -> "reset_before_cert"
        else -> "handshake_failed"
    }
    return result(AdbTlsTrust.INCONCLUSIVE, phase, form)
}

private fun deepestCause(error: Throwable?): Throwable? {
    var current = error
    while (current?.cause != null && current.cause !== current) {
        current = current.cause
    }
    return current
}

/** Outcome of the two-probe reproduction rule for one repair attempt. */
internal enum class AdbProbeConfirmation {
    /** Two consecutive probes classified the same rejection: pairing may proceed. */
    CONFIRMED_TRUST_LOSS,

    /** The first probe completed a trusted handshake. */
    TRUSTED,

    /** Anything else: single, differing, or inconclusive probes. No pairing. */
    INCONCLUSIVE,

    /** The resolved connect port moved between the probes: transient, no pairing. */
    PORT_CHANGED,
}

/**
 * The reproduction rule: a probe-classified rejection authorizes pairing
 * only when a second probe, run in the same repair attempt against the same
 * re-resolved port, classifies *identically* (same rejection, same form). A
 * port that moved between the probes is NSD rotation, not trust evidence.
 */
internal fun confirmProbeTrustLoss(
    first: AdbProbeResult,
    second: AdbProbeResult?,
    portChanged: Boolean,
): AdbProbeConfirmation = when (first.trust) {
    AdbTlsTrust.TRUSTED -> AdbProbeConfirmation.TRUSTED
    AdbTlsTrust.INCONCLUSIVE -> AdbProbeConfirmation.INCONCLUSIVE
    AdbTlsTrust.CERT_REJECTED -> when {
        portChanged -> AdbProbeConfirmation.PORT_CHANGED
        second == null -> AdbProbeConfirmation.INCONCLUSIVE
        second.trust == AdbTlsTrust.CERT_REJECTED &&
            second.observation.form == first.observation.form ->
            AdbProbeConfirmation.CONFIRMED_TRUST_LOSS
        else -> AdbProbeConfirmation.INCONCLUSIVE
    }
}

/**
 * The audit evidence recorded with an inconclusive probe outcome, so a field
 * failure shows *why* the classifier held back: phase reached, stable form,
 * terminal exception class, TLS alert if one surfaced, and the NSD port
 * probed. Contains no key material or certificate contents by construction —
 * the observation it formats never carries any.
 */
internal fun probeAuditEvidence(result: AdbProbeResult, port: Int): String =
    "probe_phase=${result.observation.phase.name.lowercase()} " +
        "probe_form=${result.observation.form} " +
        "probe_error=${result.observation.exceptionClass ?: "none"} " +
        "probe_alert=${result.observation.alert ?: "none"} " +
        "probe_port=$port"

/**
 * Diagnostic handshake that presents the channel identity to adbd exactly the
 * way the real connection does, purely to learn whether adbd still trusts
 * that key. The channel's own connect path collapses every failure into
 * CONNECT_FAILED, so this probe is the only place the failure shape is
 * observable. Loopback only; no ADB protocol bytes are exchanged, and the
 * real connection path (with its own validation) is unaffected — the probe's
 * trust manager accepts the server side unconditionally because the only
 * question being asked is whether the server accepts *our* certificate.
 *
 * After a completed handshake the probe listens briefly: a trusting adbd
 * waits for the client to open the protocol exchange, while a rejecting one
 * (the TLS 1.3 client-certificate verdict) hangs up at once. That read is
 * what separates TRUSTED from the post-handshake termination form.
 */
internal object AdbTrustProbe {

    fun probe(manager: AdbConnectionManager, port: Int, timeoutMs: Int = 5_000): AdbProbeResult {
        val keyManager: ChannelKeyManager
        val context: SSLContext
        try {
            keyManager = ChannelKeyManager(manager.privateKey, manager.certificate as X509Certificate)
            context = SSLContext.getInstance("TLS")
            context.init(
                arrayOf(keyManager),
                arrayOf<TrustManager>(AcceptingTrustManager),
                SecureRandom(),
            )
        } catch (e: Exception) {
            return classifyProbe(
                AdbProbeSignals(
                    tcpConnected = false,
                    certificatePresented = false,
                    handshakeCompleted = false,
                    postHandshakeTerminated = false,
                    error = e,
                ),
            )
        }

        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(AdbConnectionManager.LOCALHOST, port), timeoutMs)
        } catch (e: Exception) {
            return classifyProbe(
                AdbProbeSignals(
                    tcpConnected = false,
                    certificatePresented = false,
                    handshakeCompleted = false,
                    postHandshakeTerminated = false,
                    error = e,
                ),
            )
        }

        var handshakeError: Throwable? = null
        var terminated = false
        var terminatedError: Throwable? = null
        try {
            raw.use {
                val socket = context.socketFactory.createSocket(
                    raw,
                    AdbConnectionManager.LOCALHOST,
                    port,
                    true,
                ) as SSLSocket
                socket.soTimeout = timeoutMs
                socket.use {
                    it.startHandshake()
                    it.soTimeout = POST_HANDSHAKE_READ_TIMEOUT_MS
                    try {
                        if (it.inputStream.read() == -1) terminated = true
                    } catch (e: SocketTimeoutException) {
                        // The peer is waiting for us to speak first: alive.
                    } catch (e: Exception) {
                        terminated = true
                        terminatedError = e
                    }
                }
            }
        } catch (e: Exception) {
            handshakeError = e
        }
        return classifyProbe(
            AdbProbeSignals(
                tcpConnected = true,
                certificatePresented = keyManager.certificatePresented,
                handshakeCompleted = handshakeError == null,
                postHandshakeTerminated = terminated,
                error = handshakeError ?: terminatedError,
            ),
        )
    }

    /** Presents exactly one identity: the channel's stored key and certificate. */
    private class ChannelKeyManager(
        private val privateKey: PrivateKey,
        private val certificate: X509Certificate,
    ) : X509ExtendedKeyManager() {
        private val chain = arrayOf(certificate)

        /**
         * Set when the TLS stack selects this identity for presentation —
         * i.e. the handshake reached the client-certificate phase. This is
         * the signal that separates "failed before our certificate" from
         * "failed at/after the server's verdict on it".
         */
        @Volatile var certificatePresented: Boolean = false
            private set

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(ALIAS)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String {
            certificatePresented = true
            return ALIAS
        }

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(ALIAS)

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = ALIAS

        override fun getCertificateChain(alias: String?): Array<X509Certificate> {
            certificatePresented = true
            return chain
        }

        override fun getPrivateKey(alias: String?): PrivateKey {
            certificatePresented = true
            return privateKey
        }

        private companion object {
            const val ALIAS = "closepaw-channel"
        }
    }

    private object AcceptingTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** Long enough for a rejecting peer's hangup to land; a trusting peer just lets it lapse. */
    private const val POST_HANDSHAKE_READ_TIMEOUT_MS = 1_000
}
