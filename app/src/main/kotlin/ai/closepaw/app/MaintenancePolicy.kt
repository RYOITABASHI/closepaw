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
    data class Started(val pid: Int) : ShizukuStartOutcome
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

        // Strip through the last ") " so spaces and parentheses in comm do not shift starttime.
        const val IDENTITY_PROBE_COMMAND: String =
            "pid=\$(pidof shizuku_server 2>/dev/null); " +
                "case \"\$?:\$pid\" in 1:) echo ABSENT; exit 0;; 0:*) ;; *) echo UNKNOWN; exit 0;; esac; " +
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
        const val EXTRACTED_START_COMMAND: String =
            "{ CLASSPATH=\"\$cp/base.apk\" setsid /system/bin/app_process -Djava.class.path=\"\$cp/base.apk\" " +
                "-Dshizuku.library.path=\"\$lib\" /system/bin --nice-name=shizuku_server " +
                "rikka.shizuku.server.ShizukuService </dev/null >/dev/null 2>&1 8>&- 9>&- & }"

        /**
         * Shared by ClosePaw's H-1 and the layer-2 watchdog: whoever holds this flock (fd 8) is the
         * only one allowed to start a server, and re-checks that none exists after taking it.
         * Released automatically when the holder exits.
         */
        const val START_LOCK_FILE = "/data/local/tmp/closepaw-shizuku-start.lock"

        /** toybox flock has no -w: poll -n for up to 10 s. Sets lk=1 when fd 8 is locked. */
        const val ACQUIRE_START_LOCK: String =
            "lk=0; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do " +
                "flock -n 8 && { lk=1; break; }; sleep 0.5; done"

        /**
         * Re-validates on the device, under the shared start lock, that no server exists, starts
         * one, and reports what happened. Success is judged by a live server pid (and later the
         * binder), never by an exit code. A live server is never killed.
         */
        fun buildHealCommand(authority: String): String =
            "{ $ACQUIRE_START_LOCK; [ \"\$lk\" = 1 ] || { echo $HEAL_ABORT_MARKER; exit 0; }; " +
                "$RESOLVE_INSTALL_FRAGMENT; " +
                "[ -n \"\$lib\" ] || { echo $ROUTE_GONE_MARKER; exit 0; }; " +
                "current=\$($IDENTITY_PROBE_COMMAND) || current=; " +
                "case \"\$current\" in ABSENT) ;; *) echo $HEAL_ABORT_MARKER; exit 0;; esac; " +
                "t0=\$(date '+%m-%d %H:%M:%S.000'); " +
                "${HealWatchdogPlan.startAuthorization(authority, requireActive = true)} || " +
                "{ echo $START_DENIED_MARKER; exit 0; }; " +
                "$EXTRACTED_START_COMMAND; " +
                "sleep 3; pid=\$(pidof shizuku_server 2>/dev/null); " +
                "if [ -n \"\$pid\" ]; then echo \"$STARTED_MARKER \$pid\"; " +
                "elif logcat -b crash -d -T \"\$t0\" 2>/dev/null | grep -qE '$TERMINAL_LINK_SIGNATURE'; " +
                "then echo \"$TERMINAL_LINK_MARKER \$cp\"; " +
                "else echo $DIED_MARKER; fi; } 8>>$START_LOCK_FILE"

        fun parseStartOutcome(output: String): ShizukuStartOutcome {
            val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            if (HEAL_ABORT_MARKER in lines) return ShizukuStartOutcome.IdentityAborted
            if (ROUTE_GONE_MARKER in lines) return ShizukuStartOutcome.RouteGone
            lines.firstOrNull { it.startsWith("$STARTED_MARKER ") }?.let { line ->
                val pid = line.removePrefix("$STARTED_MARKER ").trim().split(Regex("\\s+")).firstOrNull()
                    ?.toIntOrNull()
                return if (pid != null && pid > 0) ShizukuStartOutcome.Started(pid) else ShizukuStartOutcome.Unparsed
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
    SKIP_INTERVAL("interval"),
    SKIP_BUDGET("budget"),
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

internal object SelfRestartPlan {
    const val MIN_INTERVAL_MS = 30 * 60_000L
    const val MAX_PER_DAY = 2
    const val DAY_MS = 24 * 60 * 60_000L
    const val DISPATCHED_MARKER = "SELF_RESTART_DISPATCHED"

    /**
     * [historyWallMs] is persisted wall-clock time because the process does not survive the
     * restart. Entries in the future (clock moved back) count as recent, so a clock jump can
     * only make the gate stricter.
     */
    fun decide(
        activeRuns: Int,
        vdBusy: Boolean,
        adbConnected: Boolean,
        nowWallMs: Long,
        historyWallMs: List<Long>,
    ): SelfRestartDecision {
        val recent = historyWallMs.filter { nowWallMs - it < DAY_MS }
        return when {
            activeRuns > 0 -> SelfRestartDecision.SKIP_ACTIVE_RUNS
            vdBusy -> SelfRestartDecision.SKIP_VD_BUSY
            !adbConnected -> SelfRestartDecision.SKIP_ADB
            recent.any { nowWallMs - it < MIN_INTERVAL_MS } -> SelfRestartDecision.SKIP_INTERVAL
            recent.size >= MAX_PER_DAY -> SelfRestartDecision.SKIP_BUDGET
            else -> SelfRestartDecision.DISPATCH
        }
    }

    fun parseHistory(value: String?): List<Long> =
        value.orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }

    fun appendHistory(history: List<Long>, nowWallMs: Long): String =
        (history.filter { nowWallMs - it < DAY_MS } + nowWallMs).takeLast(MAX_PER_DAY * 2).joinToString(",")

    /**
     * The manual recovery sequence (force-stop, then rebind accessibility), run in a detached shell
     * session so it completes after this process dies. Other accessibility services are preserved;
     * nothing is launched in the foreground.
     */
    fun buildCommand(packageName: String, component: String, aliases: List<String> = emptyList()): String {
        val script = restartScript(packageName, component, aliases)
        // ClosePaw's channel closes the stream as soon as the exit marker arrives, and adbd then
        // hangs up the session. A plain `setsid … &` child can be hit before it has left the
        // session (D1, 2026-11-26). Double fork + nohup (SIGHUP ignored) + a short wait before
        // replying survived every early-close trial on the device.
        return "( nohup setsid sh -c ${shellQuote(script)} </dev/null >/dev/null 2>&1 & ) ; " +
            "sleep 1; echo $DISPATCHED_MARKER"
    }

    /** The bare restart sequence (no detaching); also run in-line by the layer-2 watchdog. */
    fun restartScript(packageName: String, component: String, aliases: List<String> = emptyList()): String {
        val componentPattern = Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.\$]+")
        require(packageName.matches(Regex("[A-Za-z0-9_.]+")))
        require(component.matches(componentPattern) && aliases.all { it.matches(componentPattern) })
        val removals = (listOf(component) + aliases).joinToString(" ") { "-e ${shellQuote(it)}" }
        val key = "enabled_accessibility_services"
        // The pre-stop sleep lets the dispatch reply reach ClosePaw first; starts are latched meanwhile.
        return "sleep 2; am force-stop $packageName; sleep 1; " +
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
    ): String = when {
        binderAlive -> NOT_NEEDED
        healInFlight -> HEAL_IN_FLIGHT
        // The watchdog runs its own shell, so ClosePaw's adb channel is not required here.
        else -> when (val d = SelfRestartPlan.decide(activeRuns, vdBusy, true, nowWallMs, historyWallMs)) {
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
 * Heal layer 2 watchdog: a shell-uid loop, detached like H-3, that restarts a vanished Shizuku
 * server from the extracted libraries and then asks ClosePaw (shell-only `content call`) whether
 * to run the restart sequence itself, so recovery completes without ClosePaw's adb channel.
 * A live server is never killed. One instance at a time (pid file + cmdline check).
 */
internal object HealWatchdogPlan {
    const val NAME = "closepaw-heal-watchdog-v2"
    private const val LEGACY_NAME = "closepaw-heal-watchdog-v1"
    /** A persisting degraded residency state is re-recorded at most this often. */
    const val DEGRADED_RECORD_INTERVAL_MS = 10 * 60_000L
    const val START_METHOD = "authorizeShizukuStart"
    const val REQUIRE_ACTIVE = "maintenance"

    fun startDecision(stopped: Boolean?, requireActive: Boolean): String = when {
        stopped == true -> "stopped"
        stopped == null && requireActive -> "maintenance_inactive"
        else -> ExternalSelfRestartPlan.GO
    }

    fun startAuthorization(authority: String, requireActive: Boolean): String {
        require(authority.matches(Regex("[A-Za-z0-9_.]+")))
        val arg = if (requireActive) " --arg $REQUIRE_ACTIVE" else ""
        return "reply=\$(timeout 5 content call --uri content://$authority --method $START_METHOD$arg 2>/dev/null) && " +
            "[ \"\$reply\" = 'Result: Bundle[{$DECISION_KEY=${ExternalSelfRestartPlan.GO}}]' ]"
    }
    const val PID_FILE = "/data/local/tmp/closepaw-heal-watchdog.pid"
    const val LOG_FILE = "/data/local/tmp/closepaw-heal-watchdog.log"
    /** Held (flock on fd 9) for the watchdog's whole life; a second instance exits at once. */
    const val INSTANCE_LOCK_FILE = "/data/local/tmp/closepaw-heal-watchdog.lock"
    const val LOOP_S = 15
    /** Absent this long before the watchdog starts the server, leaving the first attempt to ClosePaw. */
    const val ABSENT_GRACE_S = 20
    /** Periodic check (in loops) for a live server whose binder never reached ClosePaw. */
    const val CHECK_EVERY_LOOPS = 20
    /**
     * Witness line cadence, in loops (death-evidence bundle W-1, 2026-12-01): one line
     * per [WITNESS_EVERY_LOOPS] × [LOOP_S] = 450 s, i.e. 192 lines/day. A witness line is
     * at most ~48 B (~9 KB/day); with the periodic ask lines (~21 KB/day worst case) the
     * combined stream stays under the 32 KiB the log rotation always retains, so the
     * retained window covers at least 24 h even in the healthy steady state.
     */
    const val WITNESS_EVERY_LOOPS = 30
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
    private const val ATTEMPT_INTERVAL_S = ShizukuHealPlan.MIN_ATTEMPT_INTERVAL_MS / 1_000
    private const val ATTEMPT_WINDOW_S = ATTEMPT_WINDOW_MS / 1_000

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

    /** Read-only residency probe: the same pid-file + cmdline check [launchCommand] performs. */
    fun probeCommand(): String = """
        matches() {
          case "§p" in ''|0|*[!0-9]*) return 1;; esac;
          [ "§(tr '\000' '\n' 2>/dev/null < /proc/§p/cmdline | tail -n 1)" = "§1" ];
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

    fun script(restartScript: String, authority: String): String {
        require(authority.matches(Regex("[A-Za-z0-9_.]+")))
        return """
            {
            flock -n 9 || exit 0;
            PIDF=$PID_FILE; LOG=$LOG_FILE; echo §§ > "§PIDF";
            trim() { if [ "§(wc -c < "§LOG")" -gt 65536 ]; then tail -c 32768 "§LOG" > "§LOG.t" && mv "§LOG.t" "§LOG"; fi; };
            log() { echo "§(date +%s) watchdog_pid=§§ §*" >> "§LOG"; trim; };
            witness() { we=§(date +%s); wup=§(cut -d' ' -f1 /proc/uptime); wup=§{wup%%.*}; sp=§(pidof shizuku_server 2>/dev/null | cut -d' ' -f1); st=; if [ -n "§sp" ]; then st=§(sed -n 's/^.*) //p' "/proc/§sp/stat" 2>/dev/null | awk '{print §20}'); fi; ap=§(pidof adbd 2>/dev/null | cut -d' ' -f1); echo "W §we §{wup:-0} §{sp:-0}:§{st:-0} §{ap:-0} §§" >> "§LOG"; trim; };
            ask() { r=§(timeout 5 content call --uri content://$authority --method $METHOD 2>&1) || r=; last=§(echo "§r" | grep -o '$DECISION_KEY=[a-z_]*' | head -n 1 | cut -d= -f2); case "§r" in 'Result: Bundle[{$DECISION_KEY=${ExternalSelfRestartPlan.GO}}]') log "selfRestart go (§1)"; $restartScript; log "restart sequence done";; 'Result: Bundle[{$DECISION_KEY=${ExternalSelfRestartPlan.NOT_NEEDED}}]') log "binder ready server_pid=§(pidof shizuku_server) (§1)";; *) log "selfRestart §(echo "§r" | grep -o '$DECISION_KEY=[a-z_]*' | head -n 1) (§1)";; esac; };
            retry_ask() { t=0; while :; do ask "§1"; case "§last" in $TRANSIENT_DECISIONS) t=§((t+1)); [ "§t" -ge $RETRY_MAX ] && break; sleep $RETRY_S;; *) break;; esac; done; };
            log "start"; absent_since=; n=0; w=0; next_start=0; attempts=;
            while :; do
              read -r uptime idle < /proc/uptime; now=§{uptime%%.*};
              if pidof shizuku_server >/dev/null 2>&1; then absent_since=;
              elif [ -n "§now" ]; then
                absent_since=§{absent_since:-§now};
                if [ "§((now-absent_since))" -ge $ABSENT_GRACE_S ] && [ "§now" -ge "§next_start" ]; then
                  absent_since=; started=0; recent=; count=0;
                  for at in §attempts; do
                    if [ "§((now-at))" -lt $ATTEMPT_WINDOW_S ]; then recent="§recent §at"; count=§((count+1)); fi;
                  done;
                  attempts=§recent;
                  if [ "§count" -lt ${ShizukuHealPlan.MAX_ATTEMPTS_PER_HOUR} ]; then
                    { ${ShizukuHealPlan.ACQUIRE_START_LOCK}; if [ "§lk" = 1 ]; then
                        ${ShizukuHealPlan.RESOLVE_INSTALL_FRAGMENT};
                        current=§(${ShizukuHealPlan.IDENTITY_PROBE_COMMAND});
                        if [ -n "§lib" ] && [ "§current" = ABSENT ]; then
                          if ${startAuthorization(authority, requireActive = false)}; then
                            read -r uptime idle < /proc/uptime; now=§{uptime%%.*};
                            attempts="§attempts §now"; next_start=§((now+$ATTEMPT_INTERVAL_S));
                            ${ShizukuHealPlan.EXTRACTED_START_COMMAND};
                            sleep 4;
                            server_pid=§(pidof shizuku_server 2>/dev/null);
                            if [ -n "§server_pid" ]; then started=1; log "shizuku started server_pid=§server_pid"; else log "shizuku start failed"; fi;
                          else log "start authorization denied"; fi;
                        else log "start skipped (no extracted libs or server identity not absent)"; fi;
                      else log "start lock busy"; fi; } 8>>${ShizukuHealPlan.START_LOCK_FILE};
                    if [ "§started" = 1 ]; then sleep 6; retry_ask after_start; fi;
                  fi;
                fi;
              fi;
              n=§((n+1)); if [ "§n" -ge $CHECK_EVERY_LOOPS ]; then n=0; if pidof shizuku_server >/dev/null 2>&1; then ask periodic; [ "§last" = ${ExternalSelfRestartPlan.HEAL_IN_FLIGHT} ] && n=${CHECK_EVERY_LOOPS - 1}; fi; fi;
              w=§((w+1)); if [ "§w" -ge $WITNESS_EVERY_LOOPS ]; then w=0; witness; fi;
              sleep $LOOP_S;
            done;
            } 9>>$INSTANCE_LOCK_FILE
        """.trimIndent().replace("\n", " ").replace("§", "$")
    }

    /** Replaces the pre-authorization watchdog, then verifies the PID published under fd 9. */
    fun launchCommand(script: String): String = """
        matches() {
          case "§p" in ''|0|*[!0-9]*) return 1;; esac;
          [ "§(tr '\000' '\n' 2>/dev/null < /proc/§p/cmdline | tail -n 1)" = "§1" ];
        };
        p=§(cat $PID_FILE 2>/dev/null);
        if matches $NAME; then echo "$RUNNING_MARKER §p"; exit 0; fi;
        if matches $LEGACY_NAME; then kill -TERM "§p" || exit 1; fi;
        ( nohup setsid sh -c ${SelfRestartPlan.shellQuote(script)} $NAME </dev/null >/dev/null 2>&1 & );
        for i in 1 2 3; do
          sleep 1; p=§(cat $PID_FILE 2>/dev/null);
          if matches $NAME; then echo "$STARTED_MARKER §p"; exit 0; fi;
        done;
        exit 1
    """.trimIndent().replace("§", "$")
}

/** A process identity that survives pid reuse: pid plus start ticks from /proc/<pid>/stat. */
internal data class WitnessProcess(val pid: Int, val startTicks: Long)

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
) {
    val anyObserved: Boolean
        get() = server !is WitnessObs.Unobserved ||
            watchdog !is WitnessObs.Unobserved ||
            adbd !is WitnessObs.Unobserved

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
 * watchdog and adbd once per pass over the surfaces it already uses, folds the
 * observation into the durable record via [merge], and logs every transition, so the
 * next unexplained death leaves a timeline: if the adbd pid changed across the death
 * window, adbd restarted inside it; if it did not, adbd is cleared. Observation only —
 * nothing here feeds a heal decision.
 */
internal object IdentityWitnessPlan {
    const val FIELD_SERVER = "server"
    const val FIELD_WATCHDOG = "watchdog"
    const val FIELD_ADBD = "adbd"
    const val PROBE_MARKER = "WITNESS"

    /**
     * One probe for all three identities, in the [ShizukuHealPlan.IDENTITY_PROBE_COMMAND]
     * idiom: start ticks are read by stripping through the last ") " so spaces in comm
     * cannot shift the field (field 20 of the remainder = field 22 of /proc/<pid>/stat).
     * A pid whose ticks cannot be read is reported with empty ticks (the parser maps it
     * to [WitnessObs.Unobserved], never to a fabricated identity); the watchdog pid is
     * taken from its pid file and accepted only when the process cmdline ends with the
     * watchdog's name (the residency probe's check), so a stale pid file or a recycled
     * pid reads as absent rather than as a live stranger.
     */
    val PROBE_COMMAND: String =
        "sp=\$(pidof shizuku_server 2>/dev/null | cut -d' ' -f1); " +
            "case \"\$sp\" in ''|0|*[!0-9]*) sp=;; esac; " +
            "st=; if [ -n \"\$sp\" ]; then " +
            "st=\$(sed -n 's/^.*) //p' \"/proc/\$sp/stat\" 2>/dev/null | awk '{print \$20}'); " +
            "case \"\$st\" in ''|*[!0-9]*) st=;; esac; fi; " +
            "wp=\$(cat ${HealWatchdogPlan.PID_FILE} 2>/dev/null); " +
            "case \"\$wp\" in ''|0|*[!0-9]*) wp=;; esac; " +
            "if [ -n \"\$wp\" ]; then " +
            "wn=\$(tr '\\000' '\\n' 2>/dev/null < \"/proc/\$wp/cmdline\" | tail -n 1); " +
            "[ \"\$wn\" = \"${HealWatchdogPlan.NAME}\" ] || wp=; fi; " +
            "wt=; if [ -n \"\$wp\" ]; then " +
            "wt=\$(sed -n 's/^.*) //p' \"/proc/\$wp/stat\" 2>/dev/null | awk '{print \$20}'); " +
            "case \"\$wt\" in ''|*[!0-9]*) wt=;; esac; fi; " +
            "if [ -z \"\$wt\" ]; then wp=; fi; " +
            "ap=\$(pidof adbd 2>/dev/null | cut -d' ' -f1); " +
            "case \"\$ap\" in ''|0|*[!0-9]*) ap=;; esac; " +
            "echo \"$PROBE_MARKER srv=\$sp:\$st wd=\$wp:\$wt adbd=\$ap\""

    /** Parses one probe output; null when the marker line is missing or malformed. */
    fun parseProbe(output: String): WitnessObservation? {
        val line = output.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("$PROBE_MARKER ") } ?: return null
        val fields = line.removePrefix("$PROBE_MARKER ").split(' ').mapNotNull { token ->
            val i = token.indexOf('=')
            if (i <= 0) null else token.substring(0, i) to token.substring(i + 1)
        }.toMap()
        if (fields.keys != setOf("srv", "wd", "adbd")) return null
        return WitnessObservation(
            server = parseProcess(fields.getValue("srv")),
            watchdog = parseProcess(fields.getValue("wd")),
            adbd = parsePid(fields.getValue("adbd")),
        )
    }

    private fun parseProcess(value: String): WitnessObs<WitnessProcess> {
        val pidPart = value.substringBefore(':')
        if (pidPart.isEmpty()) return WitnessObs.Absent
        val pid = pidPart.toIntOrNull()?.takeIf { it > 0 } ?: return WitnessObs.Unobserved
        val ticks = value.substringAfter(':', "").toLongOrNull()?.takeIf { it >= 0 }
            ?: return WitnessObs.Unobserved
        return WitnessObs.Seen(WitnessProcess(pid, ticks))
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
        val merged = WitnessRecord(
            server = fold(FIELD_SERVER, record.server, observation.server),
            watchdog = fold(FIELD_WATCHDOG, record.watchdog, observation.watchdog),
            adbd = fold(FIELD_ADBD, record.adbd, observation.adbd),
            observedAtMs = if (observation.anyObserved) nowMs else record.observedAtMs,
        )
        return merged to transitions
    }

    fun encodeRecord(record: WitnessRecord): String = buildJsonObject {
        put(FIELD_SERVER, encodeObs(record.server) { process ->
            buildJsonObject {
                put("pid", process.pid)
                put("startTicks", process.startTicks)
            }
        })
        put(FIELD_WATCHDOG, encodeObs(record.watchdog) { process ->
            buildJsonObject {
                put("pid", process.pid)
                put("startTicks", process.startTicks)
            }
        })
        put(FIELD_ADBD, encodeObs(record.adbd) { pid -> buildJsonObject { put("pid", pid) } })
        put("observedAtMs", record.observedAtMs)
    }.toString()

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
            observedAtMs = root["observedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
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

    private fun decodeProcessObs(element: JsonElement?): WitnessObs<WitnessProcess> {
        val obj = element as? JsonObject ?: return WitnessObs.Unobserved
        return when (obj["state"]?.jsonPrimitive?.contentOrNull) {
            "seen" -> {
                val value = obj["value"] as? JsonObject ?: return WitnessObs.Unobserved
                val pid = value["pid"]?.jsonPrimitive?.longOrNull
                    ?.takeIf { it > 0 && it <= Int.MAX_VALUE }?.toInt()
                val ticks = value["startTicks"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 }
                if (pid != null && ticks != null) {
                    WitnessObs.Seen(WitnessProcess(pid, ticks))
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
            is WitnessProcess -> buildJsonObject {
                put("pid", value.pid)
                put("startTicks", value.startTicks)
            }
            is Int -> buildJsonObject { put("pid", value) }
            else -> JsonNull
        }
        WitnessObs.Absent -> JsonNull
        WitnessObs.Unobserved -> JsonPrimitive("unobserved")
    }

    private val JST: ZoneId = ZoneId.of("Asia/Tokyo")
    private val LINE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
}
