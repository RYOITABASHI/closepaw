package ai.closepaw.app

import ai.closepaw.adb.DrillManifest
import ai.closepaw.adb.DrillManifestAction
import ai.closepaw.adb.DrillManifestStore
import ai.closepaw.adb.LocalAdbHold
import ai.closepaw.adb.nextAction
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
import kotlinx.coroutines.withContext

/** Driven by maintenance, with the long observations outside the recovery mutex. */
internal object DrillPart2 {
    private const val SAMPLE_MS = 15_000L
    private const val RELEASE_BY_MS = 270_000L
    private const val RECOVERY_MS = 600_000L
    private const val CONTROL_POLL_MS = 1_000L

    private var task: Job? = null

    @Synchronized
    fun busy(context: Context): Boolean =
        task?.isCompleted == false || DrillPart2Results.hasFiringCheckpoint(context.filesDir)

    @Synchronized
    fun onMaintenancePass(context: Context, worker: McpMaintenance) {
        if (task?.isCompleted == false) return
        task = worker.rpcDrillScope.launch {
            try {
                evaluate(context, worker)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("DrillPart2", "Drill evaluation failed", error)
            }
        }
    }

    private suspend fun evaluate(app: Context, worker: McpMaintenance) {
        val files = app.filesDir
        val results = DrillPart2Results(app)
        val pending = results.read()
        if (pending?.releasedAtMs != null) {
            observeRecovery(app, worker, results, pending)
            return
        }
        val manifest = DrillManifestStore.peek(files) ?: return
        if (manifest.consumed) return
        // Final publication precedes consumption. Recover if the process stopped between them.
        if (DrillPart2Results.readLast(files)?.optString("manifest_id") == manifest.id) {
            DrillManifestStore.consume(files, manifest.id)
            return
        }

        val checkpoint = pending?.takeIf { it.manifestId == manifest.id }
        val cycles = checkpoint?.let {
            it.priorCycles + it.copy(
                priorCycles = emptyList(),
                outcome = it.outcome ?: DrillPart2Outcome.INTERRUPTED,
            )
        }.orEmpty()
        val now = System.currentTimeMillis()
        when (action(app, manifest, now)) {
            DrillManifestAction.WAIT -> Unit
            DrillManifestAction.FINISH_WINDOW -> finishWindow(app, manifest, results, cycles)
            DrillManifestAction.START_CYCLE -> {
                val lastCycleEnd = checkpoint?.cycleEndedElapsedMs
                if (lastCycleEnd != null && checkpoint.bootCount == bootCount(app) &&
                    SystemClock.elapsedRealtime() - lastCycleEnd in 0L until SAMPLE_MS
                ) return
                val cycle = runCycle(app, worker, manifest, results, cycles) ?: return
                if (cycle.releasedAtMs != null) {
                    observeRecovery(app, worker, results, cycle)
                } else if (System.currentTimeMillis() > manifest.windowEnd) {
                    finishWindow(app, manifest, results, cycles + cycle.copy(priorCycles = emptyList()))
                }
            }
        }
    }

    private suspend fun finishWindow(
        app: Context,
        manifest: DrillManifest,
        results: DrillPart2Results,
        cycles: List<DrillPart2Result>,
    ) {
        if (DrillManifestStore.peek(app.filesDir)?.id != manifest.id) return
        results.finish(DrillPart2Result(
            manifestId = manifest.id,
            startedAtMs = cycles.firstOrNull()?.startedAtMs ?: manifest.windowStart,
            pre = null,
            priorCycles = cycles,
            outcome = DrillPart2Outcome.NO_NATURAL_DEATH_IN_WINDOW,
        ))
        DrillManifestStore.consume(app.filesDir, manifest.id)
    }

