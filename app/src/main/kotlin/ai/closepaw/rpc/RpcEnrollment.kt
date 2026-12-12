package ai.closepaw.rpc

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.operator.ContentSigner
import org.bouncycastle.operator.DefaultSignatureAlgorithmIdentifierFinder
import org.bouncycastle.pkcs.PKCS10CertificationRequestBuilder

@Serializable
class RpcEnrollmentRequest(
    val registration_token: String,
    val csr_der_base64: String,
    val device_model: String,
    val android_sdk: Int,
    val package_name: String,
    val app_signing_cert_sha256: List<String>,
)

@Serializable
data class RpcEnrollmentResponse(
    val rig_id: String,
    val device_id: String,
    val key_version: Int,
    val certificate_chain_der_base64: List<String>,
)

fun interface RpcEnrollmentTransport {
    suspend fun exchange(request: RpcEnrollmentRequest): RpcEnrollmentResponse
}

class OkHttpRpcEnrollmentTransport(private val endpoint: RpcEndpoint) : RpcEnrollmentTransport {
    override suspend fun exchange(request: RpcEnrollmentRequest): RpcEnrollmentResponse {
        // Enrollment runs over TLS 1.2: the receiver (OpenSSL 3.6) aborts the
        // cert-less TLS 1.3 handshake from this client with a TLS
        // internal_error alert (measured 2026-12-12, builds 267/268), while
        // cert-less 1.3 handshakes from other stacks succeed and the
        // authenticated channel's 1.3 handshake works. The receiver accepts
        // TLS 1.2 (its minimum), so enrollment takes the interoperable path.
        val client = rpcTls(endpoint.caCertificate(), protocol = "TLSv1.2")
            .clientBuilder(okhttp3.TlsVersion.TLS_1_2).build()
        val url = endpoint.httpsUrl().resolve("/v1/device-enrollment")!!
        val call = client.newCall(Request.Builder().url(url)
            .post(RPC_JSON.encodeToString(request).toRequestBody("application/json".toMediaType())).build())
        try {
            return suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: java.io.IOException) {
                        android.util.Log.w("ClosePawMcpAudit", "rpc enroll https failed (diag): " +
                            generateSequence(e as Throwable) { it.cause }.take(5)
                                .joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message?.take(160)}" })
                        continuation.resumeWithException(IllegalStateException("Enrollment HTTPS failed"))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val result = response.use {
                                if (!it.isSuccessful) {
                                    android.util.Log.w("ClosePawMcpAudit",
                                        "rpc enroll rejected (diag): http=${it.code}")
                                }
                                check(it.isSuccessful) { "Enrollment exchange rejected" }
                                val source = checkNotNull(it.body).source()
                                check(!source.request(RPC_MAX_MESSAGE_BYTES + 1L))
                                RPC_JSON.decodeFromString<RpcEnrollmentResponse>(source.readUtf8())
                            }
                            continuation.resume(result)
                        } catch (_: Exception) {
                            continuation.resumeWithException(IllegalStateException("Invalid enrollment response"))
                        }
                    }
                })
            }
        } finally {
            client.connectionPool.evictAll()
        }
    }
}

/** Invoked only by an explicit, in-app owner enrollment action. */
class RpcEnrollment(context: Context) {
    private val app = context.applicationContext

