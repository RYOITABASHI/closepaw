package ai.closepaw.app

internal sealed interface ShizukuInventory {
    data object Absent : ShizukuInventory
    data class One(val identity: ShizukuServerIdentity.Present) : ShizukuInventory
    data class Multiple(val identities: List<ShizukuServerIdentity.Present>) : ShizukuInventory
    data object Unavailable : ShizukuInventory

    companion object {
        // Buffer the full result. A disappearing or unreadable candidate makes the entire
        // inventory unavailable rather than allowing a partial list to authorize a write.
        val PROBE_COMMAND = """
            case "§(id -u)" in 0|2000) ;; *) echo UNKNOWN; exit 0;; esac
            pids=§(pidof shizuku_server 2>/dev/null)
            case "§?:§pids" in
              1:) echo ABSENT; exit 0;;
              0:*) ;;
              *) echo UNKNOWN; exit 0;;
            esac
            rows=
            for pid in §pids; do
              case "§pid" in ''|0|*[!0-9]*) echo UNKNOWN; exit 0;; esac
              stat=§(sed -n 's/^.*) //p' "/proc/§pid/stat" 2>/dev/null)
              name=§(tr '\000' '\n' < "/proc/§pid/cmdline" 2>/dev/null | head -n 1)
              ticks=§(echo "§stat" | awk '{print §20}')
              case "§ticks" in ''|*[!0-9]*) echo UNKNOWN; exit 0;; esac
              [ "§name" = shizuku_server ] || { echo UNKNOWN; exit 0; }
              case "§stat" in 'Z '*|'X '*) echo UNKNOWN; exit 0;; esac
              if [ -z "§rows" ]; then rows="§pid §ticks"
              else rows="§rows
            §pid §ticks"; fi
            done
            [ -n "§rows" ] && printf '%s\n' "§rows" || echo UNKNOWN
        """.trimIndent().replace('§', '$')

        fun parse(output: String): ShizukuInventory {
            val value = output.trim()
            if (value == "ABSENT") return Absent
            val identities = value.lines().map {
                ShizukuHealPlan.parseServerIdentity(it) as? ShizukuServerIdentity.Present
                    ?: return Unavailable
            }.sortedBy { it.pid }
            if (identities.distinctBy { it.pid }.size != identities.size) return Unavailable
            return if (identities.size == 1) One(identities.single()) else Multiple(identities)
        }
    }
}

/** Only automatic, detached-binder checks may inspect a live server during a busy session. */
internal fun mayInspectBusyServer(
    refusal: CoordinatorRefusal?,
    automatic: Boolean,
    binderUnavailable: Boolean,
): Boolean = refusal == CoordinatorRefusal.BUSY && automatic && binderUnavailable

internal enum class RecoveryStage {
    PENDING, DEFERRED, DISPATCHED, VERIFIED, UNRESOLVED, DUPLICATE
}

internal object LiveServerRebindTiming {
    const val CONFIRMED_REPLACEMENT_MS = 60_000L
    // Keep the conservative observation window aligned with the repeat-dispatch floor.
    const val REBIND_SPACING_MS = SelfRestartPlan.MIN_INTERVAL_MS

    fun canAccelerate(replacementVerified: Boolean, binderUnavailable: Boolean, attempts: Int): Boolean =
        replacementVerified && binderUnavailable && attempts == 0

    /** In-memory evidence. The durable incident retains the conservative deadline. */
    class Replacement(
        val identity: ShizukuServerIdentity.Present,
        observedAtElapsedMs: Long,
    ) {
        val deadlineElapsedMs = observedAtElapsedMs + CONFIRMED_REPLACEMENT_MS

        fun due(identity: ShizukuServerIdentity.Present, nowElapsedMs: Long, binderUnavailable: Boolean): Boolean =
            this.identity == identity && binderUnavailable && nowElapsedMs >= deadlineElapsedMs
    }
}

internal data class ShizukuIncident(
    val openedAtMs: Long,
    val spawn: RecoveryStage = RecoveryStage.PENDING,
    val rebind: RecoveryStage = RecoveryStage.PENDING,
    val recreation: RecoveryStage = RecoveryStage.PENDING,
    val readiness: RecoveryStage = RecoveryStage.PENDING,
    val observedIdentity: String? = null,
    val duplicateIdentities: String? = null,
    val nextStartAtMs: Long = 0,
    val nextRebindAtMs: Long = 0,
    val nextRestartAtMs: Long = 0,
) {
    fun restartDue(nowMs: Long): Boolean =
        recreation != RecoveryStage.DISPATCHED && recreation != RecoveryStage.VERIFIED &&
            nowMs >= nextRestartAtMs

    fun nextDeadline(nowMs: Long): Long? =
        listOf(nextStartAtMs, nextRebindAtMs, nextRestartAtMs).filter { it > nowMs }.minOrNull()
}

internal fun recoveryDeadline(
    history: List<Long>,
    nowMs: Long,
    spacingMs: Long,
    limit: Int,
    windowMs: Long,
): Long {
    val recent = history.filter { nowMs - it < windowMs }.sortedDescending()
    val spacingEnd = recent.firstOrNull()?.plus(spacingMs) ?: nowMs
    val budgetEnd = recent.getOrNull(limit - 1)?.plus(windowMs) ?: nowMs
    return maxOf(spacingEnd, budgetEnd, nowMs)
}

/** Sampled on recovery passes and cleared when a binder or inventory becomes visible. */
internal class ProbeBlindRebindWindow {
    private var sinceElapsedMs: Long? = null

    @Synchronized
    fun observe(
        nowElapsedMs: Long,
        binderUnavailable: Boolean,
        probeSucceeded: Boolean = false,
        refusal: CoordinatorRefusal? = null,
    ): Boolean {
        if (!binderUnavailable || probeSucceeded || refusal != null) {
            reset()
            return false
        }
        val since = sinceElapsedMs ?: nowElapsedMs.also { sinceElapsedMs = it }
        return nowElapsedMs - since >= 120_000L
    }

    @Synchronized
    fun reset() {
        sinceElapsedMs = null
    }
}
