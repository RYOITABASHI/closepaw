package ai.closepaw.app

/**
 * Item 2 (recurrence-prevention bundle, 2026-12-09): ONE detached, guarded recovery sequence —
 * start server → confirm pid stability → re-accept attempt (item 4) → regenerate the app process
 * only if still detached.
 *
 * Diagnosis 2026-12-08: start and regeneration were separate deferred steps, so they were observed
 * apart — a server existed while the app was never regenerated, and the app was regenerated
 * (21:06 / 21:39) while no server existed. Here both halves run inside a single shell process that
 * holds the shared start flock ([ShizukuServerForms.START_LOCK_FILE], fd 8) for its WHOLE life.
 * Every start form (H-1 heal command) and, via [buildLockedSelfRestartCommand], every regeneration
 * takes the same flock, so no other recovery actor can start a server or regenerate the app between
 * the two halves. In-process actors are excluded by the app side (heal gate, restart latch,
 * in-flight marker — see notes/squad-E.md wiring spec).
 *
 * Every phase appends `<attempt> <PHASE> [detail]` to [STATUS_FILE] so the NEXT ClosePaw process
 * (the regeneration kills this one) can reconcile what happened ([parseStatus]).
 */
internal object AtomicRecoveryPlan {
    const val STATUS_FILE = "/data/local/tmp/closepaw-atomic-recovery.status"
    const val DISPATCHED_MARKER = "ATOMIC_RECOVERY_DISPATCHED"
    const val PROCESS_NAME = "closepaw-atomic-recovery"
    const val RESTART_PROCESS_NAME = "closepaw-locked-self-restart"

    /**
     * Must equal ShizukuHealPlan's private START_RECORD / START_RECORD_GRACE_S (asserted by
     * AtomicRecoveryPlanTest against the generated heal command), so this sequence and the H-1
     * heal command share one start-attempt guard.
     */
    const val START_RECORD = "/data/local/tmp/closepaw-shizuku-start.pending"
    const val START_RECORD_GRACE_S = 120

    const val STABILITY_SAMPLES = 3
    const val STABILITY_INTERVAL_S = 2

    /**
     * Upper bound of one sequence's life, for the app side's permit lifetime and status polling:
     * lock wait 10 s + route ≤ 3 s + settle 1 s + samples 3×2 s + re-accept launch ≤ 5 s +
     * verify 10 × (1 s + ≤5 s content call) + authorizations 2×≤5 s + regeneration ~4 s, rounded up.
     */
    const val SEQUENCE_DEADLINE_MS = 120_000L

    private val HEX_ID = Regex("[0-9a-f]{16}")
    private val PACKAGE = Regex("[A-Za-z0-9_.]+")

    /** Phase wire names, in sequence order. */
    object Phase {
        const val LOCK_BUSY = "LOCK_BUSY"
        const val LOCKED = "LOCKED"
        const val SERVER_PRESENT = "SERVER_PRESENT"
        const val ROUTE_GONE = "ROUTE_GONE"
        const val START_GUARDED = "START_GUARDED"
        const val START_DENIED = "START_DENIED"
        const val STARTING = "STARTING"
        const val SAMPLE = "SAMPLE"
        const val DIED = "DIED"
        const val DUPLICATE = "DUPLICATE"
        const val UNSTABLE = "UNSTABLE"
        const val FOREIGN = "FOREIGN"
        const val STABLE = "STABLE"
        const val REACCEPT_REQUESTED = "REACCEPT_REQUESTED"
        const val ACCEPTED = "ACCEPTED"
        const val REACCEPT_TIMEOUT = "REACCEPT_TIMEOUT"
        const val RECREATION_DENIED = "RECREATION_DENIED"
        const val REGENERATING = "REGENERATING"
        const val REGENERATED = "REGENERATED"
        const val ABORT = "ABORT"

        /** Locked plain regeneration only (review D2): zero servers under the lock; nothing done. */
        const val SERVER_ABSENT = "SERVER_ABSENT"
        /** Locked plain regeneration only (review D2): more than one server under the lock; nothing done. */
        const val SERVER_MULTIPLE = "SERVER_MULTIPLE"
        /** Locked plain regeneration only (review D2): the one server is not the expected identity; nothing done. */
        const val IDENTITY_CHANGED = "IDENTITY_CHANGED"
    }

    /** A fresh attempt id: 16 lowercase hex chars (not a secret; it only tags status lines). */
    fun newAttemptId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(16)

