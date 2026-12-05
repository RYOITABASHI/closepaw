package ai.closepaw.app

import ai.closepaw.adb.AdbConnectionManager
import ai.closepaw.adb.AdbIdentityState
import ai.closepaw.adb.AdbProbeConfirmation
import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.adb.AdbTrustProbe
import ai.closepaw.adb.AdbTlsTrust
import ai.closepaw.adb.confirmProbeTrustLoss
import ai.closepaw.adb.probeAuditEvidence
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
 *   readable, otherwise by diagnostic TLS probes ([AdbTrustProbe]) whose
 *   failure sits at/after the certificate-verification phase — and which
 *   must reproduce identically on a second probe in the same attempt (see
 *   [confirmProbeTrustLoss]). Port rotation and transient connect failures
 *   never reach the pairing step.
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
    private val recordEvent: (detail: String, evidence: String?) -> Unit,
    private val onPaired: () -> Unit,
) {

    private fun record(detail: String, evidence: String? = null) = recordEvent(detail, evidence)

    /**
     * Returns true when the channel ends the repair connected. Bounded as a
     * whole: the caller holds the heal gate for the duration, and pairing plus
     * verification retries could otherwise stretch past a minute.
     */
    suspend fun run(): Boolean =
        withTimeoutOrNull(RUN_TIMEOUT_MS) { runUnbounded() }
            ?: false.also { record("adb_trust_repair_timed_out", "timeout_ms=$RUN_TIMEOUT_MS") }

    private suspend fun runUnbounded(): Boolean {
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
        record(
            if (connected) "adb_trust_repaired" else "adb_trust_repair_unverified",
            if (connected) null else "connect_error=${channel.lastConnectionError ?: "none"}",
        )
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
            AdbWirelessManager.AuthorizationStatus.UNREADABLE -> confirmTrustLossByProbe(manager)
        }
    }

    /** The port a probe should target right now, re-resolved per call. */
    private fun resolveProbePort(): Int? {
        val ports = channel.portStatus()
        return ports.discoveredPort ?: ports.lastPort
    }

    /**
     * The EACCES fallback: `adb_keys` cannot be read, so the diagnostic
     * probe is the only discriminator. A first probe that completes trusted
     * or stays inconclusive settles the attempt without pairing (the
     * inconclusive outcome records the raw observation as audit evidence —
     * phase, form, exception class, alert, port — so a field failure shows
     * why the classifier held back). A rejected first probe must reproduce
     * identically on a second probe against the re-resolved port before it
     * counts as trust loss; a port that moved in between is NSD rotation
     * and is treated as transient.
     */
    private fun confirmTrustLossByProbe(manager: AdbConnectionManager): Boolean {
        val port = resolveProbePort() ?: run {
            record("adb_trust_repair_no_port")
            return false
        }
        val first = AdbTrustProbe.probe(manager, port)
        when (first.trust) {
            AdbTlsTrust.TRUSTED -> {
                record("adb_trust_repair_not_needed")
                return false
            }
            AdbTlsTrust.INCONCLUSIVE -> {
                record("adb_trust_repair_inconclusive", probeAuditEvidence(first, port))
                return false
            }
            AdbTlsTrust.CERT_REJECTED -> Unit
        }
        val resolved = resolveProbePort()
        val portChanged = resolved == null || resolved != port
        val second = if (portChanged) null else AdbTrustProbe.probe(manager, port)
        return when (confirmProbeTrustLoss(first, second, portChanged)) {
            AdbProbeConfirmation.CONFIRMED_TRUST_LOSS -> {
                // The wire evidence that authorized pairing, so the field record
                // shows the certificate flight left before adbd's verdict.
                record(
                    "adb_trust_repair_trust_loss_confirmed",
                    probeAuditEvidence(checkNotNull(second), port) + " first_form=${first.observation.form}",
                )
                true
            }
            AdbProbeConfirmation.PORT_CHANGED -> {
                record(
                    "adb_trust_repair_inconclusive",
                    "probe_form=port_changed probe_port=$port resolved_port=${resolved ?: "none"}",
                )
                false
            }
            else -> {
                val evidence = if (second != null) {
                    probeAuditEvidence(second, port) + " first_form=${first.observation.form}"
                } else {
                    probeAuditEvidence(first, port)
                }
                record("adb_trust_repair_inconclusive", evidence)
                false
            }
        }
    }

    /**
     * Opens the pairing service with a fresh PSK and pairs the channel identity. Mirrors the CDP
     * self-pair flow. The pairing service is closed on every path once its open was attempted
     * (including a failed port discovery after the service was enabled, and cancellation), and a
     * failure records which step failed and the exception class so a field run is diagnosable.
     */
    private suspend fun pair(identity: PairingIdentity): Boolean {
        val pskText = ByteArray(PSK_BYTES).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val psk = pskText.toByteArray(Charsets.UTF_8)
        var step = "open_pair_port"
        var pairPort = -1
        return try {
            pairPort = wirelessManager.openPairPort(PAIR_SERVICE_NAME, psk)
            step = "pair"
            // The peer-info name is the channel's own device name (see
            // AdbConnectionManager), so the adb_keys entry reads as the
            // channel's, distinct from the CDP stack's "ClosePaw@…" entry.
            AdbPairingClient(identity, deviceLabel = CHANNEL_DEVICE_LABEL)
                .pair(AdbConnectionManager.LOCALHOST, pairPort, psk)
            onPaired()
            record("adb_trust_repair_paired", "pair_port=$pairPort")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            record(
                "adb_trust_repair_pair_failed",
                "pair_step=$step pair_port=$pairPort pair_error=${e.javaClass.simpleName}",
            )
            false
        } finally {
            withContext(NonCancellable) {
                runCatching { wirelessManager.closePairPort() }
            }
        }
    }

    private companion object {
        const val PSK_BYTES = 16
        const val PAIR_SERVICE_NAME = "ClosePaw"
        const val CHANNEL_DEVICE_LABEL = "closepaw-spike"
        const val POST_PAIR_SETTLE_MS = 500L
        const val RUN_TIMEOUT_MS = 90_000L
    }
}
