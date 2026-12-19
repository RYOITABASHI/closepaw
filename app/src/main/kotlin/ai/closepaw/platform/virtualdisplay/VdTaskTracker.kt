package ai.closepaw.platform.virtualdisplay

/** One in-memory ledger per platform. Restorer observations may arrive outside the launch lock. */
internal class VdTaskTracker(
    private val sessionId: String,
    private val displays: () -> Set<Int>,
    private val read: (Int) -> List<DisplayTask>?,
    private val limit: Int = 64,
) {
    enum class Origin { SHELL, INTENT, CHROME }

    data class Launch(
        val before: Set<Int>,
        val packageName: String,
        val displayId: Int,
        val launchedAtElapsedMs: Long,
        val origin: Origin,
    )

    data class Task(
        val taskId: Int,
        val packageName: String,
        val displayId: Int,
        val sessionId: String,
        val launchedAtElapsedMs: Long,
        val origin: Origin,
        val run: Long = 0,
    )

    private var currentRun = 0L
    private val owned = linkedMapOf<Int, Task>()
    @Volatile var count = 0
        private set

    /** A partial read can revoke ownership but can never establish it. */
    fun snapshot(displayId: Int): Set<Int>? {
        if (displayId <= 0) return null
        val ids = mutableSetOf<Int>()
        for (id in (displays() - displayId) + 0 + displayId) {
            val roots = read(id) ?: return null
            observe(id, roots)
            ids.addAll(roots.map { it.taskId })
        }
        return ids
    }

    @Synchronized
    fun observe(displayId: Int, roots: List<DisplayTask>) {
        if (owned.isEmpty()) return
        val current = roots.associateBy { it.taskId }
        owned.values.removeAll { task ->
            val root = current[task.taskId]
            if (task.displayId != displayId) root != null
            else root == null || root.pinned || root.packageName != task.packageName
        }
        count = owned.size
    }

    @Synchronized
    fun register(launch: Launch, roots: List<DisplayTask>) {
        if (launch.displayId <= 0) return
        // Front first in ATM, newest last in the bounded ledger.
        for (root in roots.asReversed()) {
            val id = root.taskId
            if (id <= 0 || id in launch.before || id in owned || root.pinned ||
                root.packageName != launch.packageName) continue
            owned[id] = Task(id, launch.packageName, launch.displayId, sessionId,
                launch.launchedAtElapsedMs, launch.origin, currentRun)
            if (owned.size > limit) owned.remove(owned.keys.first())
        }
        count = owned.size
    }

    @Synchronized
    fun newest(displayId: Int, pkg: String): Task? =
        owned.values.lastOrNull { it.displayId == displayId && it.packageName == pkg }

    /** Failed/refused entries stay owned for trim and teardown, never for a later run. */
    @Synchronized
    fun finishRun(displayId: Int): List<Int> {
        val ended = currentRun++
        return owned.values.filter { it.displayId == displayId && it.run == ended }.map { it.taskId }
    }

    /** Both bulk triggers close all, processing older duplicates before their keeper. */
    @Synchronized
    fun ids(displayId: Int): List<Int> =
        owned.values.filter { it.displayId == displayId }.map { it.taskId }

    @Synchronized
    fun permits(displayId: Int, id: Int, protected: Set<Int>): Boolean =
        owned[id]?.displayId == displayId && id !in protected

    @Synchronized
    fun forget(id: Int) {
        owned.remove(id)
        count = owned.size
    }

    @Synchronized
    fun clear() {
        owned.clear()
        count = 0
    }
}
