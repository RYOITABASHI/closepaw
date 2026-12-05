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

/** One trigger-context event in the death witness ring (design §3.1). */
internal data class DeathRingEvent(
    val atMs: Long,
    val uptimeS: Long,
    val kind: String,
    val detail: String,
)

/** The two global settings read at the moment of death (design §3.2). */
internal data class DeathSettings(
    val adbWifiEnabled: String?,
    val adbEnabled: String?,
)

/** Connectivity at the moment of death; [ssid] is null whenever it cannot be obtained. */
internal data class DeathWifiState(
    val connected: Boolean,
    val transport: String?,
    val ssid: String?,
    val validated: Boolean?,
)

internal data class DeathLaunchEvidence(val waitStatus: String?, val stderr: String?)

/** Post-recovery evidence merged into a snapshot (design §3.3). */
internal data class DeathHarvest(
    val harvestedAtMs: Long,
    val logcatLines: List<String>,
    val server: WitnessObs<WitnessProcess>,
    val adbd: WitnessObs<WitnessProcess>,
    val serverCgroup: String?,
    val adbdCgroup: String?,
    val wifiRecLines: List<String>,
    val launch: DeathLaunchEvidence? = null,
)

/**
 * What captured a snapshot. [BINDER_DEAD] records a binder lifecycle signal, which may
 * occur even while the server process continues. [INSURANCE] is the recovery-pass
 * fallback. [IDENTITY_TRANSITION] preserves the interval of a witnessed process change.
 */
internal enum class DeathTrigger(val wire: String) {
    BINDER_DEAD("binder_dead"),
    INSURANCE("insurance"),
    IDENTITY_TRANSITION("identity_transition"),
    ;

    companion object {
        /** Unknown or missing (pre-trigger files) read as a real death: the fail-safe side. */
        fun fromWire(value: String?): DeathTrigger = entries.firstOrNull { it.wire == value } ?: BINDER_DEAD
    }
}

/** How a new capture relates to the newest stored snapshot (dedupe window). */
internal enum class DeathCaptureAction { CAPTURE, SKIP, UPGRADE_TO_DEATH }

/** One stored snapshot file as retention sees it. */
internal data class DeathRetentionEntry(val fileName: String, val detectedAtMs: Long, val protected: Boolean)

/** A death snapshot: assembled at detection, completed by the post-recovery harvest. */
internal data class DeathSnapshot(
    val detectedAtMs: Long,
    val detectedUptimeS: Long,
    val lastServer: WitnessObs<WitnessProcess>,
    val lastWatchdog: WitnessObs<WitnessProcess>,
    val lastAdbd: WitnessObs<Int>,
    val settingsNow: DeathSettings,
    val wifiNow: DeathWifiState,
    val ringTail: List<DeathRingEvent>,
    val pendingHarvest: Boolean,
    val harvest: DeathHarvest? = null,
    val trigger: DeathTrigger = DeathTrigger.BINDER_DEAD,
    /** When the completed snapshot was staged where the VM collects it; null until then. */
    val stagedAtMs: Long? = null,
    val lastAdbdIdentity: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
    val lastSystemServer: WitnessObs<WitnessProcess> = WitnessObs.Unobserved,
    val preRecoveryLogcat: List<String> = emptyList(),
    val preRecoveryCapturedAtMs: Long? = null,
    val preRecoveryLaunch: DeathLaunchEvidence? = null,
)

/**
 * Death-evidence witness W-3 (bundle B, 2026-12-03): the pure half. The app process
 * survives the cgroup kill that takes the Shizuku server and adbd down together, so it
 * keeps an event-driven ring of trigger context (network, settings writes, binder
 * death), assembles a snapshot the moment the binder dies, and — once a shell surface
 * returns — harvests the post-mortem evidence (logcat window, new identities and
 * cgroups, dumpsys wifi rec window) into it. Observation only: nothing here feeds a
 * heal decision. All parsing/assembly lives here so it is JVM-testable; the store and
 * the Android wiring are thin shells around it.
 */
internal object DeathWitnessPlan {
    const val KIND_WIFI_LOST = "net_wifi_lost"
    const val KIND_WIFI_AVAILABLE = "net_wifi_available"
    const val KIND_CELL_LOST = "net_cell_lost"
    const val KIND_CELL_AVAILABLE = "net_cell_available"
    const val KIND_SETTING_ADB_WIFI = "setting_adb_wifi"
    const val KIND_SETTING_ADB_ENABLED = "setting_adb_enabled"
    const val KIND_BINDER_DEAD = "binder_dead"
    const val KIND_BINDER_ALIVE = "binder_alive"
    const val KIND_SERVER_IDENTITY = "server_identity"
    const val KIND_WATCHDOG_IDENTITY = "watchdog_identity"
    const val KIND_ADBD_IDENTITY = "adbd_identity"
    const val KIND_SYSTEM_SERVER_IDENTITY = "system_server_identity"

