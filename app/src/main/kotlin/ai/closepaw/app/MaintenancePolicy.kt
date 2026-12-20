package ai.closepaw.app

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal enum class AccessibilityRecoveryPlan {
    NO_OP, APPEND, TOGGLE_REBIND;

    companion object {
        // The setting may be missing even while an old binding is still alive.
        fun decide(settingContainsAgent: Boolean, bound: Boolean): AccessibilityRecoveryPlan = when {
            !settingContainsAgent -> APPEND
            bound -> NO_OP
            else -> TOGGLE_REBIND
        }
    }
}

internal enum class MaintenanceScanGate {
    CLAIM, SKIP, JOIN;

    companion object {
        private const val SCAN_INTERVAL_MS = 60_000L

        fun decide(nowMs: Long, lastScanMs: Long?, inFlight: Boolean): MaintenanceScanGate = when {
            inFlight -> JOIN
            lastScanMs != null && nowMs - lastScanMs < SCAN_INTERVAL_MS -> SKIP
            else -> CLAIM
        }
    }
}

internal object AdbWifiHealPlan {
    const val MIN_ATTEMPT_INTERVAL_MS = 5 * 60_000L
    const val MAX_ATTEMPTS_PER_HOUR = 4

    fun shouldEnable(
        setting: String?,
        paired: Boolean,
        connected: Boolean,
        canWrite: Boolean,
        safeToHeal: Boolean,
        attemptsInLastHour: Int,
        msSinceLastAttempt: Long?,
    ): Boolean =
        setting == "0" && paired && !connected && canWrite && safeToHeal &&
            attemptsInLastHour < MAX_ATTEMPTS_PER_HOUR &&
            (msSinceLastAttempt == null || msSinceLastAttempt >= MIN_ATTEMPT_INTERVAL_MS)
}

internal sealed interface ShizukuServerIdentity {
    data object Absent : ShizukuServerIdentity
    data class Present(val pid: Int, val startTicks: Long) : ShizukuServerIdentity
}

internal enum class ShizukuHealDisposition {
    START_SERVER,
    ALIVE_BUT_UNREACHABLE,
    START_ROUTE_MISSING,
    PROBE_UNKNOWN,
}

internal const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
internal sealed interface ShizukuRouteProbe {
    /** [installKey] is the Shizuku codePath; it changes whenever the APK is replaced. */
    data class Available(val installKey: String) : ShizukuRouteProbe
    data object Missing : ShizukuRouteProbe
}

internal sealed interface ShizukuStartOutcome {
    data class Started(val identity: ShizukuServerIdentity.Present) : ShizukuStartOutcome
    data object IdentityAborted : ShizukuStartOutcome
    data object RouteGone : ShizukuStartOutcome
    /** The new server died with the deflated-library signature. Not retryable until the APK changes. */
    data class TerminalLinkError(val installKey: String?) : ShizukuStartOutcome
    data object Died : ShizukuStartOutcome
    data object StartDenied : ShizukuStartOutcome
    data object Unparsed : ShizukuStartOutcome
}

internal enum class ShizukuHealPlan {
    NO_OP, START;

