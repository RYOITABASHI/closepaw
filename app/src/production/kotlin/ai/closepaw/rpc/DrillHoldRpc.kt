package ai.closepaw.rpc

import java.time.Instant

internal const val DRILL_RPC_ENABLED = false

@Suppress("UNUSED_PARAMETER")
internal object DrillHoldRpc {
    val methods: Map<String, RpcMethod> = emptyMap()
    fun descriptor(method: String): RpcMethodDescriptor? = null
    fun execute(
        request: RpcRequest,
        execution: RpcExecution,
        startedAt: Instant,
        clock: RpcClock,
    ): RpcExecutionResult? = null
}
