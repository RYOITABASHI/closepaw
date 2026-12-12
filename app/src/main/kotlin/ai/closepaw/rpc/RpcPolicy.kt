package ai.closepaw.rpc

import kotlin.random.Random

enum class RpcState { DISABLED, WAIT_NETWORK, CONNECTING, ACTIVE, BACKOFF, AUTH_BLOCKED, SUSPENDED, DRAINING }

internal enum class RpcLifecycleEvent {
    ENABLE, DISABLE, NETWORK_READY, NETWORK_LOST, NETWORK_CHANGED, DRAINED,
    WELCOME, AUTH_FAILURE, AUTH_FAILURE_RETRYABLE, IO_FAILURE, RETRY_TIMER, EXPLICIT_RETRY, STOP_ALL, RESUME,
}

internal class RpcLifecycle(initial: RpcState = RpcState.DISABLED) {
    var state = initial
        private set

    fun move(event: RpcLifecycleEvent) {
        state = when (event) {
            RpcLifecycleEvent.ENABLE -> if (state == RpcState.DISABLED) RpcState.WAIT_NETWORK else state
            RpcLifecycleEvent.DISABLE -> RpcState.DISABLED
            RpcLifecycleEvent.NETWORK_READY -> if (state == RpcState.WAIT_NETWORK) RpcState.CONNECTING else state
            RpcLifecycleEvent.NETWORK_LOST -> when (state) {
                RpcState.CONNECTING, RpcState.ACTIVE, RpcState.BACKOFF, RpcState.DRAINING -> RpcState.WAIT_NETWORK
                else -> state
            }
            RpcLifecycleEvent.NETWORK_CHANGED -> if (state == RpcState.ACTIVE) RpcState.DRAINING else state
            RpcLifecycleEvent.DRAINED -> if (state == RpcState.DRAINING) RpcState.CONNECTING else state
            RpcLifecycleEvent.WELCOME -> if (state == RpcState.CONNECTING) RpcState.ACTIVE else state
            RpcLifecycleEvent.AUTH_FAILURE -> when (state) {
                RpcState.WAIT_NETWORK, RpcState.CONNECTING, RpcState.ACTIVE, RpcState.BACKOFF,
                RpcState.SUSPENDED -> RpcState.AUTH_BLOCKED
                else -> state
            }
            RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE -> when (state) {
                RpcState.WAIT_NETWORK, RpcState.CONNECTING, RpcState.ACTIVE, RpcState.BACKOFF,
                RpcState.SUSPENDED, RpcState.AUTH_BLOCKED -> RpcState.BACKOFF
                else -> state
            }
            RpcLifecycleEvent.IO_FAILURE -> when (state) {
                RpcState.CONNECTING, RpcState.ACTIVE -> RpcState.BACKOFF
                else -> state
            }
            RpcLifecycleEvent.RETRY_TIMER -> if (state == RpcState.BACKOFF) RpcState.CONNECTING else state
            RpcLifecycleEvent.EXPLICIT_RETRY -> when (state) {
                RpcState.AUTH_BLOCKED, RpcState.ACTIVE, RpcState.BACKOFF -> RpcState.CONNECTING
                else -> state
            }
            RpcLifecycleEvent.STOP_ALL -> when (state) {
                RpcState.WAIT_NETWORK, RpcState.CONNECTING, RpcState.ACTIVE, RpcState.BACKOFF,
                RpcState.DRAINING -> RpcState.SUSPENDED
                else -> state
            }
            RpcLifecycleEvent.RESUME -> if (state == RpcState.SUSPENDED) RpcState.WAIT_NETWORK else state
        }
    }
}

/**
 * Routes an authentication failure to its lifecycle event. A failure seen
 * while the credential store cannot be read — the user has not unlocked
 * yet (BFU: key material lives in credential-encrypted storage), or the
 * provider currently reports UNAVAILABLE — is transient and must retry
 * with backoff, never park. A failure with usable material in hand while
 * unlocked is a genuinely rejected credential and keeps the AUTH_BLOCKED
 * treatment.
 */
internal fun rpcAuthFailureEvent(userUnlocked: Boolean, credentialState: RpcCredentialState): RpcLifecycleEvent =
    if (!userUnlocked || credentialState == RpcCredentialState.UNAVAILABLE) {
        RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE
    } else {
        RpcLifecycleEvent.AUTH_FAILURE
    }