    companion object {
        internal const val MIN_ATTEMPT_INTERVAL_MS = 5 * 60_000L
        internal const val MAX_ATTEMPTS_PER_HOUR = 4
        internal const val MAX_PING_AGE_MS = 2_000L
        const val HEAL_ABORT_MARKER = "HEAL_ABORT_IDENTITY"

        /**
         * Item 5: every count form starts with this prelude. It defines
         * [ShizukuServerForms.SERVER_PIDS_FN] (servers by name AND by class identity, so an unnamed
         * server is counted) and `cp_enum_ok`, which is false only when `pidof` itself failed
         * (exit > 1) — the old "pidof answered neither found nor not-found" UNKNOWN case.
         */
        val COUNT_PRELUDE: String = ShizukuServerForms.SERVER_PIDS_FUNCTION + "\n" +
            "cp_enum_ok() { pidof ${ShizukuServerForms.NICE_NAME} >/dev/null 2>&1; [ \"\$?\" -le 1 ]; }"

        // Strip through the last ") " so spaces and parentheses in comm do not shift starttime.
        // Item 5: counts named and unnamed servers; more than one server is UNKNOWN as before.
        val IDENTITY_PROBE_COMMAND: String =
            "$COUNT_PRELUDE\n" +
                "cp_enum_ok || { echo UNKNOWN; exit 0; }; " +
                "pid=\$(${ShizukuServerForms.SERVER_PIDS_FN}); " +
                "case \"\$pid\" in '') echo ABSENT; exit 0;; esac; " +
                "case \"\$pid\" in ''|0|*[!0-9]*) echo UNKNOWN; exit 0;; esac; " +
                "ticks=\$(sed -n 's/^.*) //p' \"/proc/\$pid/stat\" 2>/dev/null | awk '{print \$20}'); " +
                "case \"\$ticks\" in ''|*[!0-9]*) echo UNKNOWN;; *) echo \"\$pid \$ticks\";; esac"

        fun parseServerIdentity(output: String): ShizukuServerIdentity? {
            val value = output.trim()
            if (value == "ABSENT") return ShizukuServerIdentity.Absent
            val fields = value.split(Regex("\\s+"))
            if (fields.size != 2) return null
            val pid = fields[0].toIntOrNull() ?: return null
            val startTicks = fields[1].toLongOrNull() ?: return null
            if (pid <= 0 || startTicks < 0) return null
            return ShizukuServerIdentity.Present(pid, startTicks)
        }

        // identity is the tri-state serverProcessAlive input: Present = alive, Absent = dead, null = unknown.
        fun disposition(
            identity: ShizukuServerIdentity?,
            startRoutePresent: Boolean?,
        ): ShizukuHealDisposition = when (identity) {
            null -> ShizukuHealDisposition.PROBE_UNKNOWN
            is ShizukuServerIdentity.Present -> ShizukuHealDisposition.ALIVE_BUT_UNREACHABLE
            ShizukuServerIdentity.Absent -> when (startRoutePresent) {
                null -> ShizukuHealDisposition.PROBE_UNKNOWN
                true -> ShizukuHealDisposition.START_SERVER
                false -> ShizukuHealDisposition.START_ROUTE_MISSING
            }
        }

        const val ROUTE_GONE_MARKER = "HEAL_ROUTE_GONE"
        const val STARTED_MARKER = "HEAL_STARTED"
        const val TERMINAL_LINK_MARKER = "HEAL_TERMINAL_LINK"
        const val DIED_MARKER = "HEAL_DIED"
        const val START_DENIED_MARKER = "HEAL_START_DENIED"

        /** Only Shizuku's own native-library failure is terminal, never another app's crash. */
        const val TERMINAL_LINK_SIGNATURE =
            "UnsatisfiedLinkError.*(moe\\.shizuku\\.privileged\\.api|librish\\.so|libshizuku\\.so)"
        internal const val TERMINAL_RECHECK_INTERVAL_MS = 5 * 60_000L

        /**
         * Sets `cp` to Shizuku's codePath and `lib` to an extracted library directory holding
         * libshizuku.so (empty when none). dumpsys is retried because `pm`-backed lookups flake
         * under load (diagnosis 2026-11-23, cause 3).
         */
        const val RESOLVE_INSTALL_FRAGMENT: String =
            "cp=; for i in 1 2 3; do " +
                "cp=\$(dumpsys package $SHIZUKU_PACKAGE 2>/dev/null | sed -n 's/^ *codePath=//p' | head -n 1); " +
                "[ -n \"\$cp\" ] && break; sleep 1; done; " +
                "lib=; case \"\$cp\" in /data/app/*) " +
                "if [ -f \"\$cp/base.apk\" ]; then for abi in arm64 x86_64 arm x86; do " +
                "if [ -f \"\$cp/lib/\$abi/libshizuku.so\" ]; then lib=\"\$cp/lib/\$abi\"; break; fi; " +
                "done; fi;; esac"

        const val START_ROUTE_PROBE_COMMAND: String =
            "$RESOLVE_INSTALL_FRAGMENT; " +
                "if [ -n \"\$lib\" ]; then echo \"EXTRACTED \$cp\"; " +
                "else echo MISSING; fi"

        fun parseStartRoute(output: String): ShizukuRouteProbe? {
            val value = output.trim()
            if (value == "MISSING") return ShizukuRouteProbe.Missing
            if (!value.startsWith("EXTRACTED ") || value.contains('\n')) return null
            val key = value.removePrefix("EXTRACTED ").trim()
            return key.takeIf { it.startsWith("/data/app/") }?.let { ShizukuRouteProbe.Available(it) }
        }

        /**
         * Detached server start from the extracted libraries. Lock fds 8/9 are closed so the
         * long-lived server never holds the start or watchdog lock.
         */
        const val START_EVIDENCE_FILE = "/data/local/tmp/closepaw-shizuku-launch.log"
        private const val START_RECORD = "/data/local/tmp/closepaw-shizuku-start.pending"
        private const val START_RECORD_GRACE_S = 120

        const val START_STATUS_FILE = "/data/local/tmp/closepaw-shizuku-launch.status"

        // Retain a bounded stderr prefix live, so simultaneous loss of the child and
        // supervisor does not require a successful wait to preserve emitted evidence.
        private val SUPERVISE_START_SCRIPT = """
            cp=§1; lib=§2; attempt=§3
            umask 077
            {
              CLASSPATH="§cp/base.apk" /system/bin/app_process -Djava.class.path="§cp/base.apk" \
                -Dshizuku.library.path="§lib" /system/bin ${ShizukuServerForms.NICE_NAME_ARG} \
                ${ShizukuServerForms.ENTRY_CLASS} </dev/null >/dev/null &
              child=§!
              printf '%s %s\n' "§attempt" "§child" > "$START_STATUS_FILE"
              wait "§child"
              printf 'wait_status=%s at=%s\n' "§?" "§(date +%s)" >> "$START_STATUS_FILE"
            } 2>&1 | { head -c 8192; cat >/dev/null; } > "$START_EVIDENCE_FILE"
        """.trimIndent().replace('§', '$')

        val EXTRACTED_START_COMMAND = "( nohup setsid sh -c ${SelfRestartPlan.shellQuote(SUPERVISE_START_SCRIPT)} " +
            "closepaw-shizuku-launch \"\$cp\" \"\$lib\" \"\$attempt\" </dev/null >/dev/null 2>&1 8>&- 9>&- & )"

        /**
         * Shared by ClosePaw's H-1 and the layer-2 watchdog: whoever holds this flock (fd 8) is the
         * only one allowed to start a server, and re-checks that none exists after taking it.
         * Released automatically when the holder exits.
         */
        const val START_LOCK_FILE = ShizukuServerForms.START_LOCK_FILE

        /** toybox flock has no -w: poll -n for up to 10 s. Sets lk=1 when fd 8 is locked. */
        const val ACQUIRE_START_LOCK: String =
            "lk=0; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do " +
                "flock -n 8 && { lk=1; break; }; sleep 0.5; done"

        /**
         * Re-validates on the device, under the shared start lock, that no server exists, starts
         * one, and reports what happened. Success is judged by a live server pid (and later the
         * binder), never by an exit code. A live server is never killed.
         * Item 5: the inventory also counts unnamed servers (row tagged [ShizukuInventory.UNNAMED_TAG]),
         * so one blocks a second start; an unnamed survivor is never this start's server (it passes
         * [ShizukuServerForms.NICE_NAME_ARG]) and aborts.
         */
        fun buildHealCommand(authority: String, permitToken: String): String = """
            {
              $ACQUIRE_START_LOCK
              [ "§lk" = 1 ] || { echo $HEAL_ABORT_MARKER; exit 0; }
              current=§(
                ${ShizukuInventory.PROBE_COMMAND}
              )
              [ "§current" = ABSENT ] || { printf '%s\n' "$HEAL_ABORT_MARKER" "§current"; exit 0; }
              $RESOLVE_INSTALL_FRAGMENT
              [ -n "§lib" ] || { echo $ROUTE_GONE_MARKER; exit 0; }

              read -r now idle < /proc/uptime
              now=§{now%%.*}
              boot=§(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
              case "§now" in ''|*[!0-9]*) echo $HEAL_ABORT_MARKER; exit 0;; esac
              [ -n "§boot" ] || { echo $HEAL_ABORT_MARKER; exit 0; }
              if [ -f $START_RECORD ]; then
                read -r old_boot old_at < $START_RECORD || { echo $HEAL_ABORT_MARKER; exit 0; }
                case "§old_at" in ''|*[!0-9]*) echo $HEAL_ABORT_MARKER; exit 0;; esac
                if [ "§old_boot" = "§boot" ] && [ "§((now-old_at))" -lt $START_RECORD_GRACE_S ]; then
                  echo $HEAL_ABORT_MARKER
                  exit 0
                fi
              fi
              umask 077
              printf '%s %s\n' "§boot" "§now" > "$START_RECORD.tmp" &&
                mv -f "$START_RECORD.tmp" "$START_RECORD" || { echo $HEAL_ABORT_MARKER; exit 0; }
              t0=§(date '+%m-%d %H:%M:%S.000')
              current=§(
                ${ShizukuInventory.PROBE_COMMAND}
              )
              if [ "§current" != ABSENT ]; then
                rm -f "$START_RECORD"
                printf '%s\n' "$HEAL_ABORT_MARKER" "§current"
                exit 0
              fi
              for artifact in "$START_STATUS_FILE" "$START_EVIDENCE_FILE"; do
                if [ -f "§artifact" ]; then
                  cp -p "§artifact" "§artifact.previous" || { echo $HEAL_ABORT_MARKER; exit 0; }
                fi
              done
              ${HealWatchdogPlan.authorization(authority, HealWatchdogPlan.START_METHOD, permitToken)} ||
                { rm -f "$START_RECORD"; echo $START_DENIED_MARKER; exit 0; }
              attempt="§boot:§now"
              $EXTRACTED_START_COMMAND
              sleep 3
              current=§(
                ${ShizukuInventory.PROBE_COMMAND}
              )
              nl=§(printf '\nx'); nl=§{nl%x}
              case "§current" in
                ABSENT)
                  if logcat -b crash -d -T "§t0" 2>/dev/null | grep -qE '$TERMINAL_LINK_SIGNATURE'; then
                    echo "$TERMINAL_LINK_MARKER §cp"
                  else
                    echo $DIED_MARKER
                  fi;;
                *"§nl"*|*' ${ShizukuInventory.UNNAMED_TAG}'|UNKNOWN) printf '%s\n' "$HEAL_ABORT_MARKER" "§current";;
                *)
                  if read -r seen_attempt seen_pid < "$START_STATUS_FILE" &&
                    [ "§seen_attempt" = "§attempt" ] && [ "§seen_pid" = "§{current%% *}" ]; then
                    rm -f "$START_RECORD"
                    echo "$STARTED_MARKER §current"
                  else
                    echo $HEAL_ABORT_MARKER
                  fi;;
              esac
            } 8>>$START_LOCK_FILE
        """.trimIndent().replace('§', '$')

        fun parseStartOutcome(output: String): ShizukuStartOutcome {
            val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            if (HEAL_ABORT_MARKER in lines) return ShizukuStartOutcome.IdentityAborted
            if (ROUTE_GONE_MARKER in lines) return ShizukuStartOutcome.RouteGone
            lines.firstOrNull { it.startsWith("$STARTED_MARKER ") }?.let { line ->
                val identity = parseServerIdentity(line.removePrefix("$STARTED_MARKER "))
                return if (identity is ShizukuServerIdentity.Present) ShizukuStartOutcome.Started(identity)
                    else ShizukuStartOutcome.Unparsed
            }
            lines.firstOrNull { it == TERMINAL_LINK_MARKER || it.startsWith("$TERMINAL_LINK_MARKER ") }?.let { line ->
                val key = line.removePrefix(TERMINAL_LINK_MARKER).trim().takeIf { it.startsWith("/data/app/") }
                return ShizukuStartOutcome.TerminalLinkError(key)
            }
            if (START_DENIED_MARKER in lines) return ShizukuStartOutcome.StartDenied
            if (DIED_MARKER in lines) return ShizukuStartOutcome.Died
            return ShizukuStartOutcome.Unparsed
        }

        /**
         * While a terminal failure is recorded, the install is re-probed at most every
         * [TERMINAL_RECHECK_INTERVAL_MS] and the probe does not consume start attempts.
         */
        fun terminalRecheckDue(terminalRecorded: Boolean, nowMs: Long, lastTerminalCheckMs: Long?): Boolean =
            !terminalRecorded || lastTerminalCheckMs == null || nowMs - lastTerminalCheckMs >= TERMINAL_RECHECK_INTERVAL_MS

        /** A recorded terminal failure blocks starts only while the same install is present. */
        fun startBlockedByTerminal(terminalKey: String?, installKey: String?): Boolean =
            terminalKey != null && installKey != null && terminalKey == installKey

        fun shouldDispatch(
            cachedBinderAlive: Boolean,
            pingAgeMs: Long,
            maxPingAgeMs: Long,
            vdSessionActive: Boolean,
        ): Boolean =
            !cachedBinderAlive && pingAgeMs <= maxPingAgeMs && !vdSessionActive

        fun decide(
            binderAlive: Boolean,
            vdSessionActive: Boolean,
            channelPaired: Boolean,
            attemptsInLastHour: Int,
            msSinceLastAttempt: Long?,
            stopped: Boolean = false,
        ): ShizukuHealPlan = when {
            stopped -> NO_OP
            binderAlive -> NO_OP
            vdSessionActive -> NO_OP
            !channelPaired -> NO_OP
            msSinceLastAttempt != null && msSinceLastAttempt < MIN_ATTEMPT_INTERVAL_MS -> NO_OP
            attemptsInLastHour >= MAX_ATTEMPTS_PER_HOUR -> NO_OP
            else -> START
        }
    }
}