    private fun phaseFunction(attemptId: String) =
        "phase() { printf '%s %s\\n' '$attemptId' \"\$*\" >> \"$STATUS_FILE\"; }"

    /**
     * The regeneration body: SelfRestartPlan's force-stop + accessibility rebind, reused verbatim
     * without its leading pre-stop sleep (that sleep only lets the dispatch reply return; callers
     * here place their own wait before the authorization, so authorization → force-stop stays
     * immediate) and without its own authorization (callers authorize and journal the denial).
     */
    fun regenerationBody(packageName: String, component: String, aliases: List<String>): String =
        SelfRestartPlan.restartScript(packageName, component, aliases).removePrefix(PRE_STOP_SLEEP)

    internal const val PRE_STOP_SLEEP = "sleep 2; "

    /**
     * The body of the atomic sequence (run by [buildCommand] in a detached session). Exposed for
     * fixture tests; [stabilityIntervalS] is a test seam only.
     */
    fun script(
        attemptId: String,
        packageName: String,
        component: String,
        aliases: List<String>,
        authority: String,
        startPermitToken: String,
        restartPermitToken: String,
        stabilityIntervalS: Int = STABILITY_INTERVAL_S,
    ): String {
        require(attemptId.matches(HEX_ID))
        require(packageName.matches(PACKAGE))
        require(stabilityIntervalS >= 0)
        val heal = ShizukuHealPlan
        val authorizeStart = HealWatchdogPlan.authorization(authority, HealWatchdogPlan.START_METHOD, startPermitToken)
        val authorizeRestart =
            HealWatchdogPlan.authorization(authority, HealWatchdogPlan.RESTART_METHOD, restartPermitToken)
        val attached = BinderReacceptPlan.shellAttachedCheck(authority)
        return """
            umask 077
            ${phaseFunction(attemptId)}
            {
              ${heal.ACQUIRE_START_LOCK}
              [ "§lk" = 1 ] || { phase ${Phase.LOCK_BUSY}; exit 0; }
              if [ -f "$STATUS_FILE" ]; then mv -f "$STATUS_FILE" "$STATUS_FILE.previous"; fi
              phase ${Phase.LOCKED}
              case "§(id -u)" in 0|2000) ;; *) phase ${Phase.ABORT} uid; exit 0;; esac
            ${ShizukuServerForms.SERVER_PIDS_FUNCTION}
              list() { printf '%s\n' "§1" | grep -E '^[0-9]+§' | tr '\n' ',' | sed 's/,§//'; }
              pids=§(${ShizukuServerForms.SERVER_PIDS_FN})
              [ -z "§pids" ] || { phase ${Phase.SERVER_PRESENT} "§(list "§pids")"; exit 0; }
              ${heal.RESOLVE_INSTALL_FRAGMENT}
              [ -n "§lib" ] || { phase ${Phase.ROUTE_GONE}; exit 0; }
              read -r now idle < /proc/uptime
              now=§{now%%.*}
              boot=§(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
              case "§now" in ''|*[!0-9]*) phase ${Phase.ABORT} uptime; exit 0;; esac
              [ -n "§boot" ] || { phase ${Phase.ABORT} boot_id; exit 0; }
              if [ -f $START_RECORD ]; then
                read -r old_boot old_at < $START_RECORD || { phase ${Phase.ABORT} start_record; exit 0; }
                case "§old_at" in ''|*[!0-9]*) phase ${Phase.ABORT} start_record; exit 0;; esac
                if [ "§old_boot" = "§boot" ] && [ "§((now-old_at))" -lt $START_RECORD_GRACE_S ]; then
                  phase ${Phase.START_GUARDED}
                  exit 0
                fi
              fi
              printf '%s %s\n' "§boot" "§now" > "$START_RECORD.tmp" &&
                mv -f "$START_RECORD.tmp" "$START_RECORD" || { phase ${Phase.ABORT} start_record; exit 0; }
              for artifact in "${heal.START_STATUS_FILE}" "${heal.START_EVIDENCE_FILE}"; do
                if [ -f "§artifact" ]; then
                  cp -p "§artifact" "§artifact.previous" || { phase ${Phase.ABORT} artifact; exit 0; }
                fi
              done
              pids=§(${ShizukuServerForms.SERVER_PIDS_FN})
              if [ -n "§pids" ]; then
                rm -f "$START_RECORD"
                phase ${Phase.SERVER_PRESENT} "§(list "§pids")"
                exit 0
              fi
              t0=§(date '+%m-%d %H:%M:%S.000')
              $authorizeStart ||
                { rm -f "$START_RECORD"; phase ${Phase.START_DENIED}; exit 0; }
              attempt=$attemptId
              phase ${Phase.STARTING}
              ${heal.EXTRACTED_START_COMMAND}
              sleep 1
              first=; k=0
              while [ "§k" -lt $STABILITY_SAMPLES ]; do
                [ "§k" = 0 ] || sleep $stabilityIntervalS
                k=§((k+1))
                pids=§(${ShizukuServerForms.SERVER_PIDS_FN})
                n=§(printf '%s\n' "§pids" | grep -c '^[0-9]')
                if [ "§n" = 0 ]; then
                  if logcat -b crash -d -T "§t0" 2>/dev/null | grep -qE '${ShizukuHealPlan.TERMINAL_LINK_SIGNATURE}'; then
                    phase ${Phase.DIED} terminal "§cp"
                  else
                    phase ${Phase.DIED}
                  fi
                  exit 0
                fi
                [ "§n" = 1 ] || { phase ${Phase.DUPLICATE} "§(list "§pids")"; exit 0; }
                ticks=§(sed -n 's/^.*) //p' "/proc/§pids/stat" 2>/dev/null | awk '{print §20}')
                case "§ticks" in ''|*[!0-9]*) phase ${Phase.UNSTABLE} unreadable "§pids"; exit 0;; esac
                seen="§pids:§ticks"
                phase ${Phase.SAMPLE} "§k" "§seen"
                if [ -z "§first" ]; then first=§seen
                elif [ "§seen" != "§first" ]; then phase ${Phase.UNSTABLE} "§first" "§seen"; exit 0
                fi
              done
              if ! read -r seen_attempt seen_pid < "${heal.START_STATUS_FILE}" ||
                [ "§seen_attempt" != "§attempt" ] || [ "§seen_pid" != "§{first%%:*}" ]; then
                phase ${Phase.FOREIGN} "§first"
                exit 0
              fi
              rm -f "$START_RECORD"
              phase ${Phase.STABLE} "§first"
              phase ${Phase.REACCEPT_REQUESTED} "§first"
              ${BinderReacceptPlan.launchCommand(packageName)}
              v=0
              while [ "§v" -lt ${BinderReacceptPlan.SHELL_VERIFY_POLLS} ]; do
                sleep 1
                v=§((v+1))
                if $attached; then phase ${Phase.ACCEPTED} "§first"; exit 0; fi
              done
              phase ${Phase.REACCEPT_TIMEOUT} "§first"
              pids=§(${ShizukuServerForms.SERVER_PIDS_FN})
              ticks=§(sed -n 's/^.*) //p' "/proc/§pids/stat" 2>/dev/null | awk '{print §20}')
              [ "§pids:§ticks" = "§first" ] || { phase ${Phase.UNSTABLE} "§first" "§pids:§ticks"; exit 0; }
              $authorizeRestart ||
                { phase ${Phase.RECREATION_DENIED} "§first"; exit 0; }
              phase ${Phase.REGENERATING} "§first"
              ${regenerationBody(packageName, component, aliases)}
              phase ${Phase.REGENERATED} "§first"
            } 8>>${ShizukuServerForms.START_LOCK_FILE}
        """.trimIndent().replace('§', '$')
    }

