package ai.closepaw.platform.virtualdisplay

import android.util.Log
import kotlinx.coroutines.delay

/** Called on IO under the task-move lock and a running lease or exclusive teardown. */
internal class VdTaskCleanup(
    private val tracker: VdTaskTracker,
    private val protectedIds: (Int) -> Set<Int>?,
    private val remove: suspend (Int) -> Boolean,
    private val refuse: (Int) -> Unit = { Log.w("VdTaskCleanup", "Refused taskId=$it") },
) {
    data class Result(val removed: Int = 0, val failed: Int = 0, val refused: Int = 0)

    companion object {
        @Volatile var last = Result()
            private set
    }

    suspend fun closeRun(displayId: Int, keepTasks: Boolean): Result? {
        if (keepTasks) return null
        val ids = tracker.finishRun(displayId)
        return if (ids.isEmpty()) null else close(displayId, ids)
    }

    suspend fun close(displayId: Int, requested: List<Int> = tracker.ids(displayId)): Result {
        // Empty teardown after run cleanup must not erase its status.
        if (requested.isEmpty()) return Result()
        var refused = 0
        var failed = 0
        val pending = mutableSetOf<Int>()
        for (id in requested.distinct()) {
            if (!tracker.permits(displayId, id, emptySet())) {
                refuse(id)
                refused++
                continue
            }
            val protected = protectedIds(displayId)
            if (protected == null || tracker.snapshot(displayId) == null) {
                failed++
            } else if (!tracker.permits(displayId, id, protected)) {
                refuse(id)
                refused++
            } else if (remove(id)) pending.add(id) else failed++
        }

        val sent = pending.size
        for (attempt in 1..4) {
            if (pending.isEmpty()) break
            delay(250)
            val remaining = tracker.snapshot(displayId) ?: continue
            pending.retainAll(remaining)
        }
        return Result(sent - pending.size, failed + pending.size, refused).also { last = it }
    }
}