private const val ATTEMPT_WINDOW_MS = 60 * 60_000L

internal fun attemptsInLastHour(attempts: Iterable<Long>, nowMs: Long): Int =
    attempts.count { nowMs - it < ATTEMPT_WINDOW_MS }

/**
 * Budget and trigger shape for the automated local-ADB trust repair
 * (re-pairing the shell channel's own identity through the Shizuku-mediated
 * pairing service). Pairing rewrites adbd's trust store, so the budget is
 * tighter than the other heals': at most [MAX_ATTEMPTS_PER_HOUR] attempts per
 * hour and at least [MIN_ATTEMPT_INTERVAL_MS] between them. An attempt is
 * only considered when the trust-loss signature can be present at all: the
 * identity files exist (paired) yet the channel is disconnected, the user is
 * unlocked (identity reads are credential-protected storage), Shizuku is
 * ready (the pairing service and the authoritative trust check both ride its
 * binder), and the maintenance pass is otherwise safe to heal. Confirming the
 * signature itself (adb_keys lookup / TLS probe) happens inside the repair,
 * so a pass that turns out not to be trust loss still costs one budget slot —
 * that is deliberate: it bounds how often the pairing service can be probed.
 */
internal object AdbTrustRepairPlan {
    const val MIN_ATTEMPT_INTERVAL_MS = 15 * 60_000L
    const val MAX_ATTEMPTS_PER_HOUR = 2

    /** Real-connection verification after a successful pair (hard condition: SPAKE2 success alone proves nothing). */
    const val VERIFY_ATTEMPTS = 4
    val VERIFY_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L)

    fun shouldAttempt(
        paired: Boolean,
        connected: Boolean,
        userUnlocked: Boolean,
        shizukuReady: Boolean,
        safeToHeal: Boolean,
        stopped: Boolean,
        attemptsInLastHour: Int,
        msSinceLastAttempt: Long?,
    ): Boolean =
        paired &&
            !connected &&
            userUnlocked &&
            shizukuReady &&
            safeToHeal &&
            !stopped &&
            attemptsInLastHour < MAX_ATTEMPTS_PER_HOUR &&
            (msSinceLastAttempt == null || msSinceLastAttempt >= MIN_ATTEMPT_INTERVAL_MS)
}

/**
 * Heal v2 H-3: last-resort self restart when the Shizuku server is alive but this process never
 * received its binder (the server only hands binders to apps started after it).
 */
internal enum class SelfRestartDecision(val code: String) {
    DISPATCH("dispatch"),
    SKIP_ACTIVE_RUNS("active_runs"),
    SKIP_VD_BUSY("vd_busy"),
    SKIP_ADB("adb_unavailable"),
    SKIP_ADB_TRUST_LOSS_STRANDED("adb_trust_loss_stranded"),
    SKIP_INTERVAL("interval"),
    SKIP_INCIDENT_BUDGET("incident_budget"),
    SKIP_BUDGET("budget"),
    /** Item 1: a co-death incident used its [CoDeathPolicy.MAX_PER_ADBD_EPOCH] restarts. */
    SKIP_CODEATH_EPOCH_BUDGET("codeath_epoch_budget"),
    /** Review D7: co-death restarts in the last 24 h reached [CoDeathPolicy.MAX_CODEATH_PER_DAY]. */
    SKIP_CODEATH_BUDGET("codeath_budget"),
}

/**
 * Refuses new MCP session starts while a self restart is pending. Engaged under the session
 * ownership lock together with the idleness check, so no start can slip in between.
 */
internal object SelfRestartLatch {
    @Volatile private var engagedUntilElapsedMs = 0L

    fun engage(nowElapsedMs: Long, holdMs: Long) {
        engagedUntilElapsedMs = nowElapsedMs + holdMs
    }

    fun release() {
        engagedUntilElapsedMs = 0L
    }

    fun isEngaged(nowElapsedMs: Long): Boolean = nowElapsedMs < engagedUntilElapsedMs
}