    /**
     * The dispatch: double fork + nohup + setsid (as [SelfRestartPlan.buildCommand], which survived
     * every early-close trial), then reply after `sleep 1`. The reply only means "dispatched"; the
     * outcome is read from [STATUS_FILE].
     */
    fun buildCommand(
        attemptId: String,
        packageName: String,
        component: String,
        aliases: List<String>,
        authority: String,
        startPermitToken: String,
        restartPermitToken: String,
    ): String {
        val script = script(
            attemptId, packageName, component, aliases, authority, startPermitToken, restartPermitToken,
        )
        return detached(script, PROCESS_NAME)
    }

    /**
     * The plain live-server regeneration (H-3 / probe-blind path) wrapped in the same start flock,
     * so a regeneration can never interleave with any start. Lock busy ⇒ nothing is done
     * ([Phase.LOCK_BUSY]); ClosePaw's existing "not executed" path then applies. The pre-stop
     * wait happens before the authorization, so authorization → force-stop stays immediate.
     *
     * Review D2: after the wait and before the authorization, the servers are re-counted under the
     * lock with `cp_server_pids`. Unless exactly one exists — and, when [expectedIdentity] is given
     * (live-server path), its `pid:startTicks` equals it — the script writes [Phase.SERVER_ABSENT],
     * [Phase.SERVER_MULTIPLE] or [Phase.IDENTITY_CHANGED] and exits without authorizing or
     * regenerating (no regeneration without a server: the 12-08 21:06 / 21:39 shape).
     */
    fun buildLockedSelfRestartCommand(
        attemptId: String,
        packageName: String,
        component: String,
        aliases: List<String>,
        authority: String,
        permitToken: String,
        expectedIdentity: ShizukuServerIdentity.Present? = null,
    ): String = detached(
        lockedSelfRestartScript(attemptId, packageName, component, aliases, authority, permitToken, expectedIdentity),
        RESTART_PROCESS_NAME,
    )