    const val ADB_ENABLED_KEY = "adb_enabled"

    /** Ring tail kept in a snapshot: the 10 minutes before death, at most 100 events. */
    const val RING_TAIL_WINDOW_MS = 10 * 60_000L
    const val RING_TAIL_MAX_EVENTS = 100

    const val EVENTS_MAX_BYTES = 128 * 1024
    const val EVENTS_KEEP_BYTES = 64 * 1024
    const val SNAPSHOTS_KEPT = 3

    private const val SPOOL_MAX_LINES = 400
    private const val SPOOL_MAX_BYTES = 24 * 1024
    const val HARVEST_LOGCAT_MAX_LINES = 200
    const val HARVEST_LOGCAT_MAX_BYTES = 64 * 1024
    const val HARVEST_WIFI_MAX_LINES = 200
    /** Logcat is harvested from 5 minutes before death; wifi recs from ±15 minutes. */
    const val HARVEST_LOGCAT_BEFORE_MS = 5 * 60_000L
    const val HARVEST_WIFI_WINDOW_MS = 15 * 60_000L

    const val STAGE_DIR = "/data/local/tmp/closepaw-death-witness"

    private const val SECTION_LOGCAT = "===DEATH_LOGCAT==="
    private const val SECTION_IDENT = "===DEATH_IDENT==="
    private const val SECTION_WIFI = "===DEATH_WIFI==="
    private const val SECTION_LAUNCH = "===DEATH_LAUNCH==="
    private const val LAUNCH_STDERR_BYTES = 8 * 1024
    private const val LAUNCH_STATUS_BYTES = 2 * 1024

    // ---- Ring events: JSONL encode/decode ------------------------------------

    fun encodeEvent(event: DeathRingEvent): String = buildJsonObject {
        put("at", Instant.ofEpochMilli(event.atMs).atZone(JST).format(LINE_TIME_FORMAT))
        put("atMs", event.atMs)
        put("uptimeS", event.uptimeS)
        put("kind", event.kind)
        put("detail", event.detail)
    }.toString()

    /** Decodes one ring line; null when malformed (a corrupt line never poisons the ring). */
    fun decodeEvent(line: String): DeathRingEvent? {
        val root = try {
            Json.parseToJsonElement(line).jsonObject
        } catch (e: Exception) {
            return null
        }
        val atMs = root["atMs"]?.jsonPrimitive?.longOrNull ?: return null
        val kind = root["kind"]?.jsonPrimitive?.contentOrNull ?: return null
        return DeathRingEvent(
            atMs = atMs,
            uptimeS = root["uptimeS"]?.jsonPrimitive?.longOrNull ?: 0L,
            kind = kind,
            detail = root["detail"]?.jsonPrimitive?.contentOrNull ?: "",
        )
    }

    fun decodeEvents(text: String): List<DeathRingEvent> =
        text.lineSequence().mapNotNull { line -> line.takeIf { it.isNotBlank() }?.let { decodeEvent(it) } }.toList()

    /**
     * The W-2 trim policy, sized for the ring: once [bytes] passes [maxBytes], keep the
     * newest [keepBytes], aligned forward to a line boundary so no partial line survives.
     */
    fun trimmedBytes(bytes: ByteArray, maxBytes: Int = EVENTS_MAX_BYTES, keepBytes: Int = EVENTS_KEEP_BYTES): ByteArray {
        if (bytes.size <= maxBytes) return bytes
        var start = bytes.size - keepBytes
        while (start < bytes.size && bytes[start] != NEWLINE) start++
        if (start < bytes.size) start++
        return bytes.copyOfRange(start, bytes.size)
    }

    // ---- Snapshot assembly / encode / decode ---------------------------------

    /** Events in [death − 10 min, death], newest last, capped at [RING_TAIL_MAX_EVENTS]. */
    fun ringTail(ring: List<DeathRingEvent>, detectedAtMs: Long): List<DeathRingEvent> =
        ring.filter { it.atMs in (detectedAtMs - RING_TAIL_WINDOW_MS)..detectedAtMs }
            .takeLast(RING_TAIL_MAX_EVENTS)