internal data class SelfRestartIncident(
    val startedAtWallMs: Long,
    val attempts: Int = 0,
    val lastDispatchWallMs: Long? = null,
) {
    fun dispatched(nowWallMs: Long): SelfRestartIncident =
        copy(attempts = attempts + 1, lastDispatchWallMs = nowWallMs)
}

/** A new process or maintenance instance must observe the full attachment window again. */
internal class SelfRestartAttachmentWindow {
    private var attachedSinceElapsedMs: Long? = null
    private var stableBeforeDeath = false

    /** Preserve a completed window if binder death lands between recovery samples. */
    @Synchronized
    fun binderDied(nowElapsedMs: Long) {
        stableBeforeDeath = stableBeforeDeath || attachmentStable(nowElapsedMs)
        attachedSinceElapsedMs = null
    }

    @Synchronized
    fun updateIncident(
        incident: SelfRestartIncident?,
        attached: Boolean,
        nowElapsedMs: Long,
        nowWallMs: Long,
    ): SelfRestartIncident? {
        val previousIncident = incident.takeUnless { stableBeforeDeath }
        stableBeforeDeath = false
        if (!attached) {
            attachedSinceElapsedMs = null
            return previousIncident ?: SelfRestartIncident(nowWallMs)
        }
        if (attachedSinceElapsedMs == null) attachedSinceElapsedMs = nowElapsedMs
        return previousIncident.takeUnless { attachmentStable(nowElapsedMs) }
    }

    private fun attachmentStable(nowElapsedMs: Long): Boolean =
        attachedSinceElapsedMs?.let { nowElapsedMs - it >= SelfRestartPlan.STABLE_ATTACHMENT_MS } == true
}

internal object SelfRestartPlan {
    const val STABLE_ATTACHMENT_MS = 10 * 60_000L
    const val MIN_INTERVAL_MS = 5 * 60_000L
    const val MAX_PER_INCIDENT = 2
    const val MAX_PER_DAY = 6
    const val DAY_MS = 24 * 60 * 60_000L
    const val DISPATCHED_MARKER = "SELF_RESTART_DISPATCHED"

    /**
     * Persist wall-clock dispatch times across process death. Future entries also count as recent
     * so a backward clock jump cannot loosen either dispatch guard.
     *
     * Item 1: for a [ShizukuDeathClass.CO_DEATH] incident the F2 gates (incident attempts, 6/24h
     * backstop) are replaced by the per-adbd-epoch cap ([coDeathEpochDispatches] = co-death
     * dispatches already charged to the death's epoch); the other gates, including the spacing,
     * are unchanged. ORDINARY and UNKNOWN (the default) keep the pre-item-1 rules.
     *
     * Review D7: co-deaths also have their own 24 h backstop, [CoDeathPolicy.MAX_CODEATH_PER_DAY],
     * against [coDeathRecent24h] = co-death dispatches recorded in the co-death history within the
     * last 24 h (the caller counts them; the F2 history is never consulted or charged for it).
     */
    fun decide(
        activeRuns: Int,
        vdBusy: Boolean,
        adbConnected: Boolean,
        nowWallMs: Long,
        historyWallMs: List<Long>,
        incident: SelfRestartIncident?,
        deathClass: ShizukuDeathClass = ShizukuDeathClass.UNKNOWN,
        coDeathEpochDispatches: Int = 0,
        coDeathRecent24h: Int = 0,
    ): SelfRestartDecision = when {
        activeRuns > 0 -> SelfRestartDecision.SKIP_ACTIVE_RUNS
        vdBusy -> SelfRestartDecision.SKIP_VD_BUSY
        incident?.lastDispatchWallMs?.let { nowWallMs - it < MIN_INTERVAL_MS } == true ->
            SelfRestartDecision.SKIP_INTERVAL
        deathClass == ShizukuDeathClass.CO_DEATH ->
            if (coDeathEpochDispatches >= CoDeathPolicy.MAX_PER_ADBD_EPOCH) {
                SelfRestartDecision.SKIP_CODEATH_EPOCH_BUDGET
            } else if (coDeathRecent24h >= CoDeathPolicy.MAX_CODEATH_PER_DAY) {
                SelfRestartDecision.SKIP_CODEATH_BUDGET
            } else if (!adbConnected) {
                SelfRestartDecision.SKIP_ADB
            } else {
                SelfRestartDecision.DISPATCH
            }
        (incident?.attempts ?: 0) >= MAX_PER_INCIDENT -> SelfRestartDecision.SKIP_INCIDENT_BUDGET
        recentHistory(historyWallMs, nowWallMs).size >= MAX_PER_DAY -> SelfRestartDecision.SKIP_BUDGET
        !adbConnected -> SelfRestartDecision.SKIP_ADB
        else -> SelfRestartDecision.DISPATCH
    }

    fun parseHistory(value: String?): List<Long> =
        value.orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }

    fun recentHistory(history: List<Long>, nowWallMs: Long): List<Long> =
        history.filter { nowWallMs - it < DAY_MS }

    fun appendHistory(history: List<Long>, nowWallMs: Long): String =
        (recentHistory(history, nowWallMs) + nowWallMs).takeLast(MAX_PER_DAY * 2).joinToString(",")

    /**
     * The manual recovery sequence (force-stop, then rebind accessibility), run in a detached shell
     * session so it completes after this process dies. Other accessibility services are preserved;
     * nothing is launched in the foreground.
     */
    fun buildCommand(
        packageName: String,
        component: String,
        aliases: List<String> = emptyList(),
        authority: String? = null,
        permitToken: String? = null,
    ): String {
        val script = restartScript(packageName, component, aliases, authority, permitToken)
        // ClosePaw's channel closes the stream as soon as the exit marker arrives, and adbd then
        // hangs up the session. A plain `setsid … &` child can be hit before it has left the
        // session (D1, 2026-11-26). Double fork + nohup (SIGHUP ignored) + a short wait before
        // replying survived every early-close trial on the device.
        return "( nohup setsid sh -c ${shellQuote(script)} </dev/null >/dev/null 2>&1 & ) ; " +
            "sleep 1; echo $DISPATCHED_MARKER"
    }

    fun restartScript(
        packageName: String,
        component: String,
        aliases: List<String> = emptyList(),
        authority: String? = null,
        permitToken: String? = null,
    ): String {
        val componentPattern = Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.\$]+")
        require(packageName.matches(Regex("[A-Za-z0-9_.]+")))
        require(component.matches(componentPattern) && aliases.all { it.matches(componentPattern) })
        val removals = (listOf(component) + aliases).joinToString(" ") { "-e ${shellQuote(it)}" }
        val key = "enabled_accessibility_services"
        // The pre-stop sleep lets the dispatch reply reach ClosePaw first; starts are latched meanwhile.
        val authorization = authority?.let {
            "${HealWatchdogPlan.authorization(it, HealWatchdogPlan.RESTART_METHOD, requireNotNull(permitToken))} || exit 1; "
        }.orEmpty()
        return "sleep 2; ${authorization}am force-stop $packageName; sleep 1; " +
            "c=${shellQuote(component)}; " +
            "cur=\$(settings get secure $key); [ \"\$cur\" = null ] && cur=; " +
            "rest=\$(printf '%s\\n' \"\$cur\" | tr ':' '\\n' | grep -vx -F $removals -e '' | tr '\\n' ':'); " +
            "rest=\${rest%:}; " +
            "if [ -n \"\$rest\" ]; then settings put secure $key \"\$rest\"; " +
            "else settings delete secure $key; fi; " +
            "sleep 1; settings put secure $key \"\${rest:+\$rest:}\$c\"; " +
            "settings put secure accessibility_enabled 1"
    }

    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

