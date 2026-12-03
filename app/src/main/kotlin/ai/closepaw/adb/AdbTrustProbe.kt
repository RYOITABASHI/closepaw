package ai.closepaw.adb

import java.net.Socket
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
 * Classifies a failed diagnostic handshake. adbd aborts the handshake with a
 * `certificate_unknown` alert when the presented client key is not in its
 * trust store; Conscrypt surfaces that alert in the exception message chain
 * (e.g. "SSL handshake aborted: ... sslv3 alert certificate unknown" or the
 * BoringSSL reason string `SSLV3_ALERT_CERTIFICATE_UNKNOWN`). Anything else —
 * refused connections, timeouts, protocol errors — says nothing about trust
 * and stays [AdbTlsTrust.INCONCLUSIVE].
 */
internal fun classifyAdbTlsFailure(error: Throwable?): AdbTlsTrust {
    var current = error
    while (current != null) {
        val message = current.message?.lowercase()?.replace('_', ' ').orEmpty()
        if ("certificate unknown" in message) return AdbTlsTrust.CERT_REJECTED
        current = current.cause
    }
    return AdbTlsTrust.INCONCLUSIVE
}

/**
 * Diagnostic handshake that presents the channel identity to adbd exactly the
 * way the real connection does, purely to learn whether adbd still trusts
 * that key. The channel's own connect path collapses every failure into
 * CONNECT_FAILED, so this probe is the only place the certificate alert is
 * observable. Loopback only; no ADB protocol bytes are exchanged, and the
 * real connection path (with its own validation) is unaffected — the probe's
 * trust manager accepts the server side unconditionally because the only
 * question being asked is whether the server accepts *our* certificate.
 */
internal object AdbTrustProbe {

    fun probe(manager: AdbConnectionManager, port: Int, timeoutMs: Int = 5_000): AdbTlsTrust {
        return try {
            val socket = openSocket(manager, port, timeoutMs)
            socket.use { it.startHandshake() }
            AdbTlsTrust.TRUSTED
        } catch (e: Exception) {
            classifyAdbTlsFailure(e)
        }
    }

    private fun openSocket(manager: AdbConnectionManager, port: Int, timeoutMs: Int): SSLSocket {
        val certificate = manager.certificate as X509Certificate
        val context = SSLContext.getInstance("TLS")
        context.init(
            arrayOf(ChannelKeyManager(manager.privateKey, certificate)),
            arrayOf<TrustManager>(AcceptingTrustManager),
            SecureRandom(),
        )
        val socket = context.socketFactory.createSocket(AdbConnectionManager.LOCALHOST, port) as SSLSocket
        socket.soTimeout = timeoutMs
        return socket
    }

    /** Presents exactly one identity: the channel's stored key and certificate. */
    private class ChannelKeyManager(
        private val privateKey: PrivateKey,
        private val certificate: X509Certificate,
    ) : X509ExtendedKeyManager() {
        private val chain = arrayOf(certificate)

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(ALIAS)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = ALIAS

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(ALIAS)

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = ALIAS

        override fun getCertificateChain(alias: String?): Array<X509Certificate> = chain

        override fun getPrivateKey(alias: String?): PrivateKey = privateKey

        private companion object {
            const val ALIAS = "closepaw-channel"
        }
    }

    private object AcceptingTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