    fun assemble(
        detectedAtMs: Long,
        detectedUptimeS: Long,
        lastSeen: WitnessRecord,
        settings: DeathSettings,
        wifi: DeathWifiState,
        ring: List<DeathRingEvent>,
        trigger: DeathTrigger = DeathTrigger.BINDER_DEAD,
        logcatSpool: List<String> = emptyList(),
    ): DeathSnapshot = DeathSnapshot(
        detectedAtMs = detectedAtMs,
        detectedUptimeS = detectedUptimeS,
        lastServer = lastSeen.server,
        lastWatchdog = lastSeen.watchdog,
        lastAdbd = lastSeen.adbd,
        settingsNow = settings,
        wifiNow = wifi,
        ringTail = ringTail(ring, detectedAtMs),
        pendingHarvest = true,
        trigger = trigger,
        lastAdbdIdentity = lastSeen.adbdIdentity,
        lastSystemServer = lastSeen.systemServer,
        preRecoveryLogcat = mergeLogcatSpool(emptyList(), logcatSpool, detectedAtMs),
    )

    fun completeHarvest(snapshot: DeathSnapshot, harvest: DeathHarvest): DeathSnapshot =
        snapshot.copy(pendingHarvest = false, harvest = harvest)

    fun encodeSnapshot(snapshot: DeathSnapshot): String = buildJsonObject {
        put("detectedAtMs", snapshot.detectedAtMs)
        put("detectedUptimeS", snapshot.detectedUptimeS)
        put("lastServer", encodeProcessObs(snapshot.lastServer))
        put("lastWatchdog", encodeProcessObs(snapshot.lastWatchdog))
        put("lastAdbd", encodePidObs(snapshot.lastAdbd))
        put("lastAdbdIdentity", IdentityWitnessPlan.encodeProcessObs(snapshot.lastAdbdIdentity))
        put("lastSystemServer", IdentityWitnessPlan.encodeProcessObs(snapshot.lastSystemServer))
        put("preRecoveryLogcat", kotlinx.serialization.json.JsonArray(snapshot.preRecoveryLogcat.map(::JsonPrimitive)))
        put("preRecoveryCapturedAtMs", snapshot.preRecoveryCapturedAtMs?.let(::JsonPrimitive) ?: JsonNull)
        put("preRecoveryLaunch", snapshot.preRecoveryLaunch?.let(::encodeLaunch) ?: JsonNull)
        put("attribution", buildJsonObject {
            put("status", "unresolved")
            val missing = buildList {
                if (snapshot.preRecoveryLogcat.isEmpty()) add("pre_recovery_logcat_window")
                if (snapshot.lastServer !is WitnessObs.Seen) add("last_server_identity")
                if (snapshot.lastWatchdog !is WitnessObs.Seen) add("last_watchdog_identity")
                if (snapshot.lastAdbdIdentity !is WitnessObs.Seen) add("last_adbd_start_ticks")
                if (snapshot.lastSystemServer !is WitnessObs.Seen) add("last_system_server_identity")
                if (snapshot.harvest == null) add("post_detection_harvest")
                if (snapshot.preRecoveryLaunch?.waitStatus == null && snapshot.harvest?.launch?.waitStatus == null) {
                    add("supervised_launch_wait_status")
                }
                add("verified_exit_cause")
            }
            put("missingEvidence", kotlinx.serialization.json.JsonArray(missing.map(::JsonPrimitive)))
        })
        put("settingsNow", buildJsonObject {
            put("adbWifiEnabled", snapshot.settingsNow.adbWifiEnabled?.let(::JsonPrimitive) ?: JsonNull)
            put("adbEnabled", snapshot.settingsNow.adbEnabled?.let(::JsonPrimitive) ?: JsonNull)
        })
        put("wifiNow", buildJsonObject {
            put("connected", snapshot.wifiNow.connected)
            put("transport", snapshot.wifiNow.transport?.let(::JsonPrimitive) ?: JsonNull)
            put("ssid", snapshot.wifiNow.ssid?.let(::JsonPrimitive) ?: JsonNull)
            put("validated", snapshot.wifiNow.validated?.let(::JsonPrimitive) ?: JsonNull)
        })
        put("ringTail", kotlinx.serialization.json.JsonArray(snapshot.ringTail.map { Json.parseToJsonElement(encodeEvent(it)) }))
        put("pendingHarvest", snapshot.pendingHarvest)
        put("harvest", snapshot.harvest?.let { encodeHarvest(it) } ?: JsonNull)
        put("trigger", snapshot.trigger.wire)
        put("stagedAtMs", snapshot.stagedAtMs?.let(::JsonPrimitive) ?: JsonNull)
    }.toString()