/**
 * Heal layer 2: a self restart requested by the shell-uid watchdog through the credential
 * provider. Same gates and shared history as H-3, so the watchdog and ClosePaw's own H-3 can never
 * both restart within the interval. Returns the decision code sent back to the watchdog.
 */
internal object ExternalSelfRestartPlan {
    const val GO = "go"
    const val NOT_NEEDED = "not_needed"
    const val HEAL_IN_FLIGHT = "heal_in_flight"

    fun decide(
        binderAlive: Boolean,
        healInFlight: Boolean,
        activeRuns: Int,
        vdBusy: Boolean,
        nowWallMs: Long,
        historyWallMs: List<Long>,
        incident: SelfRestartIncident?,
        deathClass: ShizukuDeathClass = ShizukuDeathClass.UNKNOWN,
        coDeathEpochDispatches: Int = 0,
        coDeathRecent24h: Int = 0,
    ): String = when {
        binderAlive -> NOT_NEEDED
        healInFlight -> HEAL_IN_FLIGHT
        // The watchdog runs its own shell, so ClosePaw's adb channel is not required here.
        else -> when (val d = SelfRestartPlan.decide(
            activeRuns, vdBusy, true, nowWallMs, historyWallMs, incident, deathClass, coDeathEpochDispatches,
            coDeathRecent24h,
        )) {
            SelfRestartDecision.DISPATCH -> GO
            else -> d.code
        }
    }
}

/** A surface that can probe and deploy the layer-2 watchdog, in preference order. */
internal enum class WatchdogSurface { SHIZUKU, CHANNEL }

/** What a watchdog residency probe found; [Unknown] covers probe failure and unparseable output. */
internal sealed interface WatchdogResidency {
    data class Resident(val pid: Int) : WatchdogResidency
    data object Absent : WatchdogResidency
    data object Unknown : WatchdogResidency

    /** The name surfaced in recovery status. */
    val wireName: String
        get() = when (this) {
            is Resident -> "resident"
            Absent -> "absent"
            Unknown -> "unknown"
        }
}

/** The watchdog ensure decision for one recovery pass. */
internal enum class WatchdogEnsureAction { NONE, DEPLOY, DEGRADED_ABSENT, DEGRADED_UNCONFIRMED }

/**
 * Shell-uid observer that submits absence and periodic ticks through the trusted provider.
 * One instance runs at a time under the watchdog residency lock.
 */
internal object HealWatchdogPlan {
    /** v6 keeps bounded server enumeration from [ShizukuServerForms.SERVER_PIDS_FN] and scans every 60 s. */
    const val NAME = "closepaw-heal-watchdog-v6"
    private const val LEGACY_NAME = "closepaw-heal-watchdog-v1"
    private const val FORMER_WRITER_NAME = "closepaw-heal-watchdog-v2"
    /** The name-only counting watchdog (blind to unnamed servers); replaced like v1/v2. */
    internal const val FORMER_NAME_ONLY_COUNTER = "closepaw-heal-watchdog-v3"
    /** The name-and-class counter from before bounded reads. */
    internal const val FORMER_UNBOUNDED_COUNTER = "closepaw-heal-watchdog-v4"
    /** The bounded counter with the 15-second loop. */
    internal const val FORMER_FAST_LOOP_COUNTER = "closepaw-heal-watchdog-v5"
    /** A persisting degraded residency state is re-recorded at most this often. */
    const val DEGRADED_RECORD_INTERVAL_MS = 10 * 60_000L
    const val START_METHOD = "authorizeShizukuStart"
    const val RESTART_METHOD = "authorizeShizukuRecreation"
    fun authorization(authority: String, method: String, permitToken: String): String {
        require(method == START_METHOD || method == RESTART_METHOD)
        require(authority.matches(Regex("[A-Za-z0-9_.]+")))
        require(permitToken.matches(Regex("[0-9a-f]{32}")))
        return "reply=\$(timeout 5 content call --uri content://$authority --method $method --arg $permitToken 2>/dev/null) && " +
            "[ \"\$reply\" = 'Result: Bundle[{$DECISION_KEY=${ExternalSelfRestartPlan.GO}}]' ]"
    }

    const val PID_FILE = "/data/local/tmp/closepaw-heal-watchdog.pid"
    const val LOG_FILE = "/data/local/tmp/closepaw-heal-watchdog.log"
    /** Held (flock on fd 9) for the watchdog's whole life; a second instance exits at once. */
    const val INSTANCE_LOCK_FILE = "/data/local/tmp/closepaw-heal-watchdog.lock"
    const val LOOP_S = 60
    /** Absent this long before the watchdog starts the server, leaving the first attempt to ClosePaw. */
    const val ABSENT_GRACE_S = 20
    /** Periodic check (in loops) for a live server whose binder never reached ClosePaw. */
    const val CHECK_EVERY_LOOPS = 5
    /**
     * One witness line every 8 × 60 = 480 s gives 180 lines/day at most ~48 B each
     * (~9 KB/day). Periodic asks every 300 s (~288/day worst case) stay within ~21 KB/day.
     * Together they fit under the 32 KiB log rotation always retains, covering at least
     * 24 h in the healthy steady state.
     */
    const val WITNESS_EVERY_LOOPS = 8
    const val STARTED_MARKER = "WATCHDOG_STARTED"
    const val RUNNING_MARKER = "WATCHDOG_RUNNING"
    const val METHOD = "selfRestart"
    const val DECISION_KEY = "decision"
    /**
     * Decisions that only mean "not yet": ClosePaw's own heal holds the gate for a few seconds,
     * or ClosePaw has just started and its maintenance is not up. Retried after a start instead
     * of waiting for the next periodic ask (found in the C1+C2 drill, 2026-11-28).
     */
    const val TRANSIENT_DECISIONS = "${ExternalSelfRestartPlan.HEAL_IN_FLIGHT}|maintenance_inactive"
    const val RETRY_MAX = 6
    const val RETRY_S = 5

