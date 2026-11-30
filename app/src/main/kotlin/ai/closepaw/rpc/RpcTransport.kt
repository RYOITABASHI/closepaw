package ai.closepaw.rpc

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement

interface RpcTransport {
    val snapshot: StateFlow<RpcConnectionSnapshot>
    val inboundFrames: SharedFlow<RpcInboundFrame>
    suspend fun sendText(frame: String): RpcSendResult
    fun start()
    fun stop()
    fun requestReconnect(reason: String)
}

data class RpcConnectionSnapshot(
    val state: RpcState = RpcState.DISABLED,
    val connectionEpoch: Long? = null,
    val sessionId: String? = null,
    val connectedSinceElapsedMs: Long? = null,
    val lastDisconnectReason: String? = null,
    val stopAllActive: Boolean = false,
    val credentialState: RpcCredentialState = RpcCredentialState.NOT_ENROLLED,
)

data class RpcInboundFrame(val text: String, val receivedElapsedMs: Long, val connectionEpoch: Long)

sealed interface RpcSendResult {
    data object Sent : RpcSendResult
    data class NotActive(val state: RpcState) : RpcSendResult
    data class IoFailure(val reason: String) : RpcSendResult
}

fun interface RpcHeartbeatFieldsProvider {
    fun fields(): Map<String, JsonElement>
}
