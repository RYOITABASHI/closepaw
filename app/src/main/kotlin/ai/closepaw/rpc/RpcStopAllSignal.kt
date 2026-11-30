package ai.closepaw.rpc

import ai.closepaw.app.McpMaintenance
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * The single authoritative STOP-ALL state for the RPC channel (integration).
 *
 * One [RpcStopAllState] instance is shared by:
 *  - squad B's write gate, whose check-to-commit atomicity relies on every
 *    STOP-ALL transition and every gate snapshot running under this state's
 *    monitor (transitions must go through [raise] / [evaluateFromApp], which
 *    call [RpcStopAllState.transition] on this instance), and
 *  - squad A's connection manager, which consumes [transportStopped].
 *
 * Semantics mirror the app's existing latches: STOP-ALL is a one-way,
 * process-lifetime latch (the adb-wifi heal disarm in McpMaintenance behaves
 * the same way). Once [raise] has run, the state never returns to false
 * within the process. Before any determination the state is null (unknown):
 * the write gate denies writes with SAFETY_STATE_UNKNOWN and the transport
 * treats unknown as stopped — both fail closed (design 7.3: an unknown
 * device state is never guessed to be "clear").
 */
object RpcStopAllSignal {
    val state = RpcStopAllState(null)

    private val transitionsFlow = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)
    val transitions: SharedFlow<Boolean> = transitionsFlow.asSharedFlow()

    @Volatile
    private var raised = false

    /**
     * Raise STOP-ALL. Called from the same place the app raises STOP-ALL
     * (AgentService.requestStopAll), alongside the maintenance heal disarm.
     */
    fun raise() {
        synchronized(this) {
            if (raised) return
            raised = true
        }
        state.transition(true)
        transitionsFlow.tryEmit(true)
    }

    fun isRaised(): Boolean = raised

    /** Transport view (squad A): unknown counts as stopped, fail-closed. */
    fun transportStopped(): Boolean = state.withSnapshot { it.active } != false

    /**
     * Fold the app-side latch (McpMaintenance's adb-wifi heal disarm, set by
     * the same requestStopAll path) into the unified state. An absent
     * maintenance instance leaves the state untouched: absence is unknown,
     * never "clear". Runs before RpcResidency's endpoint early-return so the
     * state is evaluated even when the endpoint does not change.
     */
    fun evaluateFromApp() {
        if (raised) return
        val stopped = McpMaintenance.active?.automaticHealingStopped ?: return
        if (stopped) raise() else state.transition(false)
    }
}
