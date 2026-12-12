package ai.closepaw.app

import ai.closepaw.util.EventJournal
import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class DrillPart2Outcome {
    REACCEPTANCE, REGENERATION, FAILED, NO_NATURAL_DEATH, NO_NATURAL_DEATH_IN_WINDOW,
    INTERRUPTED, DROP_UNCONFIRMED, DEATH_OBSERVED_UNQUALIFIED,
}

internal data class DrillPart2Gates(
    val channelPaired: Boolean,
    val channelConnected: Boolean,
    val channelHeld: Boolean,
    val deviceIdle: Boolean,
    val batteryPct: Int,
) {
    fun encode() = JSONObject()
        .put("channel_paired", channelPaired)
        .put("channel_connected", channelConnected)
        .put("channel_held", channelHeld)
        .put("device_idle", deviceIdle)
        .put("battery_pct", batteryPct)

    companion object {
        fun decode(json: JSONObject) = DrillPart2Gates(
            channelPaired = json.getBoolean("channel_paired"),
            channelConnected = json.getBoolean("channel_connected"),
            channelHeld = json.getBoolean("channel_held"),
            deviceIdle = json.getBoolean("device_idle"),
            batteryPct = json.getInt("battery_pct"),
        )
    }
}

internal data class DrillPart2State(
    val serverIdentity: ShizukuServerIdentity?,
    val appPid: Int,
    val binderState: ShizukuBinderState,
) {
    fun encode() = JSONObject()
        .put("server_identity", when (val identity = serverIdentity) {
            is ShizukuServerIdentity.Present -> JSONObject()
                .put("pid", identity.pid)
                .put("start_ticks", identity.startTicks)
            ShizukuServerIdentity.Absent -> "ABSENT"
            null -> JSONObject.NULL
        })
        .put("app_pid", appPid)
        .put("binder_state", binderState.name)

    companion object {
        fun decode(json: JSONObject) = DrillPart2State(
            serverIdentity = when (val identity = json.opt("server_identity")) {
                is JSONObject -> ShizukuServerIdentity.Present(identity.getInt("pid"), identity.getLong("start_ticks"))
                "ABSENT" -> ShizukuServerIdentity.Absent
                else -> null
            },
            appPid = json.getInt("app_pid"),
            binderState = ShizukuBinderState.valueOf(json.getString("binder_state")),
        )
    }
}

internal data class DrillPart2Sample(
    val atMs: Long,
    val elapsedSinceDropMs: Long,
    val decision: String?,
    val decisionAtMs: Long?,
    val binderState: ShizukuBinderState,
    val inventoryUnavailable: Boolean,
    val writeRefused: Boolean,
    val channelConnected: Boolean? = null,
    val deviceIdle: Boolean? = null,
    val batteryPct: Int? = null,
    val channelPaired: Boolean? = null,
    val channelHeld: Boolean? = null,
    val appPid: Int? = null,
) {
    fun encode() = JSONObject()
        .put("at_ms", atMs)
        .put("elapsed_since_drop_ms", elapsedSinceDropMs)
        .put("decision", decision ?: JSONObject.NULL)
        .put("decision_at_ms", decisionAtMs ?: JSONObject.NULL)
        .put("binder_state", binderState.name)
        .put("inventory_unavailable", inventoryUnavailable)
        .put("write_refused", writeRefused)
        .put("channel_connected", channelConnected ?: JSONObject.NULL)
        .put("device_idle", deviceIdle ?: JSONObject.NULL)
        .put("battery_pct", batteryPct ?: JSONObject.NULL)
        .put("channel_paired", channelPaired ?: JSONObject.NULL)
        .put("channel_held", channelHeld ?: JSONObject.NULL)
        .put("app_pid", appPid ?: JSONObject.NULL)

    companion object {
        fun decode(json: JSONObject) = DrillPart2Sample(
            atMs = json.getLong("at_ms"),
            elapsedSinceDropMs = json.getLong("elapsed_since_drop_ms"),
            decision = json.stringOrNull("decision"),
            decisionAtMs = json.longOrNull("decision_at_ms"),
            binderState = ShizukuBinderState.valueOf(json.getString("binder_state")),
            inventoryUnavailable = json.getBoolean("inventory_unavailable"),
            writeRefused = json.getBoolean("write_refused"),
            channelConnected = json.booleanOrNull("channel_connected"),
            deviceIdle = json.booleanOrNull("device_idle"),
            batteryPct = json.intOrNull("battery_pct"),
            channelPaired = json.booleanOrNull("channel_paired"),
            channelHeld = json.booleanOrNull("channel_held"),
            appPid = json.intOrNull("app_pid"),
        )
    }
}

