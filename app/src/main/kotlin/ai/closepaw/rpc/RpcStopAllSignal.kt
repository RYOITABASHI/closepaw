package ai.closepaw.rpc

import ai.closepaw.app.McpMaintenance
import java.time.Instant
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Where a STOP-ALL firing came from. [wire] is the stable audit/event spelling. */
enum class RpcStopAllSource(val wire: String, val defaultCaller: String) {
    OVERLAY("overlay", "local_user"),
    MCP_OP("mcp_op", "mcp_token"),
    RPC_METHOD("rpc_method", "rpc_receiver"),
    DEBUG_BROADCAST("debug_broadcast", "shell_debug"),
}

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

    /** Provenance of the firing that raised the latch; null until raised, never changes after. */
    @Volatile
    var raisedSource: RpcStopAllSource? = null
        private set

    /** True when the durable journal could not record the firing (no journal, or its write failed). */
    @Volatile
    var journalFailed: Boolean = false
        private set

    @Volatile
    private var journal: RpcStopAllJournal? = null

    @Volatile
    private var processBoot: String = "unknown"

    /**
     * Install the durable STOP-ALL journal (installed by RpcResidency at process
     * start, before any evaluation that can raise the latch). First install
     * wins: the journal is a single-writer append log over one store.
     */
    @Synchronized
    fun installJournal(journal: RpcStopAllJournal, processBoot: String) {
        if (this.journal != null) return
        this.journal = journal
        this.processBoot = processBoot
    }

    /**
     * Raise STOP-ALL. Called from the same place the app raises STOP-ALL
     * (AgentService.requestStopAll), alongside the maintenance heal disarm.
     * The firing is journaled durably (with its provenance) inside the same
     * monitor, before the transition becomes visible, so the record survives
     * the process restart that later releases the latch.
     */
    fun raise(source: RpcStopAllSource = RpcStopAllSource.OVERLAY) {
        val entry: RpcStopAllJournalEntry
        synchronized(this) {
            if (raised) return
            raised = true
            raisedSource = source
            entry = RpcStopAllJournalEntry(
                occurredAt = Instant.now().toString(),
                source = source.wire,
                caller = source.defaultCaller,
                processBoot = processBoot,
                resultingState = "active",
            )
        }
        // The journal write and the transition run under the state's monitor —
        // the same monitor the write gate snapshots under — so a gate decision
        // can never observe the transition without the firing's record decided.
        synchronized(state) {
            journalFailed = journal?.append(entry) != true
            state.transition(true)
        }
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
