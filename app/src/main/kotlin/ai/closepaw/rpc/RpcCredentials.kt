package ai.closepaw.rpc

import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Principal
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion

class RpcTlsClientAuth internal constructor(
    val socketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
)

interface RpcCredentialProvider {
    fun status(): RpcCredentialStatus
    fun buildClientAuth(identity: RpcIdentity): RpcTlsClientAuth
}

internal fun androidKeyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

internal class AndroidRpcCredentialProvider(
    private val store: RpcSettingsStore,
    private val endpoint: RpcEndpoint,
) : RpcCredentialProvider {
    override fun status(): RpcCredentialStatus {
        var identity: RpcIdentity? = null
        return try {
            val current = store.slots()?.current ?: return RpcCredentialStatus(null, RpcCredentialState.NOT_ENROLLED)
            identity = current.identity
            val state = if (androidKeyStore().containsAlias(current.keyAlias)) {
                classifyCredential(identity.notAfterEpochMs, System.currentTimeMillis())
            } else RpcCredentialState.UNAVAILABLE
            RpcCredentialStatus(identity, state)
        } catch (_: Exception) {
            RpcCredentialStatus(identity, RpcCredentialState.UNAVAILABLE)
        }
    }

    override fun buildClientAuth(identity: RpcIdentity): RpcTlsClientAuth {
        val current = requireNotNull(store.slots()?.current)
        check(current.identity == identity)
        return clientAuth(current, endpoint.caCertificate())
    }
}

internal fun clientAuth(slot: RpcCertificateSlot, ca: X509Certificate): RpcTlsClientAuth {
    val chain = slot.certificateChain.map(::parseRpcCertificate).toTypedArray()
    chain.first().checkValidity()
    val key = androidKeyStore().getKey(slot.keyAlias, null) as PrivateKey
    check(key.encoded == null && key.algorithm == KeyProperties.KEY_ALGORITHM_EC)
    val manager = object : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            if (keyType == key.algorithm && (issuers.isNullOrEmpty() ||
                    chain.any { it.issuerX500Principal in issuers })) arrayOf(slot.keyAlias) else null
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
            types?.firstNotNullOfOrNull { getClientAliases(it, issuers)?.firstOrNull() }
        override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
            chooseClientAlias(types, issuers, null)
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            chain.copyOf().takeIf { alias == slot.keyAlias }
        override fun getPrivateKey(alias: String?): PrivateKey? = key.takeIf { alias == slot.keyAlias }
    }
    return rpcTls(ca, manager)
}

internal fun rpcTls(ca: X509Certificate, manager: X509ExtendedKeyManager? = null, protocol: String = "TLSv1.3"): RpcTlsClientAuth {
    require(ca.basicConstraints >= 0)
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("rpc-ca", ca)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        .trustManagers.filterIsInstance<X509TrustManager>().single()
    val context = SSLContext.getInstance(protocol).apply {
        init(manager?.let { arrayOf(it) }, arrayOf(trust), null)
    }
    return RpcTlsClientAuth(context.socketFactory, trust)
}

internal fun RpcTlsClientAuth.clientBuilder(version: TlsVersion = TlsVersion.TLS_1_3): OkHttpClient.Builder = OkHttpClient.Builder()
    .sslSocketFactory(socketFactory, trustManager)
    .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
        .tlsVersions(version).build()))
    .proxy(java.net.Proxy.NO_PROXY)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
