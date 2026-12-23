package ai.closepaw.app

internal enum class ProbeOutcome { SUCCESS, TRANSPORT_SILENCE, UNEXPECTED_RESPONSE, SKIPPED }

internal data class McpProbeSnapshot(
    val generation: Long = 0,
    val lastProbeSuccessAtMs: Long? = null,
    val lastProbeSuccessWallMs: Long? = null,
    val lastOutcomeAtMs: Long? = null,
    val lastOutcomeWallMs: Long? = null,
    val consecutiveProbeFailures: Int = 0,
    val recovering: Boolean = false,
    val failureWindowStartWallMs: Long? = null,
    val lastFailureWallMs: Long? = null,
    val restartCount: Int = 0,
    val lastRestartAt: Long? = null,
    val lastRestartReason: String? = null,
    val acceptExitReason: String? = null,
)

/** One instance per enabled listener, retained across transport restarts. */
internal class McpSocketMonitor {
    enum class Action { OK, WATCH, RESTART, ESCALATE }

    private var consecutive = 0
    private val restarts = ArrayDeque<Long>()

    @Volatile var snapshot = McpProbeSnapshot()
        private set
    private var lowPressureFailures = 0
    private var ticks = 0
    var suspectedWorkerPressure = false
        private set

    fun beginGeneration(generation: Long) {
        consecutive = 0
        lowPressureFailures = 0
        ticks = 0
        suspectedWorkerPressure = false
        snapshot = McpProbeSnapshot(
            generation = generation,
            failureWindowStartWallMs = snapshot.failureWindowStartWallMs,
            lastFailureWallMs = snapshot.lastFailureWallMs,
            restartCount = snapshot.restartCount,
            lastRestartAt = snapshot.lastRestartAt,
            lastRestartReason = snapshot.lastRestartReason,
            acceptExitReason = snapshot.acceptExitReason,
        )
    }

    fun probeDue(): Boolean = ++ticks % 3 == 0 || suspectedWorkerPressure

    fun probe(
        generation: Long,
        outcome: ProbeOutcome,
        elapsedMs: Long,
        wallMs: Long,
        underPressure: Boolean,
    ): Action? {
        if (generation != snapshot.generation || outcome == ProbeOutcome.SKIPPED) return null
        val success = outcome == ProbeOutcome.SUCCESS
        suspectedWorkerPressure = !success && underPressure
        lowPressureFailures = if (success || underPressure) 0 else lowPressureFailures + 1
        val previous = snapshot
        snapshot = previous.copy(
            lastOutcomeAtMs = elapsedMs,
            lastOutcomeWallMs = wallMs,
            lastProbeSuccessAtMs = if (success) elapsedMs else previous.lastProbeSuccessAtMs,
            lastProbeSuccessWallMs = if (success) wallMs else previous.lastProbeSuccessWallMs,
            consecutiveProbeFailures = if (success) 0 else previous.consecutiveProbeFailures + 1,
            failureWindowStartWallMs = if (!success && previous.consecutiveProbeFailures == 0) {
                wallMs
            } else previous.failureWindowStartWallMs,
            lastFailureWallMs = if (success) previous.lastFailureWallMs else wallMs,
        )
        return when {
            success -> Action.OK
            lowPressureFailures < SAMPLES -> Action.WATCH
            else -> restart(elapsedMs, wallMs, "probe")
        }
    }

    fun acceptExit(elapsedMs: Long, wallMs: Long, reason: String): Action =
        restart(elapsedMs, wallMs, "accept_exit", reason)

    fun sample(elapsedMs: Long, closeWait: Int?, inFlight: Int, wallMs: Long = System.currentTimeMillis()): Action {
        if (!underPressure(closeWait, inFlight)) {
            consecutive = 0
            return Action.OK
        }
        if (++consecutive < SAMPLES) return Action.WATCH
        consecutive = 0
        return restart(elapsedMs, wallMs, "pressure")
    }

    private fun restart(elapsedMs: Long, wallMs: Long, reason: String, exit: String? = null): Action {
        snapshot = snapshot.copy(
            recovering = true,
            restartCount = snapshot.restartCount + 1,
            lastRestartAt = wallMs,
            lastRestartReason = reason,
            acceptExitReason = exit ?: snapshot.acceptExitReason,
            failureWindowStartWallMs = if (snapshot.consecutiveProbeFailures == 0) {
                wallMs
            } else snapshot.failureWindowStartWallMs,
            lastFailureWallMs = wallMs,
        )
        while (restarts.isNotEmpty() && elapsedMs - restarts.first() >= WINDOW_MS) {
            restarts.removeFirst()
        }
        restarts.addLast(elapsedMs)
        if (restarts.size < ESCALATE_AFTER) return Action.RESTART
        restarts.clear()
        return Action.ESCALATE
    }

    companion object {
        // Below the incident's 14 half-closes. For raw load allow a full worker
        // lane (4 + 8) and require pressure longer than the 15s idle read timeout.
        const val PERIOD_MS = 10_000L
        private const val CLOSE_WAIT_LIMIT = 8
        private const val IN_FLIGHT_LIMIT = 16
        private const val SAMPLES = 3
        private const val WINDOW_MS = 600_000L
        private const val ESCALATE_AFTER = 3
        private val whitespace = Regex("\\s+")

        fun underPressure(closeWait: Int?, inFlight: Int): Boolean =
            (closeWait ?: 0) >= CLOSE_WAIT_LIMIT || inFlight >= IN_FLIGHT_LIMIT

        fun count(lines: Sequence<String>): Int = lines.count { line ->
            val fields = line.trimStart().split(whitespace, limit = 5)
            fields.getOrNull(3) == "08" && fields[1].endsWith(":2240")
        }
    }
}