    /** Decodes a stored snapshot; null when the text is not a snapshot object at all. */
    fun decodeSnapshot(text: String?): DeathSnapshot? {
        if (text.isNullOrBlank()) return null
        val root = try {
            Json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return null
        }
        val detectedAtMs = root["detectedAtMs"]?.jsonPrimitive?.longOrNull ?: return null
        val settings = root["settingsNow"] as? JsonObject
        val wifi = root["wifiNow"] as? JsonObject
        val tail = (root["ringTail"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
            decodeEvent(it.toString())
        } ?: emptyList()
        return DeathSnapshot(
            detectedAtMs = detectedAtMs,
            detectedUptimeS = root["detectedUptimeS"]?.jsonPrimitive?.longOrNull ?: 0L,
            lastServer = decodeProcessObs(root["lastServer"]),
            lastWatchdog = decodeProcessObs(root["lastWatchdog"]),
            lastAdbd = decodePidObs(root["lastAdbd"]),
            settingsNow = DeathSettings(
                adbWifiEnabled = settings?.get("adbWifiEnabled")?.jsonPrimitive?.contentOrNull,
                adbEnabled = settings?.get("adbEnabled")?.jsonPrimitive?.contentOrNull,
            ),
            wifiNow = DeathWifiState(
                connected = wifi?.get("connected")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false,
                transport = wifi?.get("transport")?.jsonPrimitive?.contentOrNull,
                ssid = wifi?.get("ssid")?.jsonPrimitive?.contentOrNull,
                validated = wifi?.get("validated")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(),
            ),
            ringTail = tail,
            pendingHarvest = root["pendingHarvest"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true,
            harvest = (root["harvest"] as? JsonObject)?.let { decodeHarvest(it) },
            trigger = DeathTrigger.fromWire(root["trigger"]?.jsonPrimitive?.contentOrNull),
            stagedAtMs = root["stagedAtMs"]?.jsonPrimitive?.longOrNull,
            lastAdbdIdentity = IdentityWitnessPlan.decodeProcessObs(root["lastAdbdIdentity"]),
            lastSystemServer = IdentityWitnessPlan.decodeProcessObs(root["lastSystemServer"]),
            preRecoveryLogcat = (root["preRecoveryLogcat"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList(),
            preRecoveryCapturedAtMs = (root["preRecoveryCapturedAtMs"] as? JsonPrimitive)?.longOrNull,
            preRecoveryLaunch = (root["preRecoveryLaunch"] as? JsonObject)?.let(::decodeLaunch),
        )
    }

    private fun encodeLaunch(evidence: DeathLaunchEvidence): JsonObject = buildJsonObject {
        put("waitStatus", evidence.waitStatus?.let(::JsonPrimitive) ?: JsonNull)
        put("stderr", evidence.stderr?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun decodeLaunch(root: JsonObject): DeathLaunchEvidence = DeathLaunchEvidence(
        waitStatus = (root["waitStatus"] as? JsonPrimitive)?.contentOrNull,
        stderr = (root["stderr"] as? JsonPrimitive)?.contentOrNull,
    )

    private fun encodeHarvest(harvest: DeathHarvest): JsonObject = buildJsonObject {
        put("harvestedAtMs", harvest.harvestedAtMs)
        put("logcatLines", kotlinx.serialization.json.JsonArray(harvest.logcatLines.map(::JsonPrimitive)))
        put("server", encodeProcessObs(harvest.server))
        put("adbd", encodeProcessObs(harvest.adbd))
        put("serverCgroup", harvest.serverCgroup?.let(::JsonPrimitive) ?: JsonNull)
        put("adbdCgroup", harvest.adbdCgroup?.let(::JsonPrimitive) ?: JsonNull)
        put("wifiRecLines", kotlinx.serialization.json.JsonArray(harvest.wifiRecLines.map(::JsonPrimitive)))
        put("launch", harvest.launch?.let(::encodeLaunch) ?: JsonNull)
    }

    private fun decodeHarvest(obj: JsonObject): DeathHarvest? {
        val harvestedAtMs = obj["harvestedAtMs"]?.jsonPrimitive?.longOrNull ?: return null
        fun lines(key: String): List<String> =
            (obj[key] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        return DeathHarvest(
            harvestedAtMs = harvestedAtMs,
            logcatLines = lines("logcatLines"),
            server = decodeProcessObs(obj["server"]),
            adbd = decodeProcessObs(obj["adbd"]),
            serverCgroup = obj["serverCgroup"]?.jsonPrimitive?.contentOrNull,
            adbdCgroup = obj["adbdCgroup"]?.jsonPrimitive?.contentOrNull,
            wifiRecLines = lines("wifiRecLines"),
            launch = (obj["launch"] as? JsonObject)?.let(::decodeLaunch),
        )
    }

    // ---- Retention -------------------------------------------------------------

    fun snapshotFileName(detectedAtMs: Long): String = "snapshot-$detectedAtMs.json"

    fun parseSnapshotFileName(name: String): Long? =
        name.removePrefix("snapshot-").removeSuffix(".json")
            .takeIf { name.startsWith("snapshot-") && name.endsWith(".json") }
            ?.toLongOrNull()

    /**
     * A snapshot of an actual server death that the VM has not been able to collect yet:
     * captured by the binder-death listener and not yet staged. Retention never lets a
     * snapshot that is not a death push one of these out.
     */
    fun awaitingCollection(snapshot: DeathSnapshot): Boolean =
        snapshot.trigger == DeathTrigger.BINDER_DEAD && snapshot.stagedAtMs == null

    /** Harvest done but the stage-out has not succeeded: retried on later passes. */
    fun awaitingStage(snapshot: DeathSnapshot): Boolean = !snapshot.pendingHarvest && snapshot.stagedAtMs == null

    /**
     * File names to delete so at most [keep] snapshots remain. Deletion order: snapshots that
     * are not protected (insurance captures, staged deaths, unreadable files), oldest first;
     * only if protected snapshots alone exceed the cap, the oldest protected ones. So a
     * non-death snapshot can never evict a death that is still awaiting collection.
     */
    fun snapshotsToDelete(entries: List<DeathRetentionEntry>, keep: Int = SNAPSHOTS_KEPT): List<String> {
        val excess = entries.size - keep
        if (excess <= 0) return emptyList()
        return entries.sortedWith(compareBy<DeathRetentionEntry>({ it.protected }, { it.detectedAtMs }))
            .take(excess).map { it.fileName }
    }

    /**
     * Merge of an incoming save with the copy already stored for the same death. The
     * binder-death listener and the recovery pass save the same snapshot from different
     * coroutines, each from its own (possibly stale) read, so a save must never undo the
     * other side's progress:
     * - a death stays a death (an insurance copy cannot downgrade a listener upgrade);
     * - a completed harvest is never reverted to pending;
     * - the stage mark survives only if the staged content had the merged trigger — a copy
     *   staged as insurance that is now known to be a death is staged again.
     */
    fun mergeSnapshot(stored: DeathSnapshot?, incoming: DeathSnapshot): DeathSnapshot {
        if (stored == null || stored.detectedAtMs != incoming.detectedAtMs) return incoming
        val trigger = when {
            stored.trigger == DeathTrigger.BINDER_DEAD || incoming.trigger == DeathTrigger.BINDER_DEAD ->
                DeathTrigger.BINDER_DEAD
            stored.trigger == DeathTrigger.IDENTITY_TRANSITION || incoming.trigger == DeathTrigger.IDENTITY_TRANSITION ->
                DeathTrigger.IDENTITY_TRANSITION
            else -> DeathTrigger.INSURANCE
        }
        val harvest = incoming.harvest ?: stored.harvest
        val staged = listOfNotNull(
            incoming.stagedAtMs?.takeIf { incoming.trigger == trigger },
            stored.stagedAtMs?.takeIf { stored.trigger == trigger },
        ).maxOrNull()
        return incoming.copy(
            trigger = trigger,
            pendingHarvest = harvest == null && stored.pendingHarvest && incoming.pendingHarvest,
            harvest = harvest,
            stagedAtMs = staged,
            preRecoveryLogcat = mergeLogcatSpool(
                stored.preRecoveryLogcat, incoming.preRecoveryLogcat, incoming.detectedAtMs,
            ),
            preRecoveryCapturedAtMs = stored.preRecoveryCapturedAtMs ?: incoming.preRecoveryCapturedAtMs,
            preRecoveryLaunch = stored.preRecoveryLaunch ?: incoming.preRecoveryLaunch,
        )
    }

    /**
     * Dedupe for a new capture against the newest stored snapshot: inside [windowMs] the
     * capture is skipped, except that a binder-death capture upgrades an insurance snapshot
     * of the same death, so the dedupe cannot leave a real death recorded as insurance.
     */
    fun captureAction(newest: DeathSnapshot?, nowMs: Long, trigger: DeathTrigger, windowMs: Long): DeathCaptureAction = when {
        newest == null || nowMs - newest.detectedAtMs >= windowMs -> DeathCaptureAction.CAPTURE
        trigger == DeathTrigger.IDENTITY_TRANSITION && nowMs > newest.detectedAtMs -> DeathCaptureAction.CAPTURE
        trigger == DeathTrigger.BINDER_DEAD && newest.trigger == DeathTrigger.IDENTITY_TRANSITION -> DeathCaptureAction.CAPTURE
        trigger == DeathTrigger.BINDER_DEAD && newest.trigger == DeathTrigger.INSURANCE -> DeathCaptureAction.UPGRADE_TO_DEATH
        else -> DeathCaptureAction.SKIP
    }

    // ---- Rolling pre-recovery logcat spool -------------------------------------

    fun buildLogcatSpoolCommand(nowMs: Long): String {
        val from = Instant.ofEpochMilli(nowMs - HARVEST_LOGCAT_BEFORE_MS)
            .atZone(ZoneId.systemDefault()).format(LOGCAT_TIME_FORMAT)
        return "set -o pipefail; timeout 5 logcat -b main -b system -b events -b crash -d -v epoch -T \"$from\" 2>/dev/null | " +
            "{ grep -iE 'adbd|AdbDebuggingManager|shizuku|system_server|wifi|lmkd|am_kill|am_crash' || [ \"\$?\" -eq 1 ]; } | " +
            "tail -c $SPOOL_MAX_BYTES"
    }

    /** Keep the bounded, deduplicated interval ending at the actual event time. */
    fun mergeLogcatSpool(previous: List<String>, fresh: List<String>, throughMs: Long): List<String> {
        val window = (throughMs - HARVEST_LOGCAT_BEFORE_MS)..throughMs
        val entries = (previous + fresh).distinct().mapNotNull { line ->
            val stamp = EPOCH_STAMP.find(line) ?: return@mapNotNull null
            val seconds = stamp.groupValues[1].toLong()
            val millis = stamp.groupValues[2].toLong()
            val atMs = seconds * 1_000 + millis
            if (atMs in window) atMs to line else null
        }
        return capLines(entries.sortedBy { it.first }.map { it.second }, SPOOL_MAX_LINES, SPOOL_MAX_BYTES)
    }

    /**
     * Preserve the current supervisor artifacts before a new start can replace them.
     * Encode the files independently so stderr cannot inject a section marker.
     */
    fun buildLaunchEvidenceCommand(): String =
        "echo $SECTION_LAUNCH; " +
            "printf '%s' status=; tail -c $LAUNCH_STATUS_BYTES ${ShizukuHealPlan.START_STATUS_FILE} 2>/dev/null | base64 | tr -d '\\n'; echo; " +
            "printf '%s' stderr=; tail -c $LAUNCH_STDERR_BYTES ${ShizukuHealPlan.START_EVIDENCE_FILE} 2>/dev/null | base64 | tr -d '\\n'; echo"

    fun parseLaunchEvidence(output: String): DeathLaunchEvidence? {
        val section = output.lineSequence().dropWhile { it.trim() != SECTION_LAUNCH }.drop(1)
        return parseLaunchLines(section)
    }

    private fun parseLaunchLines(lines: Sequence<String>): DeathLaunchEvidence? {
        val fields = lines.take(2).associate { it.substringBefore('=') to it.substringAfter('=', "") }
        fun text(key: String, maxBytes: Int): String? {
            val encoded = fields[key]?.takeIf { it.isNotBlank() && it.length <= (maxBytes + 2) / 3 * 4 }
                ?: return null
            return try {
                java.util.Base64.getDecoder().decode(encoded).takeIf { it.size <= maxBytes }?.decodeToString()
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val waitStatus = text("status", LAUNCH_STATUS_BYTES)
        val stderr = text("stderr", LAUNCH_STDERR_BYTES)
        return if (waitStatus != null || stderr != null) DeathLaunchEvidence(waitStatus, stderr) else null
    }

    // ---- Post-recovery harvest --------------------------------------------------

    /**
     * One shell pass harvesting everything §3.3 asks for, in three marker sections.
     * Logcat is cut by timestamp (threadtime) and filtered to adbd / AdbDebuggingManager
     * / Shizuku / wifi lines on-device; the identity section re-reads server and adbd
     * pid + startTicks + their cgroup v2 lines; the wifi section carries the day's
     * `rec[` lines, windowed by [parseHarvest].
     */
    fun buildHarvestCommand(deathAtMs: Long): String {
        val logcatFrom = Instant.ofEpochMilli(deathAtMs - HARVEST_LOGCAT_BEFORE_MS)
            .atZone(JST).format(LOGCAT_TIME_FORMAT)
        return "echo $SECTION_LOGCAT; " +
            "logcat -d -v threadtime -T \"$logcatFrom\" 2>/dev/null | " +
            "grep -iE 'adbd|AdbDebuggingManager|shizuku|wifi' | tail -n $HARVEST_LOGCAT_MAX_LINES | tail -c 24576; " +
            "echo $SECTION_IDENT; " +
            "sp=\$(pidof shizuku_server 2>/dev/null | cut -d' ' -f1); " +
            "case \"\$sp\" in ''|0|*[!0-9]*) sp=;; esac; " +
            "st=; sc=; if [ -n \"\$sp\" ]; then " +
            "st=\$(sed -n 's/^.*) //p' \"/proc/\$sp/stat\" 2>/dev/null | awk '{print \$20}'); " +
            "case \"\$st\" in ''|*[!0-9]*) st=;; esac; " +
            "sc=\$(grep '^0::' \"/proc/\$sp/cgroup\" 2>/dev/null | head -n 1); fi; " +
            "ap=\$(pidof adbd 2>/dev/null | cut -d' ' -f1); " +
            "case \"\$ap\" in ''|0|*[!0-9]*) ap=;; esac; " +
            "at=; ac=; if [ -n \"\$ap\" ]; then " +
            "at=\$(sed -n 's/^.*) //p' \"/proc/\$ap/stat\" 2>/dev/null | awk '{print \$20}'); " +
            "case \"\$at\" in ''|*[!0-9]*) at=;; esac; " +
            "ac=\$(grep '^0::' \"/proc/\$ap/cgroup\" 2>/dev/null | head -n 1); fi; " +
            "echo \"srv=\$sp:\$st cg=\$sc\"; echo \"adbd=\$ap:\$at cg=\$ac\"; " +
            "echo $SECTION_WIFI; " +
            "dumpsys wifi 2>/dev/null | grep 'rec\\[' | tail -n 400 | tail -c 16384; " +
            buildLaunchEvidenceCommand()
    }

    /**
     * Parses [buildHarvestCommand] output. Wifi rec lines are windowed to death ±15 min
     * by their embedded "MM-dd HH:mm:ss" stamp (lexicographic on the zero-padded stamp);
     * a rec line without a parseable stamp is kept — bounded by the line cap — rather
     * than silently dropped. Null when the section markers are missing entirely.
     */
    fun parseHarvest(output: String, deathAtMs: Long, harvestedAtMs: Long): DeathHarvest? {
        val sections = linkedMapOf<String, MutableList<String>>()
        var current: MutableList<String>? = null
        for (raw in output.lineSequence()) {
            val line = raw.trimEnd()
            when (line.trim()) {
                SECTION_LOGCAT, SECTION_IDENT, SECTION_WIFI, SECTION_LAUNCH -> {
                    current = sections.getOrPut(line.trim()) { mutableListOf() }
                }
                else -> current?.add(line)
            }
        }
        if (sections.keys.none { it == SECTION_IDENT }) return null
        val logcat = capLines(sections[SECTION_LOGCAT] ?: emptyList(), HARVEST_LOGCAT_MAX_LINES, HARVEST_LOGCAT_MAX_BYTES)
        var server: WitnessObs<WitnessProcess> = WitnessObs.Unobserved
        var adbd: WitnessObs<WitnessProcess> = WitnessObs.Unobserved
        var serverCgroup: String? = null
        var adbdCgroup: String? = null
        for (line in sections[SECTION_IDENT] ?: emptyList()) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("srv=") -> {
                    server = parseProcessToken(trimmed.removePrefix("srv=").substringBefore(' '))
                    serverCgroup = trimmed.substringAfter(" cg=", "").ifEmpty { null }
                }
                trimmed.startsWith("adbd=") -> {
                    adbd = parseProcessToken(trimmed.removePrefix("adbd=").substringBefore(' '))
                    adbdCgroup = trimmed.substringAfter(" cg=", "").ifEmpty { null }
                }
            }
        }
        val windowStart = Instant.ofEpochMilli(deathAtMs - HARVEST_WIFI_WINDOW_MS).atZone(JST).format(REC_STAMP_FORMAT)
        val windowEnd = Instant.ofEpochMilli(deathAtMs + HARVEST_WIFI_WINDOW_MS).atZone(JST).format(REC_STAMP_FORMAT)
        val wifi = (sections[SECTION_WIFI] ?: emptyList()).filter { line ->
            val stamp = REC_STAMP_REGEX.find(line)?.value ?: return@filter true
            stamp in windowStart..windowEnd
        }.takeLast(HARVEST_WIFI_MAX_LINES)
        return DeathHarvest(
            harvestedAtMs = harvestedAtMs,
            logcatLines = logcat,
            server = server,
            adbd = adbd,
            serverCgroup = serverCgroup,
            adbdCgroup = adbdCgroup,
            wifiRecLines = wifi,
            launch = sections[SECTION_LAUNCH]?.asSequence()?.let(::parseLaunchLines),
        )
    }

    private fun parseProcessToken(value: String): WitnessObs<WitnessProcess> {
        val pidPart = value.substringBefore(':')
        if (pidPart.isEmpty()) return WitnessObs.Absent
        val pid = pidPart.toIntOrNull()?.takeIf { it > 0 } ?: return WitnessObs.Unobserved
        val ticks = value.substringAfter(':', "").toLongOrNull()?.takeIf { it >= 0 }
            ?: return WitnessObs.Unobserved
        return WitnessObs.Seen(WitnessProcess(pid, ticks))
    }

    private fun capLines(lines: List<String>, maxLines: Int, maxBytes: Int): List<String> {
        val tail = lines.takeLast(maxLines)
        var bytes = 0
        val kept = mutableListOf<String>()
        for (line in tail.asReversed()) {
            bytes += line.toByteArray(Charsets.UTF_8).size + 1
            if (bytes > maxBytes) break
            kept += line
        }
        return kept.asReversed()
    }

    /**
     * Stages a completed snapshot where the VM can collect it over adb. The app cannot
     * cp its private files through the shell surface (different uid), so the snapshot
     * JSON travels inside the command itself, base64-encoded (shell-safe alphabet, no
     * quoting hazards), and is decoded on-device into [STAGE_DIR].
     */
    fun buildStageCommand(base64Snapshot: String, detectedAtMs: Long): String {
        require(base64Snapshot.matches(Regex("[A-Za-z0-9+/=]+")))
        // Decoded into a temp file and renamed, so a failed decode never leaves a truncated
        // snapshot where the VM collects it.
        val target = "$STAGE_DIR/${snapshotFileName(detectedAtMs)}"
        return "mkdir -p $STAGE_DIR && printf %s '$base64Snapshot' | base64 -d > $target.tmp && " +
            "mv -f $target.tmp $target"
    }

    /** Keep shell arguments bounded even when both the rolling and post-detection windows are full. */
    fun buildStageCommands(base64Snapshot: String, detectedAtMs: Long): List<String> {
        val chunkSize = 32 * 1024
        if (base64Snapshot.length <= chunkSize) return listOf(buildStageCommand(base64Snapshot, detectedAtMs))
        require(base64Snapshot.matches(Regex("[A-Za-z0-9+/=]+")))
        val target = "$STAGE_DIR/${snapshotFileName(detectedAtMs)}"
        val parts = base64Snapshot.chunked(chunkSize)
        return parts.mapIndexed { index, chunk ->
            val prepare = if (index == 0) "mkdir -p $STAGE_DIR && " else ""
            val redirect = if (index == 0) ">" else ">>"
            val publish = if (index == parts.lastIndex) " && mv -f $target.tmp $target" else ""
            "${prepare}printf %s '$chunk' | base64 -d $redirect $target.tmp$publish"
        }
    }

    // ---- WitnessObs JSON (same shapes as IdentityWitnessPlan) -------------------

    private fun encodeProcessObs(obs: WitnessObs<WitnessProcess>): JsonObject = buildJsonObject {
        when (obs) {
            is WitnessObs.Seen -> {
                put("state", "seen")
                put("value", buildJsonObject {
                    put("pid", obs.value.pid)
                    put("startTicks", obs.value.startTicks)
                })
            }
            WitnessObs.Absent -> put("state", "absent")
            WitnessObs.Unobserved -> put("state", "unobserved")
        }
    }

    private fun encodePidObs(obs: WitnessObs<Int>): JsonObject = buildJsonObject {
        when (obs) {
            is WitnessObs.Seen -> {
                put("state", "seen")
                put("value", buildJsonObject { put("pid", obs.value) })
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

    private const val NEWLINE = '\n'.code.toByte()
    private val JST: ZoneId = ZoneId.of("Asia/Tokyo")
    private val LINE_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    private val LOGCAT_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    private val REC_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private val EPOCH_STAMP = Regex("""^\s*(\d{9,11})\.(\d{3})\s""")
    private val REC_STAMP_REGEX = Regex("""\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")
}
