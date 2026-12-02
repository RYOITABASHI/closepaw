package ai.closepaw.rpc

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * One durable STOP-ALL firing record. Labels only — never a secret value:
 * [caller] names the authenticated channel class, not the token itself.
 */
@Serializable
data class RpcStopAllJournalEntry(
    /** Device wall clock (ISO-8601 instant) at the firing. */
    val occurredAt: String,
    /** Provenance wire name ([RpcStopAllSource.wire]). */
    val source: String,
    /** Caller label for the channel that fired (e.g. "mcp_token"). */
    val caller: String,
    /** Process identity that fired (e.g. "pid=4242"), so records survive restarts distinctly. */
    val processBoot: String,
    /** Latch state after the firing ("active": STOP-ALL is one-way within a process). */
    val resultingState: String,
)

/**
 * Durable, append-only journal of STOP-ALL firings, in the ledger's file-store
 * style: every append rewrites the snapshot through [RpcLedgerStore], whose
 * file implementation replaces atomically with fsync. A firing itself is a
 * process-lifetime event — the latch vanishes with the process restart that
 * releases STOP-ALL — so this journal is what makes the firing (and its
 * provenance) survive. Calls perform synchronous I/O and belong off the main
 * thread; appends happen at most once per process by construction.
 */
class RpcStopAllJournal(
    private val store: RpcLedgerStore,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    @Serializable
    private data class Snapshot(val entries: List<RpcStopAllJournalEntry> = emptyList())

    init {
        require(maxEntries > 0)
    }

    /** Append one firing. Returns false when the record could not be persisted. */
    @Synchronized
    fun append(entry: RpcStopAllJournalEntry): Boolean = try {
        store.replace(Json.encodeToString(Snapshot((read() + entry).takeLast(maxEntries))))
        true
    } catch (e: Exception) {
        false
    }

    @Synchronized
    fun entries(): List<RpcStopAllJournalEntry> = try {
        read()
    } catch (e: Exception) {
        emptyList()
    }

    private fun read(): List<RpcStopAllJournalEntry> =
        store.read()?.let { Json.decodeFromString<Snapshot>(it).entries } ?: emptyList()

    companion object {
        const val MAX_ENTRIES = 512
    }
}