    private suspend fun runCycle(
        app: Context,
        worker: McpMaintenance,
        manifest: DrillManifest,
        results: DrillPart2Results,
        cycles: List<DrillPart2Result>,
    ): DrillPart2Result? {
        val channel = worker.rpcAdbChannel
        var trial: LocalAdbHold.Trial? = null
        var owner: LocalAdbHold? = null
        try {
            var cycle = worker.withRpcRecoveryWrite {
                val now = System.currentTimeMillis()
                if (!worker.rpcDrillCanArm() || action(app, manifest, now) != DrillManifestAction.START_CYCLE ||
                    !channel.paired || !channel.isConnected()
                ) return@withRpcRecoveryWrite null
                val pre = observeState(worker)
                // Establish that the server was alive before attempting to capture its death.
                if (pre.serverIdentity !is ShizukuServerIdentity.Present ||
                    pre.binderState != ShizukuBinderState.ATTACHED
                ) return@withRpcRecoveryWrite null
                val initial = DrillPart2Result(
                    manifestId = manifest.id, startedAtMs = now, pre = pre,
                    bootCount = bootCount(app), priorCycles = cycles,
                )
                channel.withDrillHold { hold, prepareDrop ->
                    if (hold.current != null || !channel.isConnected()) return@withDrillHold null
                    results.save(initial)
                    val disconnect = DrillManifestStore.withArmed(app.filesDir, manifest.id) {
                        if (!worker.rpcDrillCanArm() ||
                            action(app, manifest, System.currentTimeMillis()) != DrillManifestAction.START_CYCLE
                        ) null else prepareDrop {
                            owner = hold
                            trial = hold.begin(SystemClock.elapsedRealtime())
                        }
                    } ?: return@withDrillHold null
                    val owned = checkNotNull(trial)
                    hold.record("arm", owned, owned.armedAt)
                    try {
                        disconnect()
                    } catch (error: Exception) {
                        DrillHoldRpc.release(worker, hold, owned, "explicit")
                        return@withDrillHold initial.copy(
                            outcome = DrillPart2Outcome.DROP_UNCONFIRMED,
                            reason = "transport_disconnect_failed",
                        )
                    }
                    owned.markDropped(SystemClock.elapsedRealtime())
                    hold.record("drop", owned, checkNotNull(owned.droppedAt))
                    DrillHoldRpc.watchRelease(worker, hold, owned)
                    if (!worker.drillAdbDegraded()) {
                        DrillHoldRpc.release(worker, hold, owned, "explicit")
                        return@withDrillHold initial.copy(outcome = DrillPart2Outcome.DROP_UNCONFIRMED)
                    }
                    initial.copy(
                        droppedAtMs = System.currentTimeMillis(),
                        dropConfirmed = true,
                    ).also { results.save(it) }
                }
            } ?: return null

            if (cycle.outcome == null) {
                worker.checkRecovery()
                val owned = checkNotNull(trial)
                val dropped = checkNotNull(owned.droppedAt)
                val droppedAtMs = checkNotNull(cycle.droppedAtMs)
                var nextSample = dropped
                while (true) {
                    val elapsed = SystemClock.elapsedRealtime()
                    val now = System.currentTimeMillis()
                    if (now > manifest.windowEnd || elapsed - dropped >= RELEASE_BY_MS) break
                    if (RpcStopAllSignal.isRaised() || owner?.current !== owned || !channel.isDrillHeld() ||
                        DrillManifestStore.peek(app.filesDir)?.id != manifest.id
                    ) {
                        cycle = cycle.copy(outcome = DrillPart2Outcome.INTERRUPTED)
                        break
                    }
                    if (elapsed >= nextSample) {
                        nextSample = elapsed + SAMPLE_MS
                        val heal = SelfRestartDiagnostics.read(app)
                        val sample = DrillPart2Sample(
                            atMs = now,
                            elapsedSinceDropMs = elapsed - dropped,
                            decision = heal.lastDecision,
                            decisionAtMs = heal.decisionAtMs,
                            binderState = ShizukuReadiness.assess().binderState,
                            inventoryUnavailable = worker.drillInventory() == ShizukuInventory.Unavailable,
                            writeRefused = worker.drillWriteRefused(),
                        )
                        cycle = cycle.copy(samples = cycle.samples + sample)
                        if (cycle.samples.hasQualifyingSkip(droppedAtMs)) {
                            val released = channel.withDrillHold { hold, _ ->
                                if (hold.current !== owned || !hold.blocksReconnect() ||
                                    SystemClock.elapsedRealtime() - dropped >= RELEASE_BY_MS ||
                                    System.currentTimeMillis() > manifest.windowEnd || worker.drillWriteRefused() ||
                                    ShizukuReadiness.assess().binderState != ShizukuBinderState.UNAVAILABLE ||
                                    worker.drillInventory() != ShizukuInventory.Unavailable
                                ) return@withDrillHold null
                                DrillManifestStore.withArmed(app.filesDir, manifest.id) {
                                    cycle.copy(
                                        releasedAtMs = System.currentTimeMillis(),
                                        releasedElapsedMs = SystemClock.elapsedRealtime(),
                                    ).also {
                                        results.saveBlocking(it)
                                        DrillHoldRpc.release(worker, hold, owned, "explicit")
                                    }
                                }
                            }
                            if (released != null) return released
                        }
                        results.save(cycle)
                    }
                    delay(CONTROL_POLL_MS)
                }
            }
            cycle = cycle.copy(outcome = cycle.outcome ?: DrillPart2Outcome.NO_NATURAL_DEATH)
            trial?.let { owned ->
                channel.withDrillHold { hold, _ -> DrillHoldRpc.release(worker, hold, owned, "explicit") }
            }
            return cycle.copy(cycleEndedElapsedMs = SystemClock.elapsedRealtime()).also { results.save(it) }
        } finally {
            val owned = trial
            if (owned != null) withContext(NonCancellable) {
                channel.withDrillHold { hold, _ -> DrillHoldRpc.release(worker, hold, owned, "explicit") }
            }
        }
    }