    fun parseLaunch(output: String): Pair<Boolean, Int>? {
        val fields = output.trim().split(' ')
        if (fields.size != 2) return null
        val started = when (fields[0]) {
            STARTED_MARKER -> true
            RUNNING_MARKER -> false
            else -> return null
        }
        val pid = fields[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return started to pid
    }

    const val ABSENT_MARKER = "WATCHDOG_ABSENT"

    /**
     * Read-only residency probe: the same pid-file + cmdline check [launchCommand] performs.
     * A former instance is reported absent, so the ensure
     * deploys and [launchCommand] replaces it.
     */
    fun probeCommand(): String = """
        matches() {
          case "§p" in ''|0|*[!0-9]*) return 1;; esac;
          [ "§(head -c 8192 /proc/§p/cmdline 2>/dev/null | tr '\000' '\n' | tail -n 1)" = "§1" ];
        };
        p=§(cat $PID_FILE 2>/dev/null);
        if matches $NAME; then echo "$RUNNING_MARKER §p"; else echo $ABSENT_MARKER; fi
    """.trimIndent().replace("§", "$")

    fun parseProbe(output: String): WatchdogResidency {
        if (output.trim() == ABSENT_MARKER) return WatchdogResidency.Absent
        return parseLaunch(output)?.let { WatchdogResidency.Resident(it.second) }
            ?: WatchdogResidency.Unknown
    }

    /** The deployment surface to use; the Shizuku surface wins whenever the server is up. */
    fun preferredSurface(shizukuAvailable: Boolean, channelConnected: Boolean): WatchdogSurface? = when {
        shizukuAvailable -> WatchdogSurface.SHIZUKU
        channelConnected -> WatchdogSurface.CHANNEL
        else -> null
    }

    /**
     * One recovery pass of the watchdog ensure, decided from the probed residency.
     * A resident watchdog needs nothing. Absence deploys at once (the launch is
     * idempotent, so an unconfirmable probe also deploys and lets the launch's own
     * residency check arbitrate). With no surface at all the state is degraded, not
     * silent: it is recorded, rate-limited by [DEGRADED_RECORD_INTERVAL_MS].
     */
    fun ensureAction(
        residency: WatchdogResidency,
        surfaceAvailable: Boolean,
        attemptThrottled: Boolean,
        degradedThrottled: Boolean,
    ): WatchdogEnsureAction = when (residency) {
        is WatchdogResidency.Resident -> WatchdogEnsureAction.NONE
        WatchdogResidency.Absent -> when {
            !surfaceAvailable ->
                if (degradedThrottled) WatchdogEnsureAction.NONE else WatchdogEnsureAction.DEGRADED_ABSENT
            attemptThrottled -> WatchdogEnsureAction.NONE
            else -> WatchdogEnsureAction.DEPLOY
        }
        WatchdogResidency.Unknown -> when {
            !surfaceAvailable ->
                if (degradedThrottled) WatchdogEnsureAction.NONE else WatchdogEnsureAction.DEGRADED_UNCONFIRMED
            attemptThrottled -> WatchdogEnsureAction.NONE
            else -> WatchdogEnsureAction.DEPLOY
        }
    }

    fun script(authority: String): String {
        require(authority.matches(Regex("[A-Za-z0-9_.]+")))
        return """
            {
            flock -n 9 || exit 0;
            ${oneLine(ShizukuServerForms.SERVER_PIDS_FUNCTION)}
            PIDF=$PID_FILE; LOG=$LOG_FILE; echo §§ > "§PIDF";
            trim() { if [ "§(wc -c < "§LOG")" -gt 65536 ]; then tail -c 32768 "§LOG" > "§LOG.t" && mv "§LOG.t" "§LOG"; fi; };
            log() { echo "§(date +%s) watchdog_pid=§§ §*" >> "§LOG"; trim; };
            witness() { we=§(date +%s); wup=§(cut -d' ' -f1 /proc/uptime); wup=§{wup%%.*}; sp=§(${ShizukuServerForms.SERVER_PIDS_FN} | head -n 1); st=; if [ -n "§sp" ]; then st=§(sed -n 's/^.*) //p' "/proc/§sp/stat" 2>/dev/null | awk '{print §20}'); fi; ap=§(pidof adbd 2>/dev/null | cut -d' ' -f1); echo "W §we §{wup:-0} §{sp:-0}:§{st:-0} §{ap:-0} §§" >> "§LOG"; trim; };
            ask() {
              r=§(timeout 5 content call --uri content://$authority --method $METHOD 2>&1) || r=;
              decision=§(echo "§r" | grep -o '$DECISION_KEY=[a-z_]*' | head -n 1);
              log "coordinator §decision (§1)";
            };
            log "start"; absent_since=; n=0; w=0;
            while :; do
              read -r uptime idle < /proc/uptime; now=§{uptime%%.*};
              if [ -n "§(${ShizukuServerForms.SERVER_PIDS_FN})" ]; then absent_since=;
              elif [ -n "§now" ]; then
                absent_since=§{absent_since:-§now};
                if [ "§((now-absent_since))" -ge $ABSENT_GRACE_S ]; then
                  ask absent; absent_since=§now;
                fi;
              fi;
              n=§((n+1)); if [ "§n" -ge $CHECK_EVERY_LOOPS ]; then n=0; ask periodic; fi;
              w=§((w+1)); if [ "§w" -ge $WITNESS_EVERY_LOOPS ]; then w=0; witness; fi;
              sleep $LOOP_S;
            done;
            } 9>>$INSTANCE_LOCK_FILE
        """.trimIndent().replace("\n", " ").replace("§", "$")
    }

    /**
     * Joins a multi-line shell definition (no heredocs, no quoted newlines) into one line for the
     * flattened watchdog script: a line gets a `;` unless it already ends a compound opener
     * (`{`, `do`, `then`, `else`), a pipe/list operator or a `;`.
     */
    internal fun oneLine(definition: String): String =
        definition.lines().map(String::trim).filter(String::isNotEmpty).joinToString(" ") { line ->
            val open = line.endsWith("{") || line.endsWith("|") || line.endsWith("&&") || line.endsWith(";") ||
                Regex("(^|\\s)(do|then|else)$").containsMatchIn(line)
            if (open) line else "$line;"
        }

    /** Replaces a former watchdog, then verifies the PID published under fd 9. */
    fun launchCommand(script: String): String = """
        matches() {
          case "§p" in ''|0|*[!0-9]*) return 1;; esac;
          [ "§(head -c 8192 /proc/§p/cmdline 2>/dev/null | tr '\000' '\n' | tail -n 1)" = "§1" ];
        };
        p=§(cat $PID_FILE 2>/dev/null);
        if matches $NAME; then echo "$RUNNING_MARKER §p"; exit 0; fi;
        if matches $LEGACY_NAME || matches $FORMER_WRITER_NAME || matches $FORMER_NAME_ONLY_COUNTER || matches $FORMER_UNBOUNDED_COUNTER || matches $FORMER_FAST_LOOP_COUNTER; then
          kill -TERM "§p" || exit 1
          # A sleeping child of the former watchdog can still hold fd 9 after TERM.
          timeout 21 sh -c 'flock 9' 9>>$INSTANCE_LOCK_FILE || exit 1
        fi;
        ( nohup setsid sh -c ${SelfRestartPlan.shellQuote(script)} $NAME </dev/null >/dev/null 2>&1 & );
        for i in 1 2 3; do
          sleep 1; p=§(cat $PID_FILE 2>/dev/null);
          if matches $NAME; then echo "$STARTED_MARKER §p"; exit 0; fi;
        done;
        exit 1
    """.trimIndent().replace("§", "$")
}

/** A process identity that survives pid reuse: pid plus start ticks from /proc/<pid>/stat. */
internal data class WitnessProcess(
    val pid: Int,
    val startTicks: Long,
    val state: String? = null,
    val cgroup: String? = null,
)

/**
 * One field's observation in a single witness pass. [Unobserved] means no surface could
 * read the field this pass; it never overwrites a stored value and never produces a
 * transition, so a blind pass can neither fabricate a death nor erase one.
 */
internal sealed interface WitnessObs<out T> {
    data class Seen<T>(val value: T) : WitnessObs<T>
    data object Absent : WitnessObs<Nothing>
    data object Unobserved : WitnessObs<Nothing>
}

/** What one witness probe saw; [UNOBSERVED] when no surface answered at all. */
internal data class WitnessObservation(
    val server: WitnessObs<WitnessProcess>,
    val watchdog: WitnessObs<WitnessProcess>,
    val adbd: WitnessObs<Int>,
    val adbdIdentity: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
    val systemServer: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
) {
    val anyObserved: Boolean
        get() = server !is WitnessObs.Unobserved ||
            watchdog !is WitnessObs.Unobserved ||
            adbd !is WitnessObs.Unobserved ||
            adbdIdentity !is WitnessObs.Unobserved ||
            systemServer !is WitnessObs.Unobserved

    companion object {
        val UNOBSERVED: WitnessObservation =
            WitnessObservation(WitnessObs.Unobserved, WitnessObs.Unobserved, WitnessObs.Unobserved)
    }
}

/** The durable last-seen record: per field, the last state actually observed. */
internal data class WitnessRecord(
    val server: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
    val watchdog: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
    val adbd: WitnessObs<Int> = WitnessObs.Unobserved,
    /** Wall time of the last pass that observed at least one field; 0 when none ever did. */
    val observedAtMs: Long = 0L,
    val adbdIdentity: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
    val systemServer: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
)

/** One field's change between the stored record and a fresh observation. */
internal data class WitnessTransition(
    val field: String,
    val from: WitnessObs<*>,
    val to: WitnessObs<*>,
)

/**
 * Death-evidence witness (bundle W-2, 2026-12-01): the pure half of the app-side
 * last-seen record. The maintenance pass probes the Shizuku server, the layer-2
 * watchdog, adbd and system_server over the surfaces it already uses, folds the
 * observation into the durable record via [merge], and logs process-generation and
 * cgroup transitions. Scheduler state is recorded on each heartbeat. The legacy
 * adbd PID field remains in the record for older witness readers.
 */
internal object IdentityWitnessPlan {
    const val FIELD_SERVER = "server"
    const val FIELD_WATCHDOG = "watchdog"
    const val FIELD_ADBD = "adbd"
    const val FIELD_SYSTEM_SERVER = "system_server"
    private const val FIELD_ADBD_IDENTITY = "adbdIdentity"
    const val PROBE_MARKER = "WITNESS"