    fun lockedSelfRestartScript(
        attemptId: String,
        packageName: String,
        component: String,
        aliases: List<String>,
        authority: String,
        permitToken: String,
        expectedIdentity: ShizukuServerIdentity.Present? = null,
    ): String {
        require(attemptId.matches(HEX_ID))
        val authorize = HealWatchdogPlan.authorization(authority, HealWatchdogPlan.RESTART_METHOD, permitToken)
        val identityCheck = expectedIdentity?.let { expected ->
            require(expected.pid > 0 && expected.startTicks >= 0)
            val key = "${expected.pid}:${expected.startTicks}"
            """
              ticks=§(sed -n 's/^.*) //p' "/proc/§pids/stat" 2>/dev/null | awk '{print §20}')
              [ "§pids:§ticks" = "$key" ] || { phase ${Phase.IDENTITY_CHANGED} "$key" "§pids:§ticks"; exit 0; }
            """.trimIndent()
        }.orEmpty()
        return """
            umask 077
            ${phaseFunction(attemptId)}
            {
              ${ShizukuHealPlan.ACQUIRE_START_LOCK}
              [ "§lk" = 1 ] || { phase ${Phase.LOCK_BUSY}; exit 0; }
              phase ${Phase.LOCKED}
              ${PRE_STOP_SLEEP.trim()}
            ${ShizukuServerForms.SERVER_PIDS_FUNCTION}
              pids=§(${ShizukuServerForms.SERVER_PIDS_FN})
              n=§(printf '%s\n' "§pids" | grep -c '^[0-9]')
              if [ "§n" = 0 ]; then phase ${Phase.SERVER_ABSENT}; exit 0; fi
              if [ "§n" != 1 ]; then
                phase ${Phase.SERVER_MULTIPLE} "§(printf '%s\n' "§pids" | grep -E '^[0-9]+§' | tr '\n' ',' | sed 's/,§//')"
                exit 0
              fi
            $identityCheck
              $authorize || { phase ${Phase.RECREATION_DENIED}; exit 0; }
              phase ${Phase.REGENERATING}
              ${regenerationBody(packageName, component, aliases)}
              phase ${Phase.REGENERATED}
            } 8>>${ShizukuServerForms.START_LOCK_FILE}
        """.trimIndent().replace('§', '$')
    }

    private fun detached(script: String, name: String): String =
        "( nohup setsid sh -c ${SelfRestartPlan.shellQuote(script)} $name </dev/null >/dev/null 2>&1 & ) ; " +
            "sleep 1; echo $DISPATCHED_MARKER"

    /** Read-only: both the current and the previous status file (the parser filters by attempt). */
    const val STATUS_READ_COMMAND: String =
        "cat \"$STATUS_FILE.previous\" \"$STATUS_FILE\" 2>/dev/null | tail -n 128"

    /** One parsed status line of one attempt. */
    data class PhaseLine(val phase: String, val detail: List<String>)

    fun phases(status: String, attemptId: String): List<PhaseLine> =
        status.lineSequence().map { it.trim().split(Regex("\\s+")) }
            .filter { it.size >= 2 && it[0] == attemptId }
            .map { PhaseLine(it[1], it.drop(2)) }
            .toList()

    /** The server identity this attempt confirmed stable, if it got that far. */
    fun stableIdentity(status: String, attemptId: String): ShizukuServerIdentity.Present? =
        phases(status, attemptId).firstOrNull { it.phase == Phase.STABLE }?.detail?.firstOrNull()?.let(::identity)