internal data class DrillPart2DeathStretch(
    val startedAtMs: Long,
    val endedAtMs: Long,
    val pre: DrillPart2State?,
) {
    fun encode() = JSONObject()
        .put("started_at_ms", startedAtMs)
        .put("ended_at_ms", endedAtMs)
        .put("pre", pre?.encode() ?: JSONObject.NULL)

    companion object {
        fun decode(json: JSONObject) = DrillPart2DeathStretch(
            startedAtMs = json.getLong("started_at_ms"),
            endedAtMs = json.getLong("ended_at_ms"),
            pre = json.optJSONObject("pre")?.let(DrillPart2State::decode),
        )
    }
}

internal data class DrillPart2Result(
    val manifestId: String,
    val startedAtMs: Long,
    val pre: DrillPart2State?,
    val samples: List<DrillPart2Sample> = emptyList(),
    val droppedAtMs: Long? = null,
    val releasedAtMs: Long? = null,
    val releasedElapsedMs: Long? = null,
    val bootCount: Int? = null,
    val post: DrillPart2State? = null,
    val outcome: DrillPart2Outcome? = null,
    val reason: String? = null,
    val reacceptedAtMs: Long? = null,
    val dispatchCount: Int? = null,
    val priorCycles: List<DrillPart2Result> = emptyList(),
    val cycleEndedElapsedMs: Long? = null,
    val dropConfirmed: Boolean = false,
    val observationSession: Boolean = false,
    val uncontrolledRelease: Boolean = false,
    val gates: DrillPart2Gates? = null,
    val lastPassAtMs: Long? = null,
    val lastCheckpointAtMs: Long? = null,
    val lastSampleElapsedMs: Long? = null,
    val samplingFailure: String? = null,
    val samplingFailureAtMs: Long? = null,
    val sessionBootCount: Int? = null,
    val deathStartedAtMs: Long? = null,
    val deathStartedElapsedMs: Long? = null,
    val deathPre: DrillPart2State? = null,
    val deathPreUnknown: Boolean = false,
    val recoveryEvidenceFromMs: Long? = null,
    val closedDeathStretches: List<DrillPart2DeathStretch> = emptyList(),
) {
    fun encode(): JSONObject = JSONObject()
        .put("manifest_id", manifestId)
        .put("started_at_ms", startedAtMs)
        .put("pre", pre?.encode() ?: JSONObject.NULL)
        .put("samples", JSONArray(samples.map(DrillPart2Sample::encode)))
        .put("dropped_at_ms", droppedAtMs ?: JSONObject.NULL)
        .put("released_at_ms", releasedAtMs ?: JSONObject.NULL)
        .put("released_elapsed_ms", releasedElapsedMs ?: JSONObject.NULL)
        .put("boot_count", bootCount ?: JSONObject.NULL)
        .put("post", post?.encode() ?: JSONObject.NULL)
        .put("outcome", outcome?.name ?: JSONObject.NULL)
        .put("reason", reason ?: JSONObject.NULL)
        .put("reaccepted_at_ms", reacceptedAtMs ?: JSONObject.NULL)
        .put("dispatch_count", dispatchCount ?: JSONObject.NULL)
        .put("prior_cycles", JSONArray(priorCycles.map { it.encode() }))
        .put("cycle_ended_elapsed_ms", cycleEndedElapsedMs ?: JSONObject.NULL)
        .put("drop_confirmed", dropConfirmed)
        .put("local_adb_state", if (dropConfirmed) "DEGRADED" else JSONObject.NULL)
        .put("paired", if (dropConfirmed) true else JSONObject.NULL)
        .put("observation_session", observationSession)
        .put("uncontrolled_release", uncontrolledRelease)
        .put("gates", gates?.encode() ?: JSONObject.NULL)
        .put("last_pass_at_ms", lastPassAtMs ?: JSONObject.NULL)
        .put("last_checkpoint_at_ms", lastCheckpointAtMs ?: JSONObject.NULL)
        .put("last_sample_elapsed_ms", lastSampleElapsedMs ?: JSONObject.NULL)
        .put("sampling_failure", samplingFailure ?: JSONObject.NULL)
        .put("sampling_failure_at_ms", samplingFailureAtMs ?: JSONObject.NULL)
        .put("session_boot_count", sessionBootCount ?: JSONObject.NULL)
        .put("death_started_at_ms", deathStartedAtMs ?: JSONObject.NULL)
        .put("death_started_elapsed_ms", deathStartedElapsedMs ?: JSONObject.NULL)
        .put("death_pre", deathPre?.encode() ?: JSONObject.NULL)
        .put("death_pre_unknown", deathPreUnknown)
        .put("recovery_evidence_from_ms", recoveryEvidenceFromMs ?: JSONObject.NULL)
        .put("closed_death_stretches", JSONArray(closedDeathStretches.map(DrillPart2DeathStretch::encode)))

    companion object {
        fun resume(manifestId: String, nowMs: Long, checkpoint: DrillPart2Result?): DrillPart2Result {
            val previous = checkpoint?.takeIf { it.manifestId == manifestId }
            if (previous?.observationSession == true) return previous
            val priorCycles = previous?.let {
                it.priorCycles + it.copy(
                    priorCycles = emptyList(),
                    outcome = it.outcome ?: DrillPart2Outcome.INTERRUPTED,
                )
            }.orEmpty()
            return DrillPart2Result(
                manifestId = manifestId,
                startedAtMs = nowMs,
                pre = null,
                priorCycles = priorCycles,
                observationSession = true,
            )
        }

        fun decode(json: JSONObject): DrillPart2Result {
            val samples = json.getJSONArray("samples")
            return DrillPart2Result(
                manifestId = json.getString("manifest_id"),
                startedAtMs = json.getLong("started_at_ms"),
                pre = json.optJSONObject("pre")?.let(DrillPart2State::decode),
                samples = List(samples.length()) { DrillPart2Sample.decode(samples.getJSONObject(it)) },
                droppedAtMs = json.longOrNull("dropped_at_ms"),
                releasedAtMs = json.longOrNull("released_at_ms"),
                releasedElapsedMs = json.longOrNull("released_elapsed_ms"),
                bootCount = json.intOrNull("boot_count"),
                post = json.optJSONObject("post")?.let(DrillPart2State::decode),
                outcome = json.stringOrNull("outcome")?.let(DrillPart2Outcome::valueOf),
                reason = json.stringOrNull("reason"),
                reacceptedAtMs = json.longOrNull("reaccepted_at_ms"),
                dispatchCount = json.intOrNull("dispatch_count"),
                cycleEndedElapsedMs = json.longOrNull("cycle_ended_elapsed_ms"),
                dropConfirmed = json.optBoolean("drop_confirmed"),
                priorCycles = json.optJSONArray("prior_cycles")?.let { cycles ->
                    List(cycles.length()) { decode(cycles.getJSONObject(it)) }
                }.orEmpty(),
                observationSession = json.optBoolean("observation_session"),
                uncontrolledRelease = json.optBoolean("uncontrolled_release"),
                gates = json.optJSONObject("gates")?.let(DrillPart2Gates::decode),
                lastPassAtMs = json.longOrNull("last_pass_at_ms"),
                lastCheckpointAtMs = json.longOrNull("last_checkpoint_at_ms"),
                lastSampleElapsedMs = json.longOrNull("last_sample_elapsed_ms"),
                samplingFailure = json.stringOrNull("sampling_failure"),
                samplingFailureAtMs = json.longOrNull("sampling_failure_at_ms"),
                sessionBootCount = json.intOrNull("session_boot_count"),
                deathStartedAtMs = json.longOrNull("death_started_at_ms"),
                deathStartedElapsedMs = json.longOrNull("death_started_elapsed_ms"),
                deathPre = json.optJSONObject("death_pre")?.let(DrillPart2State::decode),
                deathPreUnknown = json.optBoolean("death_pre_unknown"),
                recoveryEvidenceFromMs = json.longOrNull("recovery_evidence_from_ms"),
                closedDeathStretches = json.optJSONArray("closed_death_stretches")?.let { stretches ->
                    List(stretches.length()) { DrillPart2DeathStretch.decode(stretches.getJSONObject(it)) }
                }.orEmpty(),
            )
        }
    }
}

internal fun classifyDrillPart2Path(
    pre: DrillPart2State,
    post: DrillPart2State,
    reacceptedAtMs: Long?,
    fromMs: Long,
    toMs: Long,
): DrillPart2Outcome {
    if (post.binderState != ShizukuBinderState.ATTACHED) return DrillPart2Outcome.FAILED
    if (pre.appPid != post.appPid) return DrillPart2Outcome.REGENERATION
    return if (pre.serverIdentity is ShizukuServerIdentity.Present && pre.serverIdentity == post.serverIdentity &&
        reacceptedAtMs != null && reacceptedAtMs in fromMs..toMs
    ) {
        DrillPart2Outcome.REACCEPTANCE
    } else {
        DrillPart2Outcome.FAILED
    }
}

internal data class DrillPart2RecoveryEvidence(val reacceptedAtMs: Long?, val dispatchCount: Int)

internal class DrillPart2Results(context: Context) {
    private val files = context.filesDir
    private val pending = AtomicFile(File(files, PENDING))
    private val lastResult = AtomicFile(File(files, RESULT))

    suspend fun read(): DrillPart2Result? = withContext(Dispatchers.IO) {
        synchronized(fileLock) {
            val checkpoint = readJson(pending)?.let(DrillPart2Result::decode) ?: return@synchronized null
            if (readJson(lastResult)?.optString("manifest_id") == checkpoint.manifestId) {
                pending.delete()
                null
            } else {
                checkpoint
            }
        }
    }

    suspend fun save(result: DrillPart2Result) = withContext(Dispatchers.IO) {
        saveBlocking(result)
    }

    // The firing checkpoint must be visible before the hold is released.
    fun saveBlocking(result: DrillPart2Result) = synchronized(fileLock) {
        writeJson(pending, result.encode())
    }

    suspend fun finish(result: DrillPart2Result) = withContext(Dispatchers.IO) {
        val outcome = requireNotNull(result.outcome)
        EventJournal(File(files, HEAL_EVENTS)).append(
            JSONObject()
                .put("event", "drill_part2_result")
                .put("at_ms", System.currentTimeMillis())
                .put("manifest_id", result.manifestId)
                .put("outcome", outcome.name)
                .put("reason", result.reason ?: JSONObject.NULL),
        ).join()
        synchronized(fileLock) {
            writeJson(lastResult, result.encode())
            if (readJson(pending)?.optString("manifest_id") == result.manifestId) pending.delete()
        }
    }

    suspend fun readRecoveryEvidence(
        fromMs: Long,
        toMs: Long,
        manifestId: String? = null,
    ): DrillPart2RecoveryEvidence =
        withContext(Dispatchers.IO) {
            var reacceptedAtMs: Long? = null
            var dispatchCount = 0
            for (name in listOf("$HEAL_EVENTS.1", HEAL_EVENTS)) {
                try {
                    File(files, name).useLines { lines ->
                        lines.forEach { line ->
                            val event = try {
                                JSONObject(line)
                            } catch (_: JSONException) {
                                return@forEach
                            }
                            val atMs = event.longOrNull("at_ms") ?: return@forEach
                            if (atMs !in fromMs..toMs) return@forEach
                            if (event.optString("event") == REACCEPTED &&
                                (manifestId == null || event.optString("manifest_id") == manifestId)
                            ) {
                                reacceptedAtMs = maxOf(reacceptedAtMs ?: atMs, atMs)
                            }
                            if (event.optString("decision") == SelfRestartDecision.DISPATCH.name) dispatchCount++
                        }
                    }
                } catch (_: FileNotFoundException) {
                    // The journal is empty or rotated between the two file opens.
                }
            }
            DrillPart2RecoveryEvidence(reacceptedAtMs, dispatchCount)
        }

