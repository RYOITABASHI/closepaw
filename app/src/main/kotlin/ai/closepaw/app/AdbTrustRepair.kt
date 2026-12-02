package ai.closepaw.app

import ai.closepaw.adb.AdbConnectionManager
import ai.closepaw.adb.AdbIdentityState
import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.adb.AdbTrustProbe
import ai.closepaw.adb.AdbTlsTrust
import ai.closepaw.browser.cdp.wireless.AdbPairingClient
import ai.closepaw.browser.cdp.wireless.AdbWirelessManager
import ai.closepaw.browser.cdp.wireless.AndroidPubkey
import ai.closepaw.browser.cdp.wireless.PairingIdentity
import android.content.Context
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Presents the shell channel's own stored certificate as a [PairingIdentity].
 * This is what makes the repair authorize the right key: the pairing exchange
 * records the peer-info public key in adbd's trust store, so pairing with any
 * other identity (e.g. the CDP stack's self-pair key) would leave the channel
 * exactly as broken as before.
 */
internal class ChannelPairingIdentity(private val certificate: Certificate) : PairingIdentity {
    override fun publicKey(): RSAPublicKey = certificate.publicKey as RSAPublicKey

    override fun androidPubkeyBase64(): String =
        Base64.getEncoder().encodeToString(AndroidPubkey.encode(publicKey()))
}

/**
 * Retries [connect] until it reports success, waiting [delaysMs] between
 * attempts (the last delay repeats if the list is shorter than the gaps).
 * Verification after pairing must go through the real connection: adbd's
 * trust-store reload is event-driven, so a freshly paired key can take a
 * moment to become connectable.
 */
internal suspend fun verifyConnectionWithRetries(
    attempts: Int,
    delaysMs: LongArray,
    delay: suspend (Long) -> Unit,
    connect: suspend () -> Boolean,
): Boolean {
    repeat(attempts) { index ->
        if (connect()) return true
        if (index < attempts - 1) {
            delay(delaysMs.getOrElse(index) { delaysMs.lastOrNull() ?: 0L })
        }
    }
    return false
}

/**
 * Automated recovery for a lost local-ADB trust relationship: re-pairing the
 * shell channel's own identity through the Shizuku-mediated pairing service.
 *
 * Shape (design: ota-autorecovery §8):
 * - The stored identity is only ever *loaded* here ([AdbConnectionManager.loadExisting]);
 *   this class never generates or regenerates a key. A present-but-unreadable
 *   identity aborts the repair instead of being overwritten.
 * - Trust loss is confirmed before pairing: authoritatively by the channel
 *   pubkey's absence from `/data/misc/adb/adb_keys` when that file is
 *   readable, otherwise by a diagnostic TLS handshake that adbd aborts with
 *   the certificate alert. Port rotation and transient connect failures never
 *   reach the pairing step.
 * - Success is a real channel connection afterwards, never the SPAKE2 result
 *   alone.
 *
 * Trigger gating and the attempt budget live in the caller
 * ([AdbTrustRepairPlan] via McpMaintenance); every outcome is audit-logged
 * through [record].
 */
internal class AdbTrustRepair(
    private val app: Context,
    private val channel: AdbShellChannel,
    private val wirelessManager: AdbWirelessManager,
    private val record: (String) -> Unit,
) {

    /** Returns true when the channel ends the repair connected. */
    suspend fun run(): Boolean {
        val manager = AdbConnectionManager.loadExisting(app) ?: run {
            record(
                if (AdbConnectionManager.identityState(app) == AdbIdentityState.UNREADABLE) {
                    "adb_trust_repair_identity_unreadable"
                } else {
                    "adb_trust_repair_identity_missing"
                },
            )
            return false
        }
        val identity = ChannelPairingIdentity(manager.certificate)
        if (!confirmTrustLoss(manager, identity)) return false

        record("adb_trust_repair_attempt")
        if (!pair(identity)) return false
        delay(POST_PAIR_SETTLE_MS)
        val connected = verifyConnectionWithRetries(
            attempts = AdbTrustRepairPlan.VERIFY_ATTEMPTS,
            delaysMs = AdbTrustRepairPlan.VERIFY_DELAYS_MS,
            delay = { delay(it) },
        ) {
            channel.connectAuto()
        }
        record(if (connected) "adb_trust_repaired" else "adb_trust_repair_unverified")
        return connected
    }

    /**
     * True only on positive evidence that adbd no longer trusts the channel
     * key. Any doubt — trust intact, trust store unreachable, probe
     * inconclusive — aborts without pairing.
     */
    private suspend fun confirmTrustLoss(
        manager: AdbConnectionManager,
        identity: PairingIdentity,
    ): Boolean {
        val status = try {
            wirelessManager.pubkeyAuthorizationStatus(identity.androidPubkeyBase64())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            record("adb_trust_repair_status_failed")
            return false
        }
        return when (status) {
            AdbWirelessManager.AuthorizationStatus.AUTHORIZED -> {
                record("adb_trust_repair_not_needed")
                false
            }
            AdbWirelessManager.AuthorizationStatus.NOT_AUTHORIZED -> true
            AdbWirelessManager.AuthorizationStatus.UNREADABLE -> {
                val ports = channel.portStatus()
                val port = ports.discoveredPort ?: ports.lastPort
                if (port == null) {
                    record("adb_trust_repair_no_port")
                    false
                } else {
                    when (AdbTrustProbe.probe(manager, port)) {
                        AdbTlsTrust.CERT_REJECTED -> true
                        AdbTlsTrust.TRUSTED -> {
                            record("adb_trust_repair_not_needed")
                            false
                        }
                        AdbTlsTrust.INCONCLUSIVE -> {
                            record("adb_trust_repair_inconclusive")
                            false
                        }
                    }
                }
            }
        }
    }

    /** Opens the pairing service with a fresh PSK and pairs the channel identity. Mirrors the CDP self-pair flow. */
    private suspend fun pair(identity: PairingIdentity): Boolean {
        val pskText = ByteArray(PSK_BYTES).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val psk = pskText.toByteArray(Charsets.UTF_8)
        return try {
            val pairPort = wirelessManager.openPairPort(PAIR_SERVICE_NAME, psk)
            try {
                // The peer-info name is the channel's own device name (see
                // AdbConnectionManager), so the adb_keys entry reads as the
                // channel's, distinct from the CDP stack's "ClosePaw@…" entry.
                AdbPairingClient(identity, deviceLabel = CHANNEL_DEVICE_LABEL)
                    .pair(AdbConnectionManager.LOCALHOST, pairPort, psk)
                true
            } finally {
                runCatching { wirelessManager.closePairPort() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            record("adb_trust_repair_pair_failed")
            false
        }
    }

    private companion object {
        const val PSK_BYTES = 16
        const val PAIR_SERVICE_NAME = "ClosePaw"
        const val CHANNEL_DEVICE_LABEL = "closepaw-spike"
        const val POST_PAIR_SETTLE_MS = 500L
    }
}
