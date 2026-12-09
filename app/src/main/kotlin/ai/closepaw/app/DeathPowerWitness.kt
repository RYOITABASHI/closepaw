package ai.closepaw.app

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Item 7 (recurrence-prevention bundle, 2026-12-09): USB / charging state at the moment of a
 * server death. Every field is nullable: "unknown" (extra missing, receiver not yet fired) is
 * never conflated with "not plugged" / "not connected".
 *
 * [pluggedRaw] / [statusRaw] are the raw BatteryManager ints; [plugged] / [status] their labels.
 * [usbFunctions] is the sorted set of function flags that were true in the sticky USB_STATE extras
 * (adb, mtp, ptp, rndis, midi, accessory, audio_source, ...).
 */
internal data class DeathPowerState(
    val pluggedRaw: Int? = null,
    val plugged: String? = null,
    val statusRaw: Int? = null,
    val status: String? = null,
    val level: Int? = null,
    val batteryAtMs: Long? = null,
    val usbConnected: Boolean? = null,
    val usbConfigured: Boolean? = null,
    val usbFunctions: List<String> = emptyList(),
    val usbAtMs: Long? = null,
) {
    /** Compact one-line form for ring-event details and log lines. */
    fun describe(): String = buildString {
        append("plugged=").append(plugged ?: "?")
        append(" status=").append(status ?: "?")
        append(" level=").append(level?.toString() ?: "?")
        append(" usb_connected=").append(usbConnected?.let { if (it) "1" else "0" } ?: "?")
        append(" usb_configured=").append(usbConfigured?.let { if (it) "1" else "0" } ?: "?")
        append(" fn=").append(if (usbFunctions.isEmpty()) "-" else usbFunctions.joinToString(","))
    }
}

/**
 * Pure half of the power / USB / adb-host witness. No Android types: the wiring in
 * McpMaintenance reads the intent extras (`getIntExtra(name, -1)` -> pass null when -1 / absent;
 * boolean extras -> `Boolean?`) and calls these functions, so every rule is JVM-testable.
 */
internal object DeathPowerWitness {
    // ---- Broadcast contract (strings, so the pure code needs no android.* classes) -------------
    const val ACTION_BATTERY_CHANGED = "android.intent.action.BATTERY_CHANGED"
    const val ACTION_POWER_CONNECTED = "android.intent.action.ACTION_POWER_CONNECTED"
    const val ACTION_POWER_DISCONNECTED = "android.intent.action.ACTION_POWER_DISCONNECTED"
    const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

    const val EXTRA_PLUGGED = "plugged"
    const val EXTRA_STATUS = "status"
    const val EXTRA_LEVEL = "level"
    const val EXTRA_SCALE = "scale"
    const val EXTRA_USB_CONNECTED = "connected"
    const val EXTRA_USB_CONFIGURED = "configured"

    // ---- Ring event kinds -----------------------------------------------------------------------
    const val KIND_POWER_CONNECTED = "power_connected"
    const val KIND_POWER_DISCONNECTED = "power_disconnected"
    const val KIND_USB_STATE = "usb_state"

    private const val PLUGGED_AC = 1
    private const val PLUGGED_USB = 2
    private const val PLUGGED_WIRELESS = 4
    private const val PLUGGED_DOCK = 8

    private const val MAX_FUNCTIONS = 12
    private val FUNCTION_NAME = Regex("[a-z][a-z0-9_]{0,23}")
    /** USB_STATE boolean extras that are state, not function flags. */
    private val USB_NON_FUNCTION_EXTRAS = setOf("connected", "configured", "host_connected", "unlocked", "charging")

    // ---- Battery / USB extras -> state ------------------------------------------------------------

    fun pluggedLabel(raw: Int?): String? {
        if (raw == null || raw < 0) return null
        if (raw == 0) return "none"
        val parts = buildList {
            if (raw and PLUGGED_AC != 0) add("ac")
            if (raw and PLUGGED_USB != 0) add("usb")
            if (raw and PLUGGED_WIRELESS != 0) add("wireless")
            if (raw and PLUGGED_DOCK != 0) add("dock")
        }
        return if (parts.isEmpty()) "other($raw)" else parts.joinToString("+")
    }