    companion object {
        private const val PENDING = "drill-part2-pending.json"
        private const val RESULT = "drill-part2-result.json"
        private val fileLock = Any()

        fun hasFiringCheckpoint(filesDir: File, manifestId: String?): Boolean = synchronized(fileLock) {
            if (manifestId == null) return@synchronized false
            val pending = readJson(AtomicFile(File(filesDir, PENDING))) ?: return@synchronized false
            pending.optString("manifest_id") == manifestId && !pending.isNull("released_at_ms") &&
                readJson(AtomicFile(File(filesDir, RESULT)))?.optString("manifest_id") !=
                manifestId
        }

        fun readLast(filesDir: File): JSONObject? = synchronized(fileLock) {
            readJson(AtomicFile(File(filesDir, RESULT)))
        }

        private fun readJson(file: AtomicFile): JSONObject? = try {
            JSONObject(file.readFully().toString(Charsets.UTF_8))
        } catch (_: FileNotFoundException) {
            null
        }

        private fun writeJson(file: AtomicFile, json: JSONObject) {
            val output = file.startWrite()
            try {
                output.write(json.toString().toByteArray(Charsets.UTF_8))
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
            // AtomicFile can log rename and sync failures without throwing.
            check(readJson(file)?.toString() == json.toString()) { "Failed to persist drill result" }
        }
    }
}

private const val HEAL_EVENTS = "heal-events.jsonl"
private const val REACCEPTED = "shizuku_binder_reaccepted"

internal suspend fun recordDrillReacceptance(app: Context, identity: ShizukuServerIdentity.Present) {
    val trial = try {
        DrillPart2Results(app).read()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w("DrillPart2", "Could not read reacceptance checkpoint", error)
        return
    }
    trial ?: return
    if (trial.observationSession && trial.outcome != null) return
    val evidenceFromMs = trial.recoveryEvidenceFromMs
        ?: trial.releasedAtMs
        ?: trial.deathStartedAtMs?.takeIf { trial.deathPre != null }
        ?: return
    val now = System.currentTimeMillis()
    if (now < evidenceFromMs) return
    EventJournal { File(app.filesDir, HEAL_EVENTS) }.append(
        JSONObject()
            .put("event", REACCEPTED)
            .put("at_ms", now)
            .put("manifest_id", trial.manifestId)
            .put("server_pid", identity.pid)
            .put("server_start_ticks", identity.startTicks),
    ).join()
}

private fun JSONObject.stringOrNull(name: String) = if (isNull(name)) null else getString(name)
private fun JSONObject.longOrNull(name: String) = if (isNull(name)) null else getLong(name)
private fun JSONObject.intOrNull(name: String) = if (isNull(name)) null else getInt(name)
private fun JSONObject.booleanOrNull(name: String) = if (isNull(name)) null else getBoolean(name)