/**
 * The local retry deadline for an AUTH_BLOCKED park. Armed on every entry
 * into the park — a local client-auth build failure ([onBuildFailure]) or a
 * transport-level auth rejection ([onParked]) — so a parked manager always
 * re-enters connect() on the periodic driver instead of waiting forever for
 * an external trigger (unlock edge, identity change). [isDue] still gates
 * on usable credential material, so EXPIRED / NOT_ENROLLED parks never spin.
 */
internal class RpcLocalAuthRetry {
    private var retryAt: Long? = null

    fun onBuildFailure(hasBuiltClientAuth: Boolean, nowMs: Long): RpcLifecycleEvent {
        if (!hasBuiltClientAuth) return RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE
        retryAt = nowMs + 120_000L
        return RpcLifecycleEvent.AUTH_FAILURE
    }

    /** Arms the retry deadline when the manager parks in AUTH_BLOCKED. */
    fun onParked(nowMs: Long) {
        retryAt = nowMs + 120_000L
    }

    fun isDue(state: RpcState, credentialState: RpcCredentialState, nowMs: Long): Boolean =
        state == RpcState.AUTH_BLOCKED &&
            (credentialState == RpcCredentialState.ENROLLED || credentialState == RpcCredentialState.EXPIRING_SOON) &&
            retryAt?.let { nowMs >= it } == true

    fun clear() {
        retryAt = null
    }

    /** Diagnostic readout: the currently armed deadline, if any. */
    fun deadline(): Long? = retryAt
}

internal fun rpcClientAuthFailureReason(error: Exception): String {
    val type = error.javaClass.simpleName.ifEmpty { "Exception" }.take(64)
    // Provider messages can contain key aliases, certificate details or paths.
    // Retain only complete, known-safe messages. Truncating arbitrary text can still expose secrets.
    val message = when (val raw = error.message) {
        null, "" -> "no_message"
        "Keystore operation failed", "User not authenticated", "Key permanently invalidated",
        "Failed to obtain information about private key", "Required value was null.", "Check failed." -> raw
        else -> "message_redacted"
    }
    return "client_auth_unavailable:$type:$message"
}

/**
 * Whether a live connection manager is missing its method runtime only
 * because the enrolled identity was not readable when the manager was
 * born (design F5). The runtime is keyed by device_id, so it can only be
 * created once an identity reads; an endpoint that never changes must
 * not strand a manager without its runtime, so residency completes it
 * retroactively on a later sync pass when this holds.
 */
internal fun rpcRuntimeCompletionNeeded(
    managerPresent: Boolean,
    runtimePresent: Boolean,
    identityPresent: Boolean,
): Boolean = managerPresent && !runtimePresent && identityPresent

/** Detects locked-to-unlocked transitions from per-tick lock samples. */
internal class RpcUnlockTracker {
    private var unlocked = false

    /** Returns true exactly once per locked-to-unlocked transition. */
    fun sample(nowUnlocked: Boolean): Boolean {
        val edge = nowUnlocked && !unlocked
        unlocked = nowUnlocked
        return edge
    }
}

internal object RpcTiming {
    const val HEARTBEAT_TIMEOUT_MS = 105_000L
    fun stable(activeMs: Long) = activeMs >= 600_000L

    fun backoff(attempt: Int, retryAfterMs: Long?, random: (Long) -> Long = ::sample): Long =
        retryAfterMs?.coerceAtLeast(0) ?: random(minOf(300_000L, 1_000L shl attempt.coerceIn(0, 9)))

    fun heartbeat(random: (Long) -> Long = ::sample): Long = 40_500L + random(9_000L)

    private fun sample(inclusiveUpper: Long) = Random.nextLong(inclusiveUpper + 1)
}

internal class RpcEpoch {
    private var highWater = -1L
    var current: Long? = null
        private set

    fun adopt(epoch: Long): Boolean {
        if (epoch < 0 || epoch < highWater) return false
        highWater = epoch
        current = epoch
        return true
    }

    fun invalidate() { current = null }

    fun accepts(epoch: Long?): Boolean = current != null && (epoch == null || epoch == current)
}
