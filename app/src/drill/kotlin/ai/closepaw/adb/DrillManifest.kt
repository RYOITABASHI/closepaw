package ai.closepaw.adb

import ai.closepaw.app.DrillPart2Results
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class DrillManifest(
    val id: String,
    val windowStart: Long,
    val windowEnd: Long,
    val minBatteryPct: Int,
    val requireIdle: Boolean,
    val consumed: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("window_start", windowStart)
        put("window_end", windowEnd)
        put("min_battery_pct", minBatteryPct)
        put("require_idle", requireIdle)
        put("consumed", consumed)
    }
}

internal fun DrillManifest?.canFire(nowMs: Long, batteryPct: Int, idle: Boolean): Boolean =
    this != null && !consumed && nowMs in windowStart..windowEnd &&
        batteryPct in minBatteryPct..100 && (!requireIdle || idle)

internal enum class DrillManifestAction { WAIT, START_CYCLE, FINISH_WINDOW }

internal fun DrillManifest?.nextAction(nowMs: Long, batteryPct: Int, idle: Boolean): DrillManifestAction =
    when {
        this == null || consumed -> DrillManifestAction.WAIT
        nowMs > windowEnd -> DrillManifestAction.FINISH_WINDOW
        canFire(nowMs, batteryPct, idle) -> DrillManifestAction.START_CYCLE
        else -> DrillManifestAction.WAIT
    }

internal data class DrillManifestRequirements(
    val windowStart: Long,
    val windowEnd: Long,
    val minBatteryPct: Int,
    val requireIdle: Boolean,
) {
    companion object {
        private val keys = setOf("window_start", "window_end", "min_battery_pct", "require_idle")

        fun parse(params: JsonObject): DrillManifestRequirements? {
            if (params.keys != keys) return null
            val start = params.literal("window_start")?.longOrNull ?: return null
            val end = params.literal("window_end")?.longOrNull ?: return null
            val battery = params.literal("min_battery_pct")?.intOrNull ?: return null
            val idle = params.literal("require_idle")?.booleanOrNull ?: return null
            if (end < start || battery !in 0..100) return null
            return DrillManifestRequirements(start, end, battery, idle)
        }
    }
}

internal object DrillManifestStore {
    private const val MANIFEST_FILE = "drill-part2-manifest.json"

    @Synchronized
    fun arm(
        filesDir: File,
        requirements: DrillManifestRequirements,
        canArm: () -> Boolean,
    ): DrillManifest? {
        if (!canArm()) return null
        val manifest = DrillManifest(
            UUID.randomUUID().toString(),
            requirements.windowStart,
            requirements.windowEnd,
            requirements.minBatteryPct,
            requirements.requireIdle,
        )
        write(filesDir, manifest)
        return manifest
    }

    @Synchronized
    fun disarm(filesDir: File): Boolean {
        if (read(filesDir) == null) return false
        write(filesDir, null)
        return true
    }

    @Synchronized
    fun status(filesDir: File): JsonObject = buildJsonObject {
        put("manifest", read(filesDir)?.toJson() ?: JsonNull)
        val lastResult = DrillPart2Results.readLast(filesDir)?.let {
            Json.parseToJsonElement(it.toString())
        } ?: JsonNull
        put("last_result", lastResult)
    }

    @Synchronized
    fun peek(filesDir: File): DrillManifest? = read(filesDir)

    /** Keeps the manifest armed through a synchronous cycle preparation. */
    @Synchronized
    fun <T> withArmed(filesDir: File, id: String, effect: () -> T): T? {
        val manifest = read(filesDir) ?: return null
        if (manifest.id != id || manifest.consumed) return null
        return effect()
    }

    @Synchronized
    fun consume(filesDir: File, expectedId: String): Boolean {
        val manifest = read(filesDir) ?: return false
        if (manifest.id != expectedId) return false
        if (!manifest.consumed) write(filesDir, manifest.copy(consumed = true))
        return true
    }

    private fun read(filesDir: File): DrillManifest? {
        val data = try {
            AtomicFile(File(filesDir, MANIFEST_FILE)).readFully()
        } catch (_: FileNotFoundException) {
            return null
        }
        val json = Json.parseToJsonElement(data.decodeToString())
        if (json == JsonNull) return null
        require(json is JsonObject)
        val requirementFields = JsonObject(json.filterKeys { it != "id" && it != "consumed" })
        val requirements = requireNotNull(DrillManifestRequirements.parse(requirementFields))
        return DrillManifest(
            requireNotNull((json["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content),
            requirements.windowStart,
            requirements.windowEnd,
            requirements.minBatteryPct,
            requirements.requireIdle,
            requireNotNull(json.literal("consumed")?.booleanOrNull),
        )
    }

    private fun write(filesDir: File, manifest: DrillManifest?) {
        val file = AtomicFile(File(filesDir, MANIFEST_FILE))
        val stream = file.startWrite()
        try {
            stream.write((manifest?.toJson() ?: JsonNull).toString().encodeToByteArray())
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
        // AtomicFile logs some commit failures internally. Do not proceed with a device effect
        // unless the persisted value is visible.
        check(read(filesDir) == manifest) { "manifest_commit_failed" }
    }
}

private fun JsonObject.literal(key: String): JsonPrimitive? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }
