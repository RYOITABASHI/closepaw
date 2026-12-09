package ai.closepaw.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Item 1 (recurrence-prevention bundle, 2026-12-09): how a Shizuku server death relates to adbd.
 *
 * - [CO_DEATH]: the server died together with an adbd restart (init tears down adbd's whole
 *   service cgroup, and a server started over adb lives in it — 2026-12-08: cgroup
 *   `/system/uid_0/pid_25359`, three deaths, each at an adbd restart). Such a death says nothing
 *   about the server or about ClosePaw, so it must not consume the F2 self-restart budget.
 * - [ORDINARY]: adbd was observed unchanged across the death; the death is the server's own.
 * - [UNKNOWN]: the evidence cannot decide. Fail-safe: treated exactly like a pre-item-1 death
 *   (consumes the F2 budget).
 */
internal enum class ShizukuDeathClass(val wire: String) {
    CO_DEATH("co_death"),
    ORDINARY("ordinary"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun fromWire(value: String?): ShizukuDeathClass? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * What the witness knew about one server death. All `*UptimeMs` values are CLOCK_BOOTTIME
 * milliseconds, i.e. `SystemClock.elapsedRealtime()`; `startTicks` are /proc/<pid>/stat field 22,
 * clock ticks since boot on the same clock (the kernel derives them from the task's boot-based
 * start time, which includes suspend — the same base as elapsedRealtime).
 *
 * @property lastServer the server identity last seen alive (W-2 record), incl. its cgroup line.
 * @property adbdBefore adbd identity last seen while that server was alive; null if never seen.
 * @property adbdAfter adbd as observed by a witness pass after the death.
 * @property serverAliveUptimeMs last moment the server was known alive; null if unknown (no
 *   timing evidence then). A value later than [deathDetectedUptimeMs] or [nowUptimeMs] is
 *   treated as stale (e.g. from a previous boot) and ignored.
 * @property deathDetectedUptimeMs first moment the death was known (binder-dead listener or the
 *   witness pass that saw the server gone, whichever was earlier).
 * @property clkTck USER_HZ of /proc start ticks; 100 on every Android kernel we ship to, but a
 *   parameter so the conversion is never silently baked in.
 */
internal data class CoDeathInput(
    val lastServer: WitnessProcess,
    val adbdBefore: WitnessProcess?,
    val adbdAfter: WitnessObs<WitnessProcess>,
    val serverAliveUptimeMs: Long?,
    val deathDetectedUptimeMs: Long,
    val deathDetectedAtWallMs: Long,
    val nowUptimeMs: Long,
    val clkTck: Long = CoDeathPolicy.DEFAULT_CLK_TCK,
)

/**
 * The class plus every fact it was derived from; journaled verbatim ("death_evidence") and
 * persisted so trySelfRestart and the heartbeat can read it back.
 *
 * @property adbdEpoch for [ShizukuDeathClass.CO_DEATH] only: the adbd lifetime the co-death
 *   restarts are charged to — the new adbd `"<pid>:<startTicks>"` when it was seen, otherwise
 *   `"after:<oldPid>:<oldTicks>"` (the adbd generation that follows the dead one).
 * @property final false while the class may still sharpen (adbd not yet observed after the
 *   death); the caller re-classifies until [CoDeathPolicy.RECLASSIFY_WINDOW_MS] has passed.
 */
internal data class CoDeathEvidence(
    val deathClass: ShizukuDeathClass,
    val reason: String,
    val deathDetectedAtWallMs: Long,
    val deathDetectedUptimeMs: Long,
    val serverPid: Int,
    val serverStartTicks: Long,
    val serverCgroup: String?,
    val cgroupOwnerPid: Int?,
    val adbdBefore: String?,
    val adbdAfter: String,
    val adbdAfterStartUptimeMs: Long?,
    val windowStartUptimeMs: Long?,
    val windowEndUptimeMs: Long,
    val clkTck: Long,
    val adbdEpoch: String?,
    val final: Boolean,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("class", deathClass.wire)
        put("reason", reason)
        put("detected_at_ms", deathDetectedAtWallMs)
        put("detected_uptime_ms", deathDetectedUptimeMs)
        put("server_pid", serverPid)
        put("server_start_ticks", serverStartTicks)
        serverCgroup?.let { put("server_cgroup", it) }
        cgroupOwnerPid?.let { put("cgroup_owner_pid", it) }
        adbdBefore?.let { put("adbd_before", it) }
        put("adbd_after", adbdAfter)
        adbdAfterStartUptimeMs?.let { put("adbd_after_start_uptime_ms", it) }
        windowStartUptimeMs?.let { put("window_start_uptime_ms", it) }
        put("window_end_uptime_ms", windowEndUptimeMs)
        put("clk_tck", clkTck)
        adbdEpoch?.let { put("adbd_epoch", it) }
        put("final", final)
    }

    /** Compact one-line JSON object; the journal and the prefs record use the same text. */
    fun encode(): String = toJson().toString()

    companion object {
        /** Null for anything that is not a complete record (blank, foreign, corrupted). */
        fun decode(text: String?): CoDeathEvidence? {
            if (text.isNullOrBlank()) return null
            return try {
                val o = Json.parseToJsonElement(text).jsonObject
                fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                fun long(k: String) = (o[k] as? JsonPrimitive)?.longOrNull
                CoDeathEvidence(
                    deathClass = ShizukuDeathClass.fromWire(str("class")) ?: return null,
                    reason = str("reason") ?: return null,
                    deathDetectedAtWallMs = long("detected_at_ms") ?: return null,
                    deathDetectedUptimeMs = long("detected_uptime_ms") ?: return null,
                    serverPid = (o["server_pid"] as? JsonPrimitive)?.intOrNull ?: return null,
                    serverStartTicks = long("server_start_ticks") ?: return null,
                    serverCgroup = str("server_cgroup"),
                    cgroupOwnerPid = (o["cgroup_owner_pid"] as? JsonPrimitive)?.intOrNull,
                    adbdBefore = str("adbd_before"),
                    adbdAfter = str("adbd_after") ?: return null,
                    adbdAfterStartUptimeMs = long("adbd_after_start_uptime_ms"),
                    windowStartUptimeMs = long("window_start_uptime_ms"),
                    windowEndUptimeMs = long("window_end_uptime_ms") ?: return null,
                    clkTck = long("clk_tck") ?: return null,
                    adbdEpoch = str("adbd_epoch"),
                    final = (o["final"] as? JsonPrimitive)?.booleanOrNull ?: return null,
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}

internal object CoDeathPolicy {
    const val DEFAULT_CLK_TCK = 100L

    /**
     * Probe skew allowed BEFORE the last moment the server was known alive. In a co-death the old
     * adbd is alive while the server is (they die together), so its successor cannot start before
     * [CoDeathInput.serverAliveUptimeMs]; the slack only absorbs the few hundred ms a witness
     * probe takes between sampling the server and adbd, plus 1/CLK_TCK rounding.
     */
    const val WINDOW_LOWER_SLACK_MS = 2_000L

    /**
     * Allowed delay between the death being detected and the new adbd's start. init restarts a
     * crashed or killed service no sooner than its `restart_period` (default 5 s), and a
     * `ctl.restart` / USB-function change relaunches it within a second or two; 30 s covers both
     * with margin while staying far below the 5 min self-restart spacing, so a later, unrelated
     * adbd restart (e.g. our own trust repair minutes afterwards) is not attributed.
     */
    const val WINDOW_UPPER_SLACK_MS = 30_000L

    /**
     * Timing evidence alone is accepted only when the server's death is localized to at most this
     * long (recovery passes run every 30 s; the binder-dead listener is near-instant). A wider
     * window (surfaces down for minutes) cannot tell a co-death from coincidence; cgroup evidence
     * still can.
     */
    const val MAX_TIMING_WINDOW_MS = 5 * 60_000L

    /**
     * A provisional (adbd not yet seen after the death) UNKNOWN is re-evaluated on each witness
     * pass for this long after detection, then frozen. Ten minutes covers an adb reconnect after
     * an adbd restart (pairing-free reconnects take seconds; trust repair up to a few minutes).
     */
    const val RECLASSIFY_WINDOW_MS = 10 * 60_000L

    /** Co-death self-restarts allowed per adbd epoch (one adbd restart event). */
    const val MAX_PER_ADBD_EPOCH = 2

    /**
     * Review D7: a separate, generous 24 h backstop for co-death self-restarts (counted only from
     * the co-death history, never from the F2 history). A flapping adbd (a new epoch per restart)
     * could otherwise allow a regeneration every [SelfRestartPlan.MIN_INTERVAL_MS] indefinitely;
     * 24 per day is far above the 12-08 day (3 co-deaths) and still bounded.
     */
    const val MAX_CODEATH_PER_DAY = 24

    /**
     * A death record applies to a self-restart incident only when it was detected no earlier than
     * this before the incident started (incidents open on the first recovery pass after the
     * detach, ≤ 30 s later plus pass duration). Older records belong to an earlier incident.
     */
    const val INCIDENT_LINK_SLACK_MS = 5 * 60_000L

    private val CGROUP_OWNER = Regex("""/pid_(\d+)/?$""")

    /** The pid named by the final `pid_<n>` component of a cgroup line or path, if any. */
    fun cgroupOwnerPid(cgroup: String?): Int? {
        val path = cgroup?.trim()?.substringAfterLast(':') ?: return null
        return CGROUP_OWNER.find(path)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    /** /proc start ticks → CLOCK_BOOTTIME ms. Floors, like the kernel's own tick conversion. */
    fun ticksToUptimeMs(ticks: Long, clkTck: Long): Long {
        require(clkTck > 0) { "clkTck must be positive" }
        return ticks / clkTck * 1_000L + (ticks % clkTck) * 1_000L / clkTck
    }

    fun classify(input: CoDeathInput): CoDeathEvidence {
        val server = input.lastServer
        val ownerPid = cgroupOwnerPid(server.cgroup)
        val serverStartMs = ticksToUptimeMs(server.startTicks, input.clkTck)
        val before = input.adbdBefore
        val after = (input.adbdAfter as? WitnessObs.Seen)?.value
        val afterStartMs = after?.let { ticksToUptimeMs(it.startTicks, input.clkTck) }
        val windowStart = input.serverAliveUptimeMs?.takeIf {
            it >= 0 && it <= input.deathDetectedUptimeMs && it <= input.nowUptimeMs
        }
        fun evidence(cls: ShizukuDeathClass, reason: String, final: Boolean, epoch: String? = null) =
            CoDeathEvidence(
                deathClass = cls,
                reason = reason,
                deathDetectedAtWallMs = input.deathDetectedAtWallMs,
                deathDetectedUptimeMs = input.deathDetectedUptimeMs,
                serverPid = server.pid,
                serverStartTicks = server.startTicks,
                serverCgroup = server.cgroup,
                cgroupOwnerPid = ownerPid,
                adbdBefore = before?.let(::identity),
                adbdAfter = when (val obs = input.adbdAfter) {
                    is WitnessObs.Seen -> identity(obs.value)
                    WitnessObs.Absent -> "absent"
                    WitnessObs.Unobserved -> "unobserved"
                },
                adbdAfterStartUptimeMs = afterStartMs,
                windowStartUptimeMs = windowStart,
                windowEndUptimeMs = input.deathDetectedUptimeMs,
                clkTck = input.clkTck,
                adbdEpoch = epoch,
                final = final,
            )

        // A boot boundary between the observations makes every tick comparison meaningless.
        if (serverStartMs > input.nowUptimeMs || input.deathDetectedUptimeMs > input.nowUptimeMs ||
            (after != null && before != null && after.startTicks < before.startTicks) ||
            (afterStartMs != null && afterStartMs > input.nowUptimeMs)
        ) return evidence(ShizukuDeathClass.UNKNOWN, "clock_discontinuity", final = true)

        // The cgroup names the adbd that was alive with the server and is now replaced.
        val cgroupLink = before != null && ownerPid == before.pid
        when (input.adbdAfter) {
            WitnessObs.Unobserved -> return evidence(ShizukuDeathClass.UNKNOWN, "adbd_unobserved", final = false)
            WitnessObs.Absent -> return if (cgroupLink) {
                evidence(ShizukuDeathClass.CO_DEATH, "cgroup_owner_adbd_gone", final = true,
                    epoch = "after:${identity(checkNotNull(before))}")
            } else {
                evidence(ShizukuDeathClass.UNKNOWN, "adbd_absent", final = false)
            }
            is WitnessObs.Seen -> Unit
        }
        val now = checkNotNull(after)
        val nowStartMs = checkNotNull(afterStartMs)
        if (before != null && before.pid == now.pid && before.startTicks == now.startTicks) {
            return evidence(ShizukuDeathClass.ORDINARY, "adbd_unchanged", final = true)
        }
        if (now.startTicks <= server.startTicks) {
            // The adbd alive now was alive for the server's whole life, so it did not restart at
            // the death. With a different stored adbd the record is self-contradictory.
            return if (before == null) {
                evidence(ShizukuDeathClass.ORDINARY, "adbd_predates_server", final = true)
            } else {
                evidence(ShizukuDeathClass.UNKNOWN, "adbd_inconsistent", final = true)
            }
        }
        // adbd restarted after the server started.
        val timingLink = windowStart != null &&
            input.deathDetectedUptimeMs - windowStart <= MAX_TIMING_WINDOW_MS &&
            nowStartMs >= windowStart - WINDOW_LOWER_SLACK_MS &&
            nowStartMs <= input.deathDetectedUptimeMs + WINDOW_UPPER_SLACK_MS
        return when {
            cgroupLink -> evidence(ShizukuDeathClass.CO_DEATH, "cgroup_owner_adbd_replaced", true, identity(now))
            timingLink -> evidence(ShizukuDeathClass.CO_DEATH, "adbd_restart_in_window", true, identity(now))
            else -> evidence(ShizukuDeathClass.UNKNOWN, "adbd_changed_unlinked", final = true)
        }
    }

    /** Whether a stored provisional record should be classified again on this pass. */
    fun shouldReclassify(evidence: CoDeathEvidence, nowUptimeMs: Long): Boolean =
        !evidence.final && nowUptimeMs >= evidence.deathDetectedUptimeMs &&
            nowUptimeMs - evidence.deathDetectedUptimeMs < RECLASSIFY_WINDOW_MS

    /**
     * Re-runs [classify] for a stored provisional record with a fresh adbd observation; the
     * record's own facts (server, previous adbd, window, clock rate) are reused unchanged.
     * Returns [evidence] itself when it is not eligible ([shouldReclassify]) or the observation
     * is still [WitnessObs.Unobserved].
     */
    fun reclassify(
        evidence: CoDeathEvidence,
        adbdAfter: WitnessObs<WitnessProcess>,
        nowUptimeMs: Long,
    ): CoDeathEvidence {
        if (!shouldReclassify(evidence, nowUptimeMs) || adbdAfter is WitnessObs.Unobserved) return evidence
        return classify(
            CoDeathInput(
                lastServer = WitnessProcess(evidence.serverPid, evidence.serverStartTicks, cgroup = evidence.serverCgroup),
                adbdBefore = evidence.adbdBefore?.let(::parseIdentity),
                adbdAfter = adbdAfter,
                serverAliveUptimeMs = evidence.windowStartUptimeMs,
                deathDetectedUptimeMs = evidence.deathDetectedUptimeMs,
                deathDetectedAtWallMs = evidence.deathDetectedAtWallMs,
                nowUptimeMs = nowUptimeMs,
                clkTck = evidence.clkTck,
            ),
        )
    }

    /** Inverse of [identity]; null for anything else. */
    fun parseIdentity(value: String): WitnessProcess? {
        val pid = value.substringBefore(':', "").toIntOrNull()?.takeIf { it > 0 } ?: return null
        val ticks = value.substringAfter(':', "").toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return WitnessProcess(pid, ticks)
    }

    /**
     * The class trySelfRestart passes to [SelfRestartPlan.decide]: the latest death's class when
     * that death belongs to the current incident, else [ShizukuDeathClass.UNKNOWN] (old rules).
     */
    fun applicableClass(evidence: CoDeathEvidence?, incidentStartedAtWallMs: Long): ShizukuDeathClass =
        evidence?.takeIf { it.deathDetectedAtWallMs >= incidentStartedAtWallMs - INCIDENT_LINK_SLACK_MS }
            ?.deathClass ?: ShizukuDeathClass.UNKNOWN

    fun identity(process: WitnessProcess): String = "${process.pid}:${process.startTicks}"
}

/**
 * Co-death dispatch history, kept apart from the F2 history (`selfRestartHistory`) so co-deaths
 * never reach the 6/24h backstop. Wire form: `"<wallMs>@<epoch>,..."`.
 */
internal object CoDeathHistory {
    data class Entry(val atWallMs: Long, val epoch: String)

    /**
     * Must stay above [CoDeathPolicy.MAX_CODEATH_PER_DAY] (review D7) or the 24 h co-death count
     * could never reach the cap.
     */
    const val MAX_RETAINED = 2 * CoDeathPolicy.MAX_CODEATH_PER_DAY
    private val EPOCH = Regex("[A-Za-z0-9:?_.-]{1,64}")

    fun parse(value: String?): List<Entry> = value.orEmpty().split(',').mapNotNull { token ->
        val at = token.substringBefore('@', "").trim().toLongOrNull() ?: return@mapNotNull null
        val epoch = token.substringAfter('@', "").trim().takeIf { EPOCH.matches(it) } ?: return@mapNotNull null
        Entry(at, epoch)
    }

    /** Same rule as [SelfRestartPlan.recentHistory]: future entries count as recent. */
    fun recent(history: List<Entry>, nowWallMs: Long): List<Entry> =
        history.filter { nowWallMs - it.atWallMs < SelfRestartPlan.DAY_MS }

    fun countForEpoch(history: List<Entry>, epoch: String?): Int =
        if (epoch == null) 0 else history.count { it.epoch == epoch }

    /** Keeps the last day plus every entry of [epoch] (so its cap cannot age out), bounded. */
    fun append(history: List<Entry>, nowWallMs: Long, epoch: String): String {
        require(EPOCH.matches(epoch)) { "bad epoch" }
        val kept = history.filter { nowWallMs - it.atWallMs < SelfRestartPlan.DAY_MS || it.epoch == epoch }
        return (kept + Entry(nowWallMs, epoch)).takeLast(MAX_RETAINED)
            .joinToString(",") { "${it.atWallMs}@${it.epoch}" }
    }
}

/** A co-death dispatch keeps the spacing anchor but does not spend an incident attempt. */
internal fun SelfRestartIncident.coDeathDispatched(nowWallMs: Long): SelfRestartIncident =
    copy(lastDispatchWallMs = nowWallMs)
