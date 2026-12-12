package ai.closepaw.app

internal sealed interface ShizukuInventory {
    data object Absent : ShizukuInventory
    data class One(val identity: ShizukuServerIdentity.Present) : ShizukuInventory
    data class Multiple(val identities: List<ShizukuServerIdentity.Present>) : ShizukuInventory
    data object Unavailable : ShizukuInventory

    companion object {
        /** Item 5: third token of a row whose server lacks `--nice-name=shizuku_server`. */
        const val UNNAMED_TAG = "u"

        // Buffer the full result. A disappearing or unreadable candidate makes the entire
        // inventory unavailable rather than allowing a partial list to authorize a write.
        // Item 5: servers are enumerated by name AND class identity (cp_server_pids). A named
        // server's argv[0] is shizuku_server; an unnamed one keeps app_process as argv[0] and is
        // counted by its exact ShizukuService argv entry, its row tagged "u" (before item 5 it was
        // invisible: ABSENT, which let a second server start). Any other cmdline (pid recycled
        // between enumeration and inspection) is UNKNOWN as before.
        // The prelude is concatenated, not interpolated, so trimIndent still strips the body.
        val PROBE_COMMAND = "case \"\$(id -u)\" in 0|2000) ;; *) echo UNKNOWN; exit 0;; esac\n" +
            ShizukuHealPlan.COUNT_PRELUDE + "\n" + """
            cp_enum_ok || { echo UNKNOWN; exit 0; }
            pids=§(${ShizukuServerForms.SERVER_PIDS_FN})
            [ -n "§pids" ] || { echo ABSENT; exit 0; }
            rows=
            for pid in §pids; do
              case "§pid" in ''|0|*[!0-9]*) echo UNKNOWN; exit 0;; esac
              stat=§(sed -n 's/^.*) //p' "/proc/§pid/stat" 2>/dev/null)
              argv=§(head -c 8192 "/proc/§pid/cmdline" 2>/dev/null | tr '\000' '\n')
              name=§(printf '%s\n' "§argv" | head -n 1)
              ticks=§(echo "§stat" | awk '{print §20}')
              case "§ticks" in ''|*[!0-9]*) echo UNKNOWN; exit 0;; esac
              case "§stat" in 'Z '*|'X '*) echo UNKNOWN; exit 0;; esac
              if [ "§name" = ${ShizukuServerForms.NICE_NAME} ]; then row="§pid §ticks"
              elif printf '%s\n' "§argv" | grep -qx '${ShizukuServerForms.ENTRY_CLASS.replace(".", "\\.")}'; then
                row="§pid §ticks $UNNAMED_TAG"
              else echo UNKNOWN; exit 0; fi
              if [ -z "§rows" ]; then rows="§row"
              else rows="§rows
            §row"; fi
            done
            [ -n "§rows" ] && printf '%s\n' "§rows" || echo UNKNOWN
        """.trimIndent().replace('§', '$')

        /**
         * Unnamed servers are counted like named ones; the tag never reaches
         * [ShizukuServerIdentity.Present], whose equality stays pid + start ticks.
         */
        fun parse(output: String): ShizukuInventory = parseWithEvidence(output).inventory

        /** [parse] plus the pids whose row carried [UNNAMED_TAG]; empty unless [inventory] is One/Multiple. */
        fun parseWithEvidence(output: String): Evidence {
            val value = output.trim()
            if (value == "ABSENT") return Evidence(Absent, emptyList())
            val unnamed = mutableListOf<Int>()
            val identities = value.lines().map { line ->
                val fields = line.trim().split(Regex("\\s+"))
                val core = if (fields.size == 3 && fields[2] == UNNAMED_TAG) "${fields[0]} ${fields[1]}" else line
                val identity = ShizukuHealPlan.parseServerIdentity(core) as? ShizukuServerIdentity.Present
                    ?: return Evidence(Unavailable, emptyList())
                if (fields.size == 3) unnamed += identity.pid
                identity
            }.sortedBy { it.pid }
            if (identities.distinctBy { it.pid }.size != identities.size) return Evidence(Unavailable, emptyList())
            val inventory = if (identities.size == 1) One(identities.single()) else Multiple(identities)
            return Evidence(inventory, unnamed.sorted())
        }
    }

    /** Item 5: an inventory together with the pids found by class identity only (unnamed). */
    data class Evidence(val inventory: ShizukuInventory, val unnamedPids: List<Int>) {
        /** Compact journal form, e.g. `unnamed=2100`; empty when every server is named. */
        val unnamedText: String get() = if (unnamedPids.isEmpty()) "" else "unnamed=" + unnamedPids.joinToString(",")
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
    /** Structured DUPLICATE adjudication (identities + adjudicating epoch + time); see [duplicate]. */
    val duplicateAdjudication: DuplicateAdjudication? = null,
) {
    /**
     * The adjudication this incident holds, if any. Pre-epoch incidents only carry
     * [duplicateIdentities]; those decode as a legacy adjudication (no epoch, time 0).
     */
    fun duplicate(): DuplicateAdjudication? = duplicateAdjudication
        ?: if (spawn == RecoveryStage.DUPLICATE) DuplicateAdjudication.legacy(duplicateIdentities) else null

    fun withDuplicate(adjudication: DuplicateAdjudication): ShizukuIncident = copy(
        spawn = RecoveryStage.DUPLICATE,
        duplicateIdentities = adjudication.identitiesText.ifEmpty { null },
        duplicateAdjudication = adjudication,
    )

    /** Drops a no-longer-binding adjudication. Only a DUPLICATE spawn stage is reset to PENDING. */
    fun withoutDuplicate(): ShizukuIncident = copy(
        spawn = if (spawn == RecoveryStage.DUPLICATE) RecoveryStage.PENDING else spawn,
        duplicateIdentities = null,
        duplicateAdjudication = null,
    )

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