    suspend fun enroll(
        registrationToken: String,
        tokenIssuedAtEpochMs: Long,
        endpoint: RpcEndpoint,
        transport: RpcEnrollmentTransport = OkHttpRpcEnrollmentTransport(endpoint),
    ): RpcIdentity = withContext(Dispatchers.IO) {
        enrollmentLock.withLock {
            check(app.getSystemService(UserManager::class.java)?.isUserUnlocked == true)
            require(registrationToken.isNotBlank())
            require(System.currentTimeMillis() - tokenIssuedAtEpochMs in 0L until 600_000L)
            endpoint.httpsUrl()
            val ca = endpoint.caCertificate()
            require(ca.basicConstraints >= 0)
            val store = RpcSettingsStore(app)
            check(store.slots() == null) { "This device already has an enrolled identity" }

            val alias = "closepaw.rpc." + UUID.randomUUID()
            var saved = false
            try {
                val keyPair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    .apply {
                        initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE).build())
                    }.generateKeyPair()
                val csr = PKCS10CertificationRequestBuilder(X500Name("CN=ClosePaw RPC"),
                    SubjectPublicKeyInfo.getInstance(keyPair.public.encoded))
                    .build(csrSigner(keyPair.private))
                val encoder = Base64.getEncoder()
                @Suppress("DEPRECATION")
                val signatures = app.packageManager.getPackageInfo(app.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners.orEmpty()
                check(signatures.isNotEmpty())
                android.util.Log.w("ClosePawMcpAudit", "rpc enroll exchange starting (diag)")
                val response = withTimeout(30_000) {
                    transport.exchange(RpcEnrollmentRequest(registrationToken, encoder.encodeToString(csr.encoded),
                        Build.MODEL, Build.VERSION.SDK_INT, app.packageName,
                        signatures.map { encoder.encodeToString(MessageDigest.getInstance("SHA-256")
                            .digest(it.toByteArray())) }))
                }
                require(response.rig_id.isNotBlank() && response.device_id.isNotBlank() && response.key_version > 0)
                val leaf = parseRpcCertificate(response.certificate_chain_der_base64.first())
                leaf.checkValidity()
                check(leaf.publicKey.encoded.contentEquals(keyPair.public.encoded))
                val identity = RpcIdentity(response.rig_id, response.device_id, leaf.serialNumber.toString(16),
                    response.key_version, leaf.notAfter.time)
                val slot = RpcCertificateSlot(identity, alias, response.certificate_chain_der_base64, leaf.notBefore.time)
                withTimeout(30_000) { verifyEnrollment(endpoint, clientAuth(slot, ca), identity) }
                store.saveEnrollment(endpoint, slot)
                saved = true
                identity
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error("RPC enrollment failed")
            } finally {
                if (!saved) runCatching { androidKeyStore().deleteEntry(alias) }
            }
        }
    }

    private companion object {
        val enrollmentLock = Mutex()
    }
}

private fun csrSigner(key: PrivateKey): ContentSigner {
    val signer = Signature.getInstance("SHA256withECDSA").apply { initSign(key) }
    return object : ContentSigner {
        override fun getAlgorithmIdentifier() = DefaultSignatureAlgorithmIdentifierFinder().find("SHA256withECDSA")
        override fun getOutputStream() = object : java.io.OutputStream() {
            override fun write(b: Int) { signer.update(b.toByte()) }
            override fun write(b: ByteArray, off: Int, len: Int) { signer.update(b, off, len) }
        }
        override fun getSignature(): ByteArray = signer.sign()
    }
}

private suspend fun verifyEnrollment(endpoint: RpcEndpoint, auth: RpcTlsClientAuth, identity: RpcIdentity) {
    val client = auth.clientBuilder().build()
    try {
        suspendCancellableCoroutine<Unit> { continuation ->
            val hello = RpcHello(rig_id = identity.rigId, device_id = identity.deviceId,
                client_instance_id = rpcClientInstanceId, boot_id = rpcBootId, connection_id = UUID.randomUUID().toString(),
                last_server_seq_acked = 0, last_client_seq_acked = 0, capabilities_digest = "",
                stop_all = true, client_wall_time = Instant.now().toString(),
                client_monotonic_ms = android.os.SystemClock.elapsedRealtime())
            val done = java.util.concurrent.atomic.AtomicBoolean()
            val listener = object : WebSocketListener() {
                private fun finish(valid: Boolean) {
                    if (!done.compareAndSet(false, true)) return
                    if (valid) continuation.resume(Unit)
                    else continuation.resumeWithException(IllegalStateException("Enrollment mTLS verification failed"))
                }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (response.handshake?.localCertificates.isNullOrEmpty() ||
                        !webSocket.send(RPC_JSON.encodeToString(hello))) {
                        finish(false)
                        webSocket.cancel()
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val welcome = runCatching { decodeWelcome(text) }.getOrNull()
                    finish(welcome != null)
                    webSocket.cancel()
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    finish(false)
                    webSocket.cancel()
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    runCatching { response?.close() }
                    finish(false)
                }
            }
            val socket = client.newWebSocket(Request.Builder().url(endpoint.httpsUrl()).build(), listener)
            continuation.invokeOnCancellation { socket.cancel() }
        }
    } finally {
        client.connectionPool.evictAll()
    }
}