    /**
     * A failed inspection or a list of candidates is unknown. Re-read start ticks
     * after reading cgroup to avoid combining data across a recycled PID.
     * Item 5: `srv=` counts by name AND class identity, so an unnamed server is witnessed;
     * the field grammar is unchanged.
     */
    val PROBE_COMMAND: String = """
        ${ShizukuHealPlan.COUNT_PRELUDE}
        server_sample() {
          cp_enum_ok || { echo '?'; return; };
          p=§(${ShizukuServerForms.SERVER_PIDS_FN});
          [ -n "§p" ] || return;
          sample "§p";
        }
        by_name() {
          p=§(pidof "§1" 2>/dev/null); rc=§?;
          case "§rc:§p" in 1:) return;; 0:*) ;; *) echo '?'; return;; esac;
          sample "§p";
        }
        sample() {
          p=§1;
          case "§p" in ''|0|*[!0-9]*) echo '?'; return;; esac;
          fields=§(sed -n 's/^.*) //p' "/proc/§p/stat" 2>/dev/null | awk '{print §1, §20}');
          state=§{fields%% *}; ticks=§{fields#* };
          case "§ticks" in ''|*[!0-9]*) echo "§p:"; return;; esac;
          cg=§(awk -F: '/^0::/ { print; found=1; exit } NR == 1 { first=§0 } END { if (!found && NR > 0) print first }' "/proc/§p/cgroup" 2>/dev/null);
          check_ticks=§(sed -n 's/^.*) //p' "/proc/§p/stat" 2>/dev/null | awk '{print §20}');
          if [ "§ticks" = "§check_ticks" ]; then echo "§p:§ticks:§state:§cg"; else echo '?'; fi;
        }
        watchdog_sample() {
          [ -e "${HealWatchdogPlan.PID_FILE}" ] || return;
          p=§(cat "${HealWatchdogPlan.PID_FILE}" 2>/dev/null);
          case "§p" in ''|0|*[!0-9]*) echo '?'; return;; esac;
          [ -d "/proc/§p" ] || return;
          name=§(head -c 8192 "/proc/§p/cmdline" 2>/dev/null | tr '\000' '\n' | tail -n 1);
          case "§name" in
            "${HealWatchdogPlan.NAME}"|"${HealWatchdogPlan.FORMER_NAME_ONLY_COUNTER}"|"${HealWatchdogPlan.FORMER_UNBOUNDED_COUNTER}"|"${HealWatchdogPlan.FORMER_FAST_LOOP_COUNTER}") sample "§p";;
            '') echo '?';;
          esac;
        }
        echo "$PROBE_MARKER srv=§(server_sample) wd=§(watchdog_sample) adbd=§(by_name adbd) system=§(by_name system_server)"
    """.trimIndent().replace("§", "$")

    /** Parses one probe output; null when the marker line is missing or malformed. */
    fun parseProbe(output: String): WitnessObservation? {
        val line = output.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("$PROBE_MARKER ") } ?: return null
        val fields = line.removePrefix("$PROBE_MARKER ").split(' ').mapNotNull { token ->
            val i = token.indexOf('=')
            if (i <= 0) null else token.substring(0, i) to token.substring(i + 1)
        }.toMap()
        val legacyFields = setOf("srv", "wd", "adbd")
        if (fields.keys != legacyFields && fields.keys != legacyFields + "system") return null
        val adbd = fields.getValue("adbd")
        return WitnessObservation(
            server = parseProcess(fields.getValue("srv")),
            watchdog = parseProcess(fields.getValue("wd")),
            adbd = parsePid(adbd.substringBefore(':')),
            adbdIdentity = if ("system" in fields) parseProcess(adbd) else WitnessObs.Unobserved,
            systemServer = fields["system"]?.let(::parseProcess) ?: WitnessObs.Unobserved,
        )
    }

