package ai.closepaw.rpc

import android.content.Context
import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Owner-configured Tailnet address and dedicated public CA certificate in DER/base64. */
@Serializable
data class RpcEndpoint(val channelUrl: String, val caCertificateDerBase64: String) {
    internal fun httpsUrl(): HttpUrl {
        require(channelUrl.startsWith("wss://"))
        return ("https://" + channelUrl.removePrefix("wss://")).toHttpUrl().also {
            require(it.username.isEmpty() && it.password.isEmpty() &&
                it.query == null && it.fragment == null)
        }
    }

    internal fun caCertificate() = parseRpcCertificate(caCertificateDerBase64)
}

@Serializable
internal data class RpcCertificateSlot(
    val identity: RpcIdentity,
    val keyAlias: String,
    val certificateChain: List<String>,
    val issuedAtEpochMs: Long,
)

@Serializable
internal data class RpcCertificateSlots(
    val current: RpcCertificateSlot,
    val next: RpcCertificateSlot? = null,
)

class RpcSettingsStore(context: Context) {
    // The API 36 SDK no longer exposes createCredentialProtectedStorageContext();
    // the default context storage IS the credential-protected storage, and the
    // user-unlock gates in RpcResidency / RpcConnectionManager enforce BFU behavior.
    private val prefs = context.applicationContext
        .getSharedPreferences("closepaw_rpc", Context.MODE_PRIVATE)

    fun isEnabled() = prefs.getBoolean("enabled", false)
    fun setEnabled(enabled: Boolean) { prefs.edit().putBoolean("enabled", enabled).apply() }

    fun endpoint(): RpcEndpoint? = prefs.getString("endpoint", null)?.let { Json.decodeFromString(it) }
    fun setEndpoint(endpoint: RpcEndpoint) {
        endpoint.httpsUrl()
        require(endpoint.caCertificate().basicConstraints >= 0)
        prefs.edit().putString("endpoint", Json.encodeToString(endpoint)).apply()
    }

    fun enrolledIdentity(): RpcIdentity? = slots()?.current?.identity

    /**
     * Removes the enrolled identity (certificate slots + their AndroidKeyStore
     * keys) so the device can enroll again. The endpoint and CA stay saved:
     * re-enrollment after a lost or untrusted identity must not force the
     * owner to re-enter them. Best-effort on the key deletion — a key whose
     * slot record is gone can never be selected again.
     */
    fun clearIdentity() {
        val aliases = slots()?.let { slots ->
            listOfNotNull(slots.current.keyAlias, slots.next?.keyAlias)
        }.orEmpty()
        prefs.edit().remove("certificate_slots").commit()
        if (aliases.isNotEmpty()) {
            runCatching {
                val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore")
                    .apply { load(null) }
                aliases.forEach { alias ->
                    if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
                }
            }
        }
    }

    internal fun slots(): RpcCertificateSlots? =
        prefs.getString("certificate_slots", null)?.let { Json.decodeFromString(it) }

    internal fun saveEnrollment(endpoint: RpcEndpoint, slot: RpcCertificateSlot) {
        val previousEndpoint = prefs.getString("endpoint", null)
        val committed = prefs.edit()
            .putString("endpoint", Json.encodeToString(endpoint))
            .putString("certificate_slots", Json.encodeToString(RpcCertificateSlots(slot)))
            .commit()
        if (!committed) {
            prefs.edit().putString("endpoint", previousEndpoint).remove("certificate_slots").apply()
            error("Enrollment could not be saved")
        }
    }
}

internal fun parseRpcCertificate(derBase64: String): X509Certificate =
    CertificateFactory.getInstance("X.509").generateCertificate(
        ByteArrayInputStream(Base64.getDecoder().decode(derBase64)),
    ) as X509Certificate
