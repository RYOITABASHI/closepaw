package ai.closepaw.rpc

import java.time.Instant
import java.util.Collections

/**
 * Method catalog v1 (design section 8) — squad C's method table, kept as the
 * capabilities source. The wire-level request/response/gate types are squad
 * B's canonical classes (RpcEnvelope.kt, RpcWriteGate.kt, RpcDispatcher.kt);
 * squad C's duplicate RpcRequest/RpcResponse/RpcError/RpcWriteGate/
 * RpcDispatcher definitions were removed at integration.
 */
internal enum class RpcClass { READ_ONLY, WRITE_RECOVERY, CONTROL }
internal enum class RpcRetryPolicy { RETRY_IF_NOT_STARTED, NEVER_RETRY, SAFE_RETRY }
internal enum class RpcUiEffect { NONE }
internal enum class RpcVerification { NONE, READ_BACK, OBSERVED, AUTHENTICATED }
internal enum class RpcCapability { WRITE_SECURE_SETTINGS, LOCAL_ADB_PAIRING }

internal data class RpcMethod(
    val safetyClass: RpcClass,
    val idempotent: Boolean,
    val retryPolicy: RpcRetryPolicy,
    val maxRuntimeMs: Long,
    val requiredCapability: RpcCapability?,
    val uiEffect: RpcUiEffect,
    val allowedDuringStopAll: Boolean,
    val cancellable: Boolean,
    val verification: RpcVerification,
    val requiresWriteLease: Boolean,
)

internal object RpcMethods {
    private val read = RpcMethod(
        RpcClass.READ_ONLY, true, RpcRetryPolicy.RETRY_IF_NOT_STARTED, 5_000, null,
        RpcUiEffect.NONE, true, true, RpcVerification.NONE, false,
    )
    val all: Map<String, RpcMethod> = Collections.unmodifiableMap(linkedMapOf(
        "get_device_state" to read,
        "get_service_health" to read,
        "get_wireless_debugging_state" to read,
        "set_wireless_debugging" to RpcMethod(
            RpcClass.WRITE_RECOVERY, true, RpcRetryPolicy.SAFE_RETRY, 15_000,
            RpcCapability.WRITE_SECURE_SETTINGS, RpcUiEffect.NONE, false, false, RpcVerification.READ_BACK, true,
        ),
        "get_local_adb_state" to read,
        "restart_local_adb" to RpcMethod(
            RpcClass.WRITE_RECOVERY, false, RpcRetryPolicy.NEVER_RETRY, 25_000,
            RpcCapability.LOCAL_ADB_PAIRING, RpcUiEffect.NONE, false, false, RpcVerification.AUTHENTICATED, true,
        ),
        "get_capabilities" to read,
        "get_rpc_health" to read,
        "cancel_request" to read.copy(safetyClass = RpcClass.CONTROL, cancellable = false),
        "get_request_status" to read,
    ).apply {
        if (DRILL_RPC_ENABLED) putAll(DrillHoldRpc.methods)
    })
}

/** Effect summary carried in a FINAL response body (design 6.4). */
internal data class RpcEffect(val changed: Boolean, val verification: RpcVerification)

/**
 * Point-in-time view of the RPC channel, consumed by the state/health JSON
 * builders (RpcStateJson). Moved here from squad C's RpcWriteGate.kt at
 * integration; that file is squad B's canonical write gate.
 */
internal data class RpcChannelState(
    val epoch: Long? = null,
    val credentialsValid: Boolean? = null,
    val reconnectCount: Long? = null,
    val lastDisconnectCode: String? = null,
    val heartbeatRttMs: Long? = null,
    val queueDepth: Int? = null,
    val credentialExpiresAt: Instant? = null,
    val lastHeartbeatAt: Instant? = null,
)

internal fun interface RpcChannelStateProvider {
    fun current(): RpcChannelState

    companion object {
        val DISCONNECTED = RpcChannelStateProvider { RpcChannelState() }
    }
}
