package ai.closepaw.adb

import ai.closepaw.util.EventJournal
import android.content.Context
import android.os.SystemClock
import java.io.File
import kotlinx.coroutines.Job
import org.json.JSONObject

internal const val LOCAL_ADB_DRILL_ENABLED = true

/** Mutated under the owning channel's mutex. Only the reconnect predicate is read unlocked. */
internal class LocalAdbHold(
    context: Context,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    class Trial(val armedAt: Long, val windowManifestId: String? = null) {
        @Volatile var droppedAt: Long? = null
            private set
        val expiresAt: Long? get() = if (windowManifestId == null) droppedAt?.plus(HOLD_MS) else null
        var releaseJob: Job? = null

        fun markDropped(at: Long) {
            check(droppedAt == null)
            droppedAt = at
        }
    }

    private val journal = EventJournal { File(context.filesDir, "drill-local-adb-hold.jsonl") }
    @Volatile var current: Trial? = null
        private set

    fun blocksReconnect(): Boolean {
        val trial = current ?: return false
        return trial.expiresAt?.let { now() < it } ?: true
    }

    fun begin(armedAt: Long, windowManifestId: String? = null): Trial {
        check(current == null)
        return Trial(armedAt, windowManifestId).also { current = it }
    }

    fun clear(trial: Trial): Boolean {
        if (current !== trial) return false
        current = null
        return true
    }

    fun record(event: String, trial: Trial, at: Long, reason: String? = null) {
        journal.append(JSONObject().apply {
            put("event", event)
            put("elapsed_ms", at)
            put("armed_elapsed_ms", trial.armedAt)
            trial.droppedAt?.let { put("dropped_elapsed_ms", it) }
            trial.expiresAt?.let { put("expires_elapsed_ms", it) }
            reason?.let { put("reason", it) }
        })
    }

    private companion object {
        const val HOLD_MS = 300_000L
    }
}
