package ai.closepaw.app

import ai.closepaw.adb.DrillManifest
import ai.closepaw.adb.DrillManifestStore
import ai.closepaw.adb.canFire
import ai.closepaw.rpc.DrillHoldRpc
import ai.closepaw.rpc.RpcStopAllSignal
import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object DrillPart2 {
    private const val FAST_SAMPLE_MS = 15_000L
    private const val SLOW_SAMPLE_MS = 60_000L
    private const val RECOVERY_MS = 600_000L
    private const val CONTROL_POLL_MS = 1_000L

    private val observation = Mutex()
    @Volatile private var task: Job? = null
    // Accessed only under observation. Disk remains authoritative across process restarts.
    private var checkpoint: DrillPart2Result? = null

    fun busy(context: Context): Boolean =
        task?.isCompleted == false ||
            DrillPart2Results.hasFiringCheckpoint(context.filesDir, DrillManifestStore.peek(context.filesDir)?.id)

    /** Called with the recovery mutex held, including after reconnect and before Shizuku writes. */
    suspend fun onMaintenancePass(context: Context, worker: McpMaintenance) = observation.withLock {
        val observing = try {
            advance(context, worker, maintenancePass = true)
        } catch (error: Exception) {
            releaseHold(worker)
            throw error
        }
        if (!observing || task?.isCompleted == false) return@withLock
        task = worker.rpcDrillScope.launch {
            try {
                while (true) {
                    delay(CONTROL_POLL_MS)
                    if (!observation.withLock { advance(context, worker, maintenancePass = false) }) break
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("DrillPart2", "Drill observation failed", error)
                worker.checkRecovery()
            } finally {
                withContext(NonCancellable) {
                    observation.withLock {
                        releaseHold(worker)
                        checkpoint = null
                    }
                }
            }
        }
    }

    private suspend fun advance(app: Context, worker: McpMaintenance, maintenancePass: Boolean): Boolean {
        val files = app.filesDir
        val manifest = DrillManifestStore.peek(files)
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        if (manifest == null || now < manifest.windowStart) {
            releaseHold(worker)
            checkpoint = null
            return false
        }
        val results = DrillPart2Results(app)
        val saved = checkpoint?.takeIf { it.manifestId == manifest.id } ?: run {
            if (DrillPart2Results.readLast(files)?.optString("manifest_id") == manifest.id) {
                // Final publication precedes consumption. Recover the gap after a process restart.
                DrillManifestStore.consume(files, manifest.id)
                releaseHold(worker)
                return false
            }
            results.read()?.takeIf { it.manifestId == manifest.id }
        }
        if (manifest.consumed && saved?.releasedAtMs == null) {
            releaseHold(worker)
            checkpoint = null
            return false
        }
        var session = if (saved?.releasedAtMs != null) saved.copy(observationSession = true)
            else DrillPart2Result.resume(manifest.id, minOf(now, manifest.windowEnd), saved)

        if (now <= manifest.windowEnd && !manifest.consumed) {
            val before = session
            if (maintenancePass) session = session.copy(lastPassAtMs = now)
            if (RpcStopAllSignal.isRaised()) {
                releaseHold(worker)
                session = afterRelease(worker, session)
            } else {
                session = sampleAndManageHold(app, worker, manifest, results, session, now, elapsed, maintenancePass)
            }
            if (maintenancePass || saved == null || session != before ||
                now - (session.lastCheckpointAtMs ?: session.startedAtMs) !in 0L until SLOW_SAMPLE_MS
            ) session = persist(results, session)
        } else {
            releaseHold(worker)
            val stopped = afterRelease(worker, session)
            session = if (stopped != session) persist(results, stopped) else stopped
            if (session.releasedAtMs != null && session.outcome == null && !manifest.consumed) {
                // Close the observation window while allowing the already-started recovery deadline to run.
                DrillManifestStore.consume(files, manifest.id)
            }
        }

        if (session.releasedAtMs != null && session.outcome == null && !RpcStopAllSignal.isRaised()) {
            val recovered = observeRecovery(app, worker, results, session)
            session = if (recovered != session) persist(results, recovered) else recovered
        }

        if (now <= manifest.windowEnd && !manifest.consumed) return true
        if (session.releasedAtMs != null && session.outcome == null && !RpcStopAllSignal.isRaised()) return true

        if (DrillManifestStore.peek(files)?.id == manifest.id) {
            if (session.releasedAtMs != null && session.outcome == null && RpcStopAllSignal.isRaised()) {
                session = session.copy(outcome = DrillPart2Outcome.INTERRUPTED, reason = "stop_all")
            }
            results.finish(session.windowOutcome())
            DrillManifestStore.consume(files, manifest.id)
        }
        checkpoint = null
        return false
    }

    private suspend fun sampleAndManageHold(
        app: Context,
        worker: McpMaintenance,
        manifest: DrillManifest,
        results: DrillPart2Results,
        session: DrillPart2Result,
        now: Long,
        elapsed: Long,
        maintenancePass: Boolean,
    ): DrillPart2Result {
        val channel = worker.rpcAdbChannel
        val currentBoot: Int?
        val gates: DrillPart2Gates
        val state: DrillPart2State
        val inventory: ShizukuInventory?
        var observed = session
        var sampled = false
        try {
            gates = readGates(app, worker)
            currentBoot = bootCount(app)
            inventory = worker.drillInventory()
            state = observeState(inventory)
            observed = observed.copy(gates = gates)
            val interval = if (session.deathStartedAtMs != null || gates.channelHeld) FAST_SAMPLE_MS else SLOW_SAMPLE_MS
            val last = session.samples.lastOrNull()
            val sinceLastSample = session.lastSampleElapsedMs?.let { elapsed - it }
            if (last == null || sinceLastSample == null || currentBoot != session.sessionBootCount ||
                sinceLastSample !in 0L until interval || last.binderState != state.binderState ||
                (session.pre == null && state.binderState == ShizukuBinderState.ATTACHED &&
                    state.serverIdentity is ShizukuServerIdentity.Present)
            ) {
                if (observed.pre == null && observed.deathStartedAtMs == null &&
                    state.binderState == ShizukuBinderState.UNAVAILABLE
                ) {
                    worker.drillLastReadyServer()?.let { identity ->
                        observed = observed.copy(
                            pre = DrillPart2State(identity, state.appPid, ShizukuBinderState.ATTACHED),
                            bootCount = currentBoot,
                        )
                    }
                }
                val heal = SelfRestartDiagnostics.read(app)
                val sample = DrillPart2Sample(
                    atMs = now,
                    elapsedSinceDropMs = if (last != null && sinceLastSample != null &&
                        currentBoot == session.sessionBootCount && sinceLastSample >= 0L
                    ) last.elapsedSinceDropMs + sinceLastSample else 0L,
                    decision = heal.lastDecision,
                    decisionAtMs = heal.decisionAtMs,
                    binderState = state.binderState,
                    inventoryUnavailable = inventory == ShizukuInventory.Unavailable,
                    writeRefused = worker.drillWriteRefused(),
                    channelConnected = gates.channelConnected,
                    deviceIdle = gates.deviceIdle,
                    batteryPct = gates.batteryPct,
                    channelPaired = gates.channelPaired,
                    channelHeld = gates.channelHeld,
                    appPid = state.appPid,
                )
                observed = observed.recordSample(sample, state, elapsed, currentBoot)
                sampled = true
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return observed.copy(
                samplingFailure = error.javaClass.simpleName,
                samplingFailureAtMs = now,
            )
        }

        if (observed.outcome != null || observed.releasedAtMs != null || RpcStopAllSignal.isRaised()) return observed
        val deathStartedAt = session.deathStartedAtMs
        if (sampled && deathStartedAt != null && session.deathPre != null &&
            state.binderState == ShizukuBinderState.ATTACHED
        ) {
            val recovering = observed.copy(
                releasedAtMs = now,
                releasedElapsedMs = elapsed,
                recoveryEvidenceFromMs = deathStartedAt,
                uncontrolledRelease = true,
            )
            val savedRecovery = persist(results, recovering)
            releaseHold(worker)
            return afterRelease(worker, savedRecovery)
        }

        val openDeathAt = observed.deathStartedAtMs
        if (sampled && openDeathAt != null && observed.deathPre != null &&
            observed.samples.hasQualifyingSkip(openDeathAt)
        ) {
            val qualified = channel.withDrillHold { hold, _ ->
                val releaseAt = System.currentTimeMillis()
                if (releaseAt > manifest.windowEnd || RpcStopAllSignal.isRaised() || worker.drillWriteRefused() ||
                    ShizukuReadiness.assess().binderState != ShizukuBinderState.UNAVAILABLE ||
                    worker.drillInventory() != ShizukuInventory.Unavailable
                ) return@withDrillHold null
                DrillManifestStore.withArmed(app.filesDir, manifest.id) {
                    val owned = hold.current?.takeIf { it.windowManifestId == manifest.id }
                    observed.copy(
                        releasedAtMs = releaseAt,
                        releasedElapsedMs = SystemClock.elapsedRealtime(),
                        lastCheckpointAtMs = releaseAt,
                        recoveryEvidenceFromMs = openDeathAt.takeIf { owned == null },
                        uncontrolledRelease = owned == null,
                    ).also {
                        results.saveBlocking(it)
                        checkpoint = it
                        owned?.let { DrillHoldRpc.release(worker, hold, it, "explicit") }
                    }
                }
            }
            if (qualified != null) {
                worker.checkRecovery()
                return afterRelease(worker, qualified)
            }
        }

        val canArm = gates.channelPaired && gates.channelConnected && !gates.channelHeld &&
            manifest.canFire(now, gates.batteryPct, gates.deviceIdle) &&
            (state.binderState == ShizukuBinderState.UNAVAILABLE ||
                (observed.deathStartedAtMs == null && state.binderState == ShizukuBinderState.ATTACHED &&
                    state.serverIdentity is ShizukuServerIdentity.Present)) &&
            worker.rpcDrillCanArm()
        if (maintenancePass && canArm) {
            // Publish the sample before making the active intervention.
            observed = armHold(app, worker, manifest, persist(results, observed))
        } else if (!maintenancePass &&
            ((canArm && (sampled || session.gates != gates)) ||
                (sampled && state.binderState == ShizukuBinderState.UNAVAILABLE))
        ) {
            // Let normal maintenance refresh inventory/diagnostics and perform any arming under its mutex.
            worker.checkRecovery()
        }
        return observed
    }

    private suspend fun armHold(
        app: Context,
        worker: McpMaintenance,
        manifest: DrillManifest,
        session: DrillPart2Result,
    ): DrillPart2Result = worker.rpcAdbChannel.withDrillHold { hold, prepareDrop ->
        if (hold.current != null) return@withDrillHold session
        val channel = worker.rpcAdbChannel
        val disconnect = DrillManifestStore.withArmed(app.filesDir, manifest.id) {
            val gates = readGates(app, worker)
            val state = observeState(worker.drillInventory())
            val allowedBinderState = when (state.binderState) {
                ShizukuBinderState.UNAVAILABLE -> session.deathStartedAtMs != null
                ShizukuBinderState.ATTACHED ->
                    session.deathStartedAtMs == null && state.serverIdentity is ShizukuServerIdentity.Present
                ShizukuBinderState.RECEIVED -> false
            }
            if (!allowedBinderState || !gates.channelPaired || !gates.channelConnected ||
                !manifest.canFire(System.currentTimeMillis(), gates.batteryPct, gates.deviceIdle) ||
                RpcStopAllSignal.isRaised() || !worker.rpcDrillCanArm()
            ) null else prepareDrop {
                hold.begin(SystemClock.elapsedRealtime(), manifest.id)
            }
        } ?: return@withDrillHold session
        val owned = checkNotNull(hold.current)
        withContext(NonCancellable) {
            try {
                hold.record("arm", owned, owned.armedAt)
                disconnect()
                val droppedElapsed = SystemClock.elapsedRealtime()
                owned.markDropped(droppedElapsed)
                hold.record("drop", owned, droppedElapsed)
                DrillHoldRpc.watchRelease(worker, hold, owned)
                worker.checkRecovery()
                session.copy(
                    droppedAtMs = session.droppedAtMs ?: System.currentTimeMillis(),
                    dropConfirmed = session.dropConfirmed || worker.drillAdbDegraded(),
                    gates = session.gates?.copy(channelConnected = channel.isConnected(), channelHeld = channel.isDrillHeld()),
                )
            } catch (error: Exception) {
                DrillHoldRpc.release(worker, hold, owned, "explicit")
                session.copy(
                    samplingFailure = "hold_arm:${error.javaClass.simpleName}",
                    samplingFailureAtMs = System.currentTimeMillis(),
                )
            }
        }
    }

    private fun afterRelease(worker: McpMaintenance, session: DrillPart2Result): DrillPart2Result {
        val channel = worker.rpcAdbChannel
        return session.copy(gates = session.gates?.copy(
            channelConnected = channel.isConnected(),
            channelHeld = channel.isDrillHeld(),
        ))
    }

    private suspend fun releaseHold(worker: McpMaintenance): Unit = withContext(NonCancellable) {
        val channel = worker.rpcAdbChannel
        if (channel.isDrillHeld()) channel.withDrillHold { hold, _ ->
            hold.current?.takeIf { it.windowManifestId != null }?.let {
                DrillHoldRpc.release(worker, hold, it, "explicit")
            }
        }
    }

    private suspend fun persist(results: DrillPart2Results, session: DrillPart2Result): DrillPart2Result {
        val saved = session.copy(lastCheckpointAtMs = System.currentTimeMillis())
        results.save(saved)
        checkpoint = saved
        return saved
    }

    /** One recovery poll. Keeping it bounded lets us continue sampling and persist maintenance passes. */
    private suspend fun observeRecovery(
        app: Context,
        worker: McpMaintenance,
        results: DrillPart2Results,
        firing: DrillPart2Result,
    ): DrillPart2Result {
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val releasedAt = checkNotNull(firing.releasedAtMs)
        val releasedElapsed = checkNotNull(firing.releasedElapsedMs)
        val sameBoot = firing.bootCount?.let { it == bootCount(app) } == true
        val expired = if (sameBoot) elapsed - releasedElapsed >= RECOVERY_MS
            else now !in releasedAt..(releasedAt + RECOVERY_MS)
        val post = observeState(worker.drillInventory())
        if (post.binderState != ShizukuBinderState.ATTACHED && !expired) return firing
        val evidenceUntil = minOf(now, releasedAt + RECOVERY_MS)
        val evidenceFrom = firing.recoveryEvidenceFromMs ?: releasedAt
        val evidence = results.readRecoveryEvidence(evidenceFrom, evidenceUntil, firing.manifestId)
        val recovered = firing.withRecovery(post, evidence, evidenceFrom, evidenceUntil)
        return when {
            recovered.outcome != DrillPart2Outcome.FAILED -> recovered
            expired -> recovered.copy(reason = "recovery_deadline")
            else -> firing
        }
    }

    private fun observeState(inventory: ShizukuInventory?): DrillPart2State = DrillPart2State(
        serverIdentity = when (inventory) {
            is ShizukuInventory.One -> inventory.identity
            ShizukuInventory.Absent -> ShizukuServerIdentity.Absent
            else -> null
        },
        appPid = Process.myPid(),
        binderState = ShizukuReadiness.assess().binderState,
    )

    private fun readGates(app: Context, worker: McpMaintenance): DrillPart2Gates {
        val channel = worker.rpcAdbChannel
        return DrillPart2Gates(
            channelPaired = channel.paired,
            channelConnected = channel.isConnected(),
            channelHeld = channel.isDrillHeld(),
            deviceIdle = app.getSystemService(PowerManager::class.java)?.isDeviceIdleMode == true,
            batteryPct = app.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1,
        )
    }

    private fun bootCount(app: Context): Int? =
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 }
}
