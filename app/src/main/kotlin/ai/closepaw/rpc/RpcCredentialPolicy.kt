package ai.closepaw.rpc

import kotlinx.serialization.Serializable

@Serializable
data class RpcIdentity(
    val rigId: String,
    val deviceId: String,
    val certSerial: String,
    val keyVersion: Int,
    val notAfterEpochMs: Long,
)

enum class RpcCredentialState { NOT_ENROLLED, ENROLLED, EXPIRING_SOON, EXPIRED, UNAVAILABLE }

data class RpcCredentialStatus(val identity: RpcIdentity?, val state: RpcCredentialState)

internal fun classifyCredential(expiryMs: Long?, nowMs: Long) = when {
    expiryMs == null -> RpcCredentialState.NOT_ENROLLED
    expiryMs <= nowMs -> RpcCredentialState.EXPIRED
    expiryMs - nowMs <= CredentialRotationPlanner.RENEWAL_WINDOW_MS -> RpcCredentialState.EXPIRING_SOON
    else -> RpcCredentialState.ENROLLED
}

enum class RpcRotationAction { IDLE, ISSUE_NEXT, TRY_NEXT, NEXT_ONLY, RETIRE_CURRENT }

object CredentialRotationPlanner {
    const val RENEWAL_WINDOW_MS = 30L * 86_400_000
    const val MAX_OVERLAP_MS = 7L * 86_400_000

    fun plan(currentExpiryMs: Long, nextIssuedAtMs: Long?, nextConnected: Boolean, nowMs: Long) = when {
        nextIssuedAtMs != null && nextConnected -> RpcRotationAction.RETIRE_CURRENT
        nextIssuedAtMs != null && (nowMs >= currentExpiryMs ||
            nowMs - nextIssuedAtMs >= MAX_OVERLAP_MS) -> RpcRotationAction.NEXT_ONLY
        nextIssuedAtMs != null -> RpcRotationAction.TRY_NEXT
        classifyCredential(currentExpiryMs, nowMs) == RpcCredentialState.EXPIRING_SOON ->
            RpcRotationAction.ISSUE_NEXT
        else -> RpcRotationAction.IDLE
    }
}