    private fun parseProcess(value: String): WitnessObs<WitnessProcess> {
        val parts = value.split(':', limit = 4)
        val pidPart = parts[0]
        if (pidPart.isEmpty()) return WitnessObs.Absent
        val pid = pidPart.toIntOrNull()?.takeIf { it > 0 } ?: return WitnessObs.Unobserved
        val ticks = parts.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0 }
            ?: return WitnessObs.Unobserved
        val state = parts.getOrNull(2)?.takeIf { it.length == 1 && it[0].isLetter() }
        val cgroup = parts.getOrNull(3)?.takeIf { it.length in 1..512 }
        return WitnessObs.Seen(WitnessProcess(pid, ticks, state, cgroup))
    }

    private fun parsePid(value: String): WitnessObs<Int> {
        if (value.isEmpty()) return WitnessObs.Absent
        return value.toIntOrNull()?.takeIf { it > 0 }?.let { WitnessObs.Seen(it) }
            ?: WitnessObs.Unobserved
    }

    /**
     * Folds [observation] into [record]. An [WitnessObs.Unobserved] field keeps the
     * stored value and yields no transition; any other difference (including the first
     * observation of a field, whose `from` is [WitnessObs.Unobserved]) is a transition.
     */
    fun merge(
        record: WitnessRecord,
        observation: WitnessObservation,
        nowMs: Long,
    ): Pair<WitnessRecord, List<WitnessTransition>> {
        val transitions = mutableListOf<WitnessTransition>()
        fun <T> fold(field: String, stored: WitnessObs<T>, observed: WitnessObs<T>): WitnessObs<T> {
            if (observed is WitnessObs.Unobserved) return stored
            if (observed != stored) transitions += WitnessTransition(field, stored, observed)
            return observed
        }
        fun foldProcess(
            field: String,
            stored: WitnessObs<WitnessProcess>,
            observed: WitnessObs<WitnessProcess>,
        ): WitnessObs<WitnessProcess> {
            if (stored is WitnessObs.Seen && observed is WitnessObs.Seen &&
                stored.value.pid == observed.value.pid && stored.value.startTicks == observed.value.startTicks
            ) {
                val current = observed.value.copy(cgroup = observed.value.cgroup ?: stored.value.cgroup)
                if (current.cgroup != stored.value.cgroup) {
                    transitions += WitnessTransition(field, stored, WitnessObs.Seen(current))
                }
                return WitnessObs.Seen(current)
            }
            return fold(field, stored, observed)
        }
        val server = foldProcess(FIELD_SERVER, record.server, observation.server)
        val watchdog = foldProcess(FIELD_WATCHDOG, record.watchdog, observation.watchdog)
        // Review D6: while the stored server is Seen but this pass could not observe the server,
        // a server death may already have happened unseen. Advancing adbd now would make the later
        // death classification compare against the post-death adbd (cgroup link lost, adbd looks
        // unchanged → misclassified ORDINARY). Hold both adbd fields (and their transition) until
        // a pass observes the server again.
        val holdAdbd = observation.server is WitnessObs.Unobserved && record.server is WitnessObs.Seen
        val adbdIdentity = if (holdAdbd) record.adbdIdentity
        else foldProcess(FIELD_ADBD, record.adbdIdentity, observation.adbdIdentity)
        val adbd = when {
            holdAdbd -> record.adbd
            observation.adbdIdentity is WitnessObs.Unobserved -> fold(FIELD_ADBD, record.adbd, observation.adbd)
            else -> observation.adbd
        }
        val merged = WitnessRecord(
            server = server,
            watchdog = watchdog,
            adbd = adbd,
            observedAtMs = if (observation.anyObserved) nowMs else record.observedAtMs,
            adbdIdentity = adbdIdentity,
            systemServer = foldProcess(FIELD_SYSTEM_SERVER, record.systemServer, observation.systemServer),
        )
        return merged to transitions
    }

    fun encodeRecord(record: WitnessRecord): String = buildJsonObject {
        put(FIELD_SERVER, encodeProcessObs(record.server))
        put(FIELD_WATCHDOG, encodeProcessObs(record.watchdog))
        put(FIELD_ADBD, encodeObs(record.adbd) { pid -> buildJsonObject { put("pid", pid) } })
        put(FIELD_ADBD_IDENTITY, encodeProcessObs(record.adbdIdentity))
        put(FIELD_SYSTEM_SERVER, encodeProcessObs(record.systemServer))
        put("observedAtMs", record.observedAtMs)
    }.toString()

    fun encodeProcessObs(obs: WitnessObs<WitnessProcess>): JsonObject = encodeObs(obs, ::processJson)

    private fun processJson(process: WitnessProcess): JsonObject = buildJsonObject {
        put("pid", process.pid)
        put("startTicks", process.startTicks)
        process.state?.let { put("state", it) }
        process.cgroup?.let { put("cgroup", it) }
    }

    /**
     * Decodes a stored record; null when the text is not a JSON object at all. A single
     * malformed field degrades to [WitnessObs.Unobserved] without discarding the rest.
     */
    fun decodeRecord(text: String?): WitnessRecord? {
        if (text.isNullOrBlank()) return null
        val root = try {
            Json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return null
        }
        return WitnessRecord(
            server = decodeProcessObs(root[FIELD_SERVER]),
            watchdog = decodeProcessObs(root[FIELD_WATCHDOG]),
            adbd = decodePidObs(root[FIELD_ADBD]),
            observedAtMs = (root["observedAtMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
            adbdIdentity = decodeProcessObs(root[FIELD_ADBD_IDENTITY]),
            systemServer = decodeProcessObs(root[FIELD_SYSTEM_SERVER]),
        )
    }

    private fun <T> encodeObs(obs: WitnessObs<T>, encodeValue: (T) -> JsonObject): JsonObject =
        buildJsonObject {
            when (obs) {
                is WitnessObs.Seen -> {
                    put("state", "seen")
                    put("value", encodeValue(obs.value))
                }
                WitnessObs.Absent -> put("state", "absent")
                WitnessObs.Unobserved -> put("state", "unobserved")
            }
        }

    fun decodeProcessObs(element: JsonElement?): WitnessObs<WitnessProcess> {
        val obj = element as? JsonObject ?: return WitnessObs.Unobserved
        return when (obj["state"]?.jsonPrimitive?.contentOrNull) {
            "seen" -> {
                val value = obj["value"] as? JsonObject ?: return WitnessObs.Unobserved
                val pid = value["pid"]?.jsonPrimitive?.longOrNull
                    ?.takeIf { it > 0 && it <= Int.MAX_VALUE }?.toInt()
                val ticks = value["startTicks"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 }
                val state = (value["state"] as? JsonPrimitive)?.contentOrNull
                val cgroup = (value["cgroup"] as? JsonPrimitive)?.contentOrNull
                if (pid != null && ticks != null) {
                    WitnessObs.Seen(WitnessProcess(pid, ticks, state, cgroup))
                } else {
                    WitnessObs.Unobserved
                }
            }
            "absent" -> WitnessObs.Absent
            else -> WitnessObs.Unobserved
        }
    }

    private fun decodePidObs(element: JsonElement?): WitnessObs<Int> {
        val obj = element as? JsonObject ?: return WitnessObs.Unobserved
        return when (obj["state"]?.jsonPrimitive?.contentOrNull) {
            "seen" -> {
                val value = obj["value"] as? JsonObject ?: return WitnessObs.Unobserved
                value["pid"]?.jsonPrimitive?.longOrNull
                    ?.takeIf { it > 0 && it <= Int.MAX_VALUE }?.toInt()
                    ?.let { WitnessObs.Seen(it) } ?: WitnessObs.Unobserved
            }
            "absent" -> WitnessObs.Absent
            else -> WitnessObs.Unobserved
        }
    }

    /**
     * One transitions-log line: JST timestamp (ISO offset) plus epoch ms, the field, and
     * both states — a seen process as {"pid","startTicks"} (adbd: {"pid"}), absent as
     * null, unobserved (only possible as `from`, for a first observation) as a string.
     */
    fun transitionLine(transition: WitnessTransition, atMs: Long): String = buildJsonObject {
        put("at", Instant.ofEpochMilli(atMs).atZone(JST).format(LINE_TIME_FORMAT))
        put("atMs", atMs)
        put("field", transition.field)
        put("from", renderObs(transition.from))
        put("to", renderObs(transition.to))
    }.toString()

    private fun renderObs(obs: WitnessObs<*>): JsonElement = when (obs) {
        is WitnessObs.Seen -> when (val value = obs.value) {
            is WitnessProcess -> processJson(value)
            is Int -> buildJsonObject { put("pid", value) }
            else -> JsonNull
        }
        WitnessObs.Absent -> JsonNull
        WitnessObs.Unobserved -> JsonPrimitive("unobserved")
    }

    private val JST: ZoneId = ZoneId.of("Asia/Tokyo")
    private val LINE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
}