    fun statusLabel(raw: Int?): String? = when (raw) {
        null -> null
        1 -> "unknown"
        2 -> "charging"
        3 -> "discharging"
        4 -> "not_charging"
        5 -> "full"
        else -> "other($raw)"
    }

    /**
     * Applies sticky BATTERY_CHANGED extras. A missing extra (null, or the -1 default callers
     * may pass through) leaves that field as previously known rather than fabricating a value.
     */
    fun withBattery(prev: DeathPowerState, plugged: Int?, status: Int?, level: Int?, scale: Int?, atMs: Long): DeathPowerState {
        val p = plugged?.takeIf { it >= 0 }
        val s = status?.takeIf { it > 0 }
        val pct = when {
            level == null || level < 0 -> null
            scale != null && scale > 0 -> (level * 100 / scale).coerceIn(0, 100)
            level in 0..100 -> level
            else -> null
        }
        if (p == null && s == null && pct == null) return prev
        return prev.copy(
            pluggedRaw = p ?: prev.pluggedRaw,
            plugged = if (p != null) pluggedLabel(p) else prev.plugged,
            statusRaw = s ?: prev.statusRaw,
            status = if (s != null) statusLabel(s) else prev.status,
            level = pct ?: prev.level,
            batteryAtMs = atMs,
        )
    }

    /**
     * Applies sticky USB_STATE extras. [booleans] is every boolean extra of the intent (callers
     * iterate `extras.keySet()`); `connected` / `configured` are read from it, and every other
     * true flag with a plain lowercase name becomes a function flag (bounded, sorted).
     */
    fun withUsb(prev: DeathPowerState, booleans: Map<String, Boolean>, atMs: Long): DeathPowerState {
        val connected = booleans[EXTRA_USB_CONNECTED]
        val configured = booleans[EXTRA_USB_CONFIGURED]
        if (connected == null && configured == null && booleans.isEmpty()) return prev
        val functions = booleans.filter { (k, v) -> v && k !in USB_NON_FUNCTION_EXTRAS && FUNCTION_NAME.matches(k) }
            .keys.sorted().take(MAX_FUNCTIONS)
        return prev.copy(
            usbConnected = connected ?: prev.usbConnected,
            usbConfigured = configured ?: prev.usbConfigured,
            usbFunctions = functions,
            usbAtMs = atMs,
        )
    }

    // ---- Ring events -------------------------------------------------------------------------------

    /**
     * Event for a BATTERY_CHANGED update: only a change of the plugged source is an event (level
     * ticks are not). The first observation of the plugged source is a baseline, not an event.
     */
    fun batteryTransition(prev: DeathPowerState, next: DeathPowerState, atMs: Long, uptimeS: Long): DeathRingEvent? {
        val before = prev.pluggedRaw ?: return null
        val after = next.pluggedRaw ?: return null
        if (before == after) return null
        val kind = if (after == 0) KIND_POWER_DISCONNECTED else KIND_POWER_CONNECTED
        return DeathRingEvent(atMs, uptimeS, kind, "${next.describe()} prev=${prev.plugged ?: "?"}")
    }

    /** Event for an explicit ACTION_POWER_CONNECTED / DISCONNECTED broadcast (always recorded). */
    fun powerActionEvent(connected: Boolean, state: DeathPowerState, atMs: Long, uptimeS: Long): DeathRingEvent =
        DeathRingEvent(
            atMs, uptimeS,
            if (connected) KIND_POWER_CONNECTED else KIND_POWER_DISCONNECTED,
            "action ${state.describe()}",
        )

    /** Event for a USB_STATE update when connected / configured / the function set changed. */
    fun usbTransition(prev: DeathPowerState, next: DeathPowerState, atMs: Long, uptimeS: Long): DeathRingEvent? {
        val changed = prev.usbConnected != next.usbConnected ||
            prev.usbConfigured != next.usbConfigured ||
            prev.usbFunctions != next.usbFunctions
        if (!changed) return null
        return DeathRingEvent(atMs, uptimeS, KIND_USB_STATE, next.describe())
    }

    // ---- JSON ------------------------------------------------------------------------------------