    fun parseStatus(status: String, attemptId: String): AtomicRecoveryOutcome {
        val lines = phases(status, attemptId)
        val last = lines.lastOrNull() ?: return AtomicRecoveryOutcome.NotFound
        val stable = stableIdentity(status, attemptId)
        val detail = last.detail
        return when (last.phase) {
            Phase.LOCK_BUSY -> AtomicRecoveryOutcome.LockBusy
            Phase.SERVER_PRESENT -> AtomicRecoveryOutcome.ServerPresent(pidList(detail.firstOrNull()))
            Phase.ROUTE_GONE -> AtomicRecoveryOutcome.RouteGone
            Phase.START_GUARDED -> AtomicRecoveryOutcome.StartGuarded
            Phase.START_DENIED -> AtomicRecoveryOutcome.StartDenied
            Phase.DIED -> AtomicRecoveryOutcome.Died(
                terminalInstallKey = detail.takeIf { it.firstOrNull() == "terminal" }?.getOrNull(1)
                    ?.takeIf { it.startsWith("/data/app/") },
                terminal = detail.firstOrNull() == "terminal",
            )
            Phase.DUPLICATE -> AtomicRecoveryOutcome.Duplicate(pidList(detail.firstOrNull()))
            Phase.UNSTABLE -> AtomicRecoveryOutcome.Unstable(detail.joinToString(" "))
            Phase.FOREIGN -> AtomicRecoveryOutcome.Foreign(detail.firstOrNull()?.let(::identity))
            Phase.ACCEPTED -> stable?.let { AtomicRecoveryOutcome.Accepted(it) } ?: AtomicRecoveryOutcome.Malformed
            Phase.RECREATION_DENIED -> AtomicRecoveryOutcome.RecreationDenied(stable)
            Phase.REGENERATING -> AtomicRecoveryOutcome.Regenerating(stable)
            Phase.REGENERATED -> AtomicRecoveryOutcome.Regenerated(stable)
            Phase.ABORT -> AtomicRecoveryOutcome.Aborted(detail.joinToString(" "))
            Phase.SERVER_ABSENT -> AtomicRecoveryOutcome.ServerAbsent
            Phase.SERVER_MULTIPLE -> AtomicRecoveryOutcome.ServerMultiple(pidList(detail.firstOrNull()))
            Phase.IDENTITY_CHANGED -> AtomicRecoveryOutcome.IdentityChanged(
                expected = detail.getOrNull(0)?.let(::identity),
                observed = detail.getOrNull(1)?.let(::identity),
            )
            Phase.LOCKED, Phase.STARTING, Phase.SAMPLE, Phase.STABLE, Phase.REACCEPT_REQUESTED,
            Phase.REACCEPT_TIMEOUT -> AtomicRecoveryOutcome.InProgress(last.phase, stable)
            else -> AtomicRecoveryOutcome.Malformed
        }
    }