    private suspend fun observeRecovery(
        app: Context,
        worker: McpMaintenance,
        results: DrillPart2Results,
        firing: DrillPart2Result,
    ) {
        val releasedAt = checkNotNull(firing.releasedAtMs)
        val releasedElapsed = checkNotNull(firing.releasedElapsedMs)
        val pre = checkNotNull(firing.pre)
        val sameBoot = firing.bootCount?.let { it == bootCount(app) } == true
        while (true) {
            val elapsed = SystemClock.elapsedRealtime()
            val now = System.currentTimeMillis()
            val expired = if (sameBoot) elapsed - releasedElapsed >= RECOVERY_MS
                else now !in releasedAt..(releasedAt + RECOVERY_MS)
            val post = observeState(worker)
            if (post.binderState == ShizukuBinderState.ATTACHED || expired) {
                val evidenceUntil = minOf(now, releasedAt + RECOVERY_MS)
                val evidence = results.readRecoveryEvidence(releasedAt, evidenceUntil, firing.manifestId)
                val outcome = classifyDrillPart2Path(pre, post, evidence.reacceptedAtMs, releasedAt, evidenceUntil)
                if (outcome != DrillPart2Outcome.FAILED || expired) {
                    results.finish(firing.copy(
                        post = post,
                        outcome = outcome,
                        reason = if (outcome == DrillPart2Outcome.FAILED) "recovery_deadline" else null,
                        reacceptedAtMs = evidence.reacceptedAtMs,
                        dispatchCount = evidence.dispatchCount,
                    ))
                    DrillManifestStore.consume(app.filesDir, firing.manifestId)
                    return
                }
            }
            delay(CONTROL_POLL_MS)
        }
    }

    private fun observeState(worker: McpMaintenance): DrillPart2State = DrillPart2State(
        serverIdentity = when (val inventory = worker.drillInventory()) {
            is ShizukuInventory.One -> inventory.identity
            ShizukuInventory.Absent -> ShizukuServerIdentity.Absent
            else -> null
        },
        appPid = Process.myPid(),
        binderState = ShizukuReadiness.assess().binderState,
    )

    private fun action(app: Context, manifest: DrillManifest, now: Long): DrillManifestAction {
        if (now !in manifest.windowStart..manifest.windowEnd) return manifest.nextAction(now, -1, false)
        val battery = app.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val idle = manifest.requireIdle &&
            app.getSystemService(PowerManager::class.java)?.isDeviceIdleMode == true
        return manifest.nextAction(now, battery, idle)
    }

    private fun bootCount(app: Context): Int? =
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 }
}
