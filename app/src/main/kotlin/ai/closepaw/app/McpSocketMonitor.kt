package ai.closepaw.app

/** One instance per enabled listener, retained across transport restarts. */
internal class McpSocketMonitor {
    enum class Action { OK, WATCH, RESTART, ESCALATE }

    private var consecutive = 0
    private val restarts = ArrayDeque<Long>()

    fun sample(elapsedMs: Long, closeWait: Int?, inFlight: Int): Action {
        if ((closeWait ?: 0) < CLOSE_WAIT_LIMIT && inFlight < IN_FLIGHT_LIMIT) {
            consecutive = 0
            return Action.OK
        }
        if (++consecutive < SAMPLES) return Action.WATCH
        consecutive = 0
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

        fun count(lines: Sequence<String>): Int = lines.count { line ->
            val fields = line.trimStart().split(whitespace, limit = 5)
            fields.getOrNull(3) == "08" && fields[1].endsWith(":2240")
        }
    }
}