    fun encode(state: DeathPowerState): JsonObject = buildJsonObject {
        put("pluggedRaw", state.pluggedRaw?.let(::JsonPrimitive) ?: JsonNull)
        put("plugged", state.plugged?.let(::JsonPrimitive) ?: JsonNull)
        put("statusRaw", state.statusRaw?.let(::JsonPrimitive) ?: JsonNull)
        put("status", state.status?.let(::JsonPrimitive) ?: JsonNull)
        put("level", state.level?.let(::JsonPrimitive) ?: JsonNull)
        put("batteryAtMs", state.batteryAtMs?.let(::JsonPrimitive) ?: JsonNull)
        put("usbConnected", state.usbConnected?.let(::JsonPrimitive) ?: JsonNull)
        put("usbConfigured", state.usbConfigured?.let(::JsonPrimitive) ?: JsonNull)
        put("usbFunctions", JsonArray(state.usbFunctions.map(::JsonPrimitive)))
        put("usbAtMs", state.usbAtMs?.let(::JsonPrimitive) ?: JsonNull)
    }

    /** Null when [element] is absent / not an object (old snapshot files carry no power state). */
    fun decode(element: JsonElement?): DeathPowerState? {
        val obj = element as? JsonObject ?: return null
        fun prim(key: String): JsonPrimitive? = (obj[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }
        return DeathPowerState(
            pluggedRaw = prim("pluggedRaw")?.intOrNull,
            plugged = prim("plugged")?.contentOrNull,
            statusRaw = prim("statusRaw")?.intOrNull,
            status = prim("status")?.contentOrNull,
            level = prim("level")?.intOrNull,
            batteryAtMs = prim("batteryAtMs")?.longOrNull,
            usbConnected = prim("usbConnected")?.booleanOrNull,
            usbConfigured = prim("usbConfigured")?.booleanOrNull,
            usbFunctions = (obj["usbFunctions"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.filter { FUNCTION_NAME.matches(it) }?.take(MAX_FUNCTIONS) ?: emptyList(),
            usbAtMs = prim("usbAtMs")?.longOrNull,
        )
    }

    // ---- Harvest-time power lines (post-death reading, distinct from the at-death state) ---------

    /**
     * Shell fragment for the harvest: bounded `dumpsys battery` / `dumpsys usb` state lines. Only
     * state keywords are selected; serial-number style lines are dropped by [sanitizePowerLines].
     */
    fun buildPowerLinesCommand(): String =
        "timeout 5 dumpsys battery 2>/dev/null | grep -E '^ *(AC powered|USB powered|Wireless powered|Dock powered|status|level|present|plugged)' | cut -c1-120 | head -n 12; " +
            "timeout 5 dumpsys usb 2>/dev/null | grep -iE 'connected|configured|current_functions|data_role|power_role|usb_data_enabled' | cut -c1-200 | head -n 20"

    fun sanitizePowerLines(lines: List<String>, maxLines: Int = 40): List<String> =
        lines.map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains("serial", ignoreCase = true) }
            .map { sanitizeAdbLine(it) ?: "" }
            .filter { it.isNotEmpty() }
            .take(maxLines)

    // ---- adb host history ---------------------------------------------------------------------------

    const val ADB_SECTION_DUMPSYS = "===ADB_DUMPSYS==="
    const val ADB_SECTION_LOGCAT = "===ADB_LOGCAT==="

    /** Dump lines kept from one parse (the connection / keystore state is small). */
    const val ADB_DUMP_MAX_LINES = 40

    /** One parse never returns more than this many lines. */
    const val ADB_HOST_MAX_LINES = 80

    /** Rolling spool bound across passes. */
    const val ADB_HOST_SPOOL_MAX_LINES = 120
    private const val ADB_LINE_MAX_CHARS = 240

    /** Logcat look-back for the host-connection lines. */
    const val ADB_LOGCAT_LOOKBACK_MS = 30 * 60_000L

    private val LOGCAT_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")

    /** Selects adbd / AdbDebuggingManager lines that talk about hosts connecting or disconnecting. */
    private const val ADB_LOGCAT_GREP =
        "(adbd|AdbDebuggingManager|AdbService|adb_wifi|adbwifi).*(connect|disconn|auth|pair|offline|reconnect|host|tls|wireless|restart|terminat|usb)"

    /**
     * Shell command collecting the adb host history in two marked sections: `dumpsys adb`
     * (AdbDebuggingManager connection / keystore last-connection lines; the on-device grep keeps
     * only connection-flavoured lines) and recent adbd / AdbDebuggingManager logcat lines about host
     * connect / disconnect. Both parts are bounded on-device and time-boxed; the output still
     * contains whatever `dumpsys adb` prints, so it MUST go through [parseAdbHostHistory], which
     * replaces public-key material by a label + fingerprint prefix before anything is stored.
     */
    fun buildAdbHostHistoryCommand(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val from = Instant.ofEpochMilli(nowMs - ADB_LOGCAT_LOOKBACK_MS).atZone(zone).format(LOGCAT_TIME_FORMAT)
        return "echo $ADB_SECTION_DUMPSYS; " +
            "timeout 5 dumpsys adb 2>/dev/null | grep -iE 'connect|last|time|key|auth|wireless|pair|trust' | cut -c1-900 | head -n 300; " +
            "echo $ADB_SECTION_LOGCAT; " +
            "timeout 5 logcat -b main -b system -d -v epoch -T \"$from\" 2>/dev/null | " +
            "grep -iE '$ADB_LOGCAT_GREP' | cut -c1-400 | tail -n 200"
    }

    /**
     * Parses [buildAdbHostHistoryCommand] output into at most [maxLines] sanitized lines, each
     * prefixed `D|` (dumpsys) or `L|` (logcat); [origin] is prepended to the prefix (the harvest
     * uses "post-" so post-death readings are never mistaken for at-death state). Dump lines are
     * capped first ([ADB_DUMP_MAX_LINES]); the logcat part keeps its newest lines.
     */
    fun parseAdbHostHistory(output: String, maxLines: Int = ADB_HOST_MAX_LINES, origin: String = ""): List<String> {
        val dump = mutableListOf<String>()
        val logcat = mutableListOf<String>()
        var current: MutableList<String>? = null
        for (raw in output.lineSequence()) {
            when (raw.trim()) {
                ADB_SECTION_DUMPSYS -> current = dump
                ADB_SECTION_LOGCAT -> current = logcat
                else -> {
                    val target = current ?: continue
                    val clean = sanitizeAdbLine(raw) ?: continue
                    if (clean.isNotBlank()) target.add(clean)
                }
            }
        }
        val dumpKept = dump.distinct().take(minOf(ADB_DUMP_MAX_LINES, maxLines))
        val logcatKept = logcat.distinct().takeLast((maxLines - dumpKept.size).coerceAtLeast(0))
        return dumpKept.map { "${origin}D|$it" } + logcatKept.map { "${origin}L|$it" }
    }

    /** Rolling merge across passes: de-duplicated, order of first appearance, newest [max] kept. */
    fun mergeAdbHostHistory(previous: List<String>, fresh: List<String>, max: Int = ADB_HOST_SPOOL_MAX_LINES): List<String> =
        (previous + fresh).distinct().takeLast(max)


    /**
     * Removes key material from a line: every base64-looking blob of 40+ characters (adb public keys
     * are ~700) becomes `key#<first 8 hex of its SHA-256>`, which identifies the key across
     * passes without being the key; the host label that follows a key in adb_keys format
     * (`user@host`) is kept. Remaining 32+ character tokens become `<tok>`. Lines that look like
     * private material are dropped (null). Output is whitespace-collapsed and length-bounded.
     */
    fun sanitizeAdbLine(line: String): String? {
        // Review D9: the regexes now live in the shared [SecretRedaction] helper (unchanged here).
        if (SecretRedaction.SECRET_MARK.containsMatchIn(line)) return null
        var out = SecretRedaction.redactTokens(line.trim())
        out = out.replace(Regex("\\s+"), " ").trim()
        if (out.length > ADB_LINE_MAX_CHARS) out = out.take(ADB_LINE_MAX_CHARS)
        return out.ifEmpty { null }
    }

    fun fingerprintPrefix(blob: String): String = SecretRedaction.fingerprintPrefix(blob)
}