    private fun identity(value: String): ShizukuServerIdentity.Present? {
        val parts = value.split(':')
        if (parts.size != 2) return null
        val pid = parts[0].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val ticks = parts[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return ShizukuServerIdentity.Present(pid, ticks)
    }

    private fun pidList(value: String?): List<Int> =
        value.orEmpty().split(',').mapNotNull { it.toIntOrNull()?.takeIf { pid -> pid > 0 } }

    /**
     * Next-process reconciliation of an attempt this (or a previous) process dispatched.
     * [processChanged] = the recorded dispatching process id differs from the current one.
     */
    fun reconcile(outcome: AtomicRecoveryOutcome, processChanged: Boolean): AtomicRecoveryReconciliation =
        when (outcome) {
            is AtomicRecoveryOutcome.Regenerated, is AtomicRecoveryOutcome.Regenerating ->
                if (processChanged) AtomicRecoveryReconciliation.RECREATION_VERIFIED
                else AtomicRecoveryReconciliation.RECREATION_UNRESOLVED
            is AtomicRecoveryOutcome.Accepted -> AtomicRecoveryReconciliation.REACCEPTED
            is AtomicRecoveryOutcome.RecreationDenied -> AtomicRecoveryReconciliation.SERVER_ONLY
            is AtomicRecoveryOutcome.InProgress ->
                if (outcome.stableIdentity != null) AtomicRecoveryReconciliation.SERVER_ONLY
                else AtomicRecoveryReconciliation.START_UNRESOLVED
            AtomicRecoveryOutcome.LockBusy, is AtomicRecoveryOutcome.ServerPresent,
            AtomicRecoveryOutcome.StartGuarded, AtomicRecoveryOutcome.StartDenied,
            AtomicRecoveryOutcome.RouteGone, AtomicRecoveryOutcome.ServerAbsent,
            is AtomicRecoveryOutcome.ServerMultiple, is AtomicRecoveryOutcome.IdentityChanged ->
                AtomicRecoveryReconciliation.NOTHING_STARTED
            is AtomicRecoveryOutcome.Died, is AtomicRecoveryOutcome.Duplicate, is AtomicRecoveryOutcome.Unstable,
            is AtomicRecoveryOutcome.Foreign, is AtomicRecoveryOutcome.Aborted, AtomicRecoveryOutcome.Malformed,
            AtomicRecoveryOutcome.NotFound -> AtomicRecoveryReconciliation.START_UNRESOLVED
        }
}

/** What one atomic recovery attempt reached, from its status lines. */
internal sealed interface AtomicRecoveryOutcome {
    /** No line carries the attempt id (not yet started, or the files were rotated away). */
    data object NotFound : AtomicRecoveryOutcome
    /** Another start/regeneration held the flock for the whole wait; nothing was done. */
    data object LockBusy : AtomicRecoveryOutcome
    /** A server already existed under the lock (named or by class identity); nothing was done. */
    data class ServerPresent(val pids: List<Int>) : AtomicRecoveryOutcome
    data object RouteGone : AtomicRecoveryOutcome
    /** The shared start record says a start happened < grace ago on this boot. */
    data object StartGuarded : AtomicRecoveryOutcome
    data object StartDenied : AtomicRecoveryOutcome
    data class Died(val terminalInstallKey: String?, override val terminal: Boolean) : AtomicRecoveryOutcome
    data class Duplicate(val pids: List<Int>) : AtomicRecoveryOutcome
    /** pid:startTicks changed (or was unreadable) between samples. No regeneration happened. */
    data class Unstable(val detail: String) : AtomicRecoveryOutcome
    /** One stable server, but not the one this attempt launched. No regeneration happened. */
    data class Foreign(val identity: ShizukuServerIdentity.Present?) : AtomicRecoveryOutcome
    /** Item 4 succeeded: the live process received the binder; no regeneration. */
    data class Accepted(val identity: ShizukuServerIdentity.Present) : AtomicRecoveryOutcome
    data class RecreationDenied(val stableIdentity: ShizukuServerIdentity.Present?) : AtomicRecoveryOutcome
    /** Regeneration began (force-stop issued or about to be); the dispatching process is expected dead. */
    data class Regenerating(val stableIdentity: ShizukuServerIdentity.Present?) : AtomicRecoveryOutcome
    data class Regenerated(val stableIdentity: ShizukuServerIdentity.Present?) : AtomicRecoveryOutcome
    data class Aborted(val detail: String) : AtomicRecoveryOutcome
    /** Last line is a non-terminal phase: still running, or its shell died mid-way. */
    data class InProgress(val phase: String, val stableIdentity: ShizukuServerIdentity.Present?) : AtomicRecoveryOutcome
    data object Malformed : AtomicRecoveryOutcome
    /** Locked plain regeneration (D2): no server under the lock; nothing authorized or regenerated. */
    data object ServerAbsent : AtomicRecoveryOutcome
    /** Locked plain regeneration (D2): 2+ servers under the lock; nothing authorized or regenerated. */
    data class ServerMultiple(val pids: List<Int>) : AtomicRecoveryOutcome
    /**
     * Locked plain regeneration (D2): the single server is not [expected] ([observed] is null when its
     * start ticks were unreadable, e.g. it died during the check); nothing authorized or regenerated.
     */
    data class IdentityChanged(
        val expected: ShizukuServerIdentity.Present?,
        val observed: ShizukuServerIdentity.Present?,
    ) : AtomicRecoveryOutcome

    /** True once the sequence wrote a terminal phase (nothing more will be appended). */
    val terminal: Boolean get() = this !is InProgress && this !is NotFound && this !is Regenerating
}

internal enum class AtomicRecoveryReconciliation {
    /** Process changed after REGENERATING: incident recreation VERIFIED, spawn VERIFIED. */
    RECREATION_VERIFIED,
    /** REGENERATING seen but this is still the dispatching process: recreation UNRESOLVED. */
    RECREATION_UNRESOLVED,
    /** Binder re-accepted without regeneration: spawn VERIFIED, rebind VERIFIED, recreation untouched. */
    REACCEPTED,
    /** A stable server was started, no regeneration: spawn VERIFIED; live-server path takes over. */
    SERVER_ONLY,
    /** Nothing was written to the device: spawn back to UNRESOLVED (budget untouched). */
    NOTHING_STARTED,
    /** Start outcome unknown or failed: spawn UNRESOLVED; next pass re-inventories. */
    START_UNRESOLVED,
}
