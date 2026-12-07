package ai.closepaw.rpc

import java.time.Instant

internal enum class RpcAuthTransitionKind { BLOCKED, RETRY, RECOVERED }

internal data class RpcAuthTransition(
    val kind: RpcAuthTransitionKind,
    val at: Instant,
)

/** The authentication incident stays open across retry attempts until a welcome is accepted. */
internal fun rpcAuthTransitionKind(
    previous: RpcState,
    current: RpcState,
    event: RpcLifecycleEvent,
    lastKind: RpcAuthTransitionKind?,
): RpcAuthTransitionKind? = when {
    previous != current && current == RpcState.AUTH_BLOCKED -> RpcAuthTransitionKind.BLOCKED
    previous != current && current == RpcState.CONNECTING &&
        (previous == RpcState.AUTH_BLOCKED || lastKind == RpcAuthTransitionKind.BLOCKED ||
            lastKind == RpcAuthTransitionKind.RETRY) -> RpcAuthTransitionKind.RETRY
    event == RpcLifecycleEvent.WELCOME && current == RpcState.ACTIVE &&
        (lastKind == RpcAuthTransitionKind.BLOCKED || lastKind == RpcAuthTransitionKind.RETRY) ->
        RpcAuthTransitionKind.RECOVERED
    else -> null
}
