package ai.closepaw.rpc

import ai.closepaw.adb.LocalAdbHold
import ai.closepaw.app.McpMaintenance
import android.os.SystemClock
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DRILL_RPC_ENABLED = true

internal object DrillHoldRpc {
    private const val METHOD = "drill_hold_local_adb"
    private const val MAX_RUNTIME_MS = 15_000L

    val methods = mapOf(
        METHOD to RpcMethod(
            RpcClass.WRITE_RECOVERY, false, RpcRetryPolicy.NEVER_RETRY, MAX_RUNTIME_MS,
            null, RpcUiEffect.NONE, false, false, RpcVerification.OBSERVED, true,
        ),
    ) + DrillManifestRpc.methods

    fun descriptor(method: String): RpcMethodDescriptor? {
        if (method != METHOD) return DrillManifestRpc.descriptor(method)
        return RpcMethodDescriptor(
            method = METHOD,
            safetyClass = SafetyClass.WRITE_RECOVERY,
            maxRuntimeMs = MAX_RUNTIME_MS,
            uiEffect = UiEffect.NONE,
            exclusionGroup = ADB_RECOVERY_EXCLUSION_GROUP,
            minimumLeaseRemainingMs = MAX_RUNTIME_MS,
            validateParams = { it.keys == setOf("action") && it.action() in setOf("arm", "status", "release") },
            preconditions = { true },
        )
    }

    suspend fun execute(
        request: RpcRequest,
        execution: RpcExecution,
        startedAt: Instant,
        clock: RpcClock,
    ): RpcExecutionResult? {
        if (request.method != METHOD) return DrillManifestRpc.execute(request, execution, startedAt, clock)
        val action = request.params.action()
        val worker = McpMaintenance.active ?: fail(RpcErrorCode.PRECONDITION_FAILED, "maintenance_unavailable")
        val channel = worker.rpcAdbChannel
        suspend fun executeOnChannel(): RpcExecutionResult =
            channel.withDrillHold { hold, prepareDrop ->
                val changed = when (action) {
                    "arm" -> {
                        val (trial, disconnect) = execution.checkedCommit {
                            if (hold.current != null) fail(RpcErrorCode.PRECONDITION_FAILED, "hold_already_armed")
                            if (!worker.rpcDrillCanArm()) fail(RpcErrorCode.PRECONDITION_FAILED, "recovery_not_idle_or_enabled")
                            val drop = prepareDrop {
                                hold.begin(SystemClock.elapsedRealtime())
                            } ?: fail(RpcErrorCode.PRECONDITION_FAILED, "adb_not_authenticated")
                            checkNotNull(hold.current) to drop
                        }
                        // Once committed, finish the drop even if the RPC transport goes away.
                        withContext(NonCancellable) {
                            hold.record("arm", trial, trial.armedAt)
                            try {
                                disconnect()
                            } catch (_: Exception) {
                                release(worker, hold, trial, "disconnect_failed")
                                return@withContext
                            }
                            trial.markDropped(SystemClock.elapsedRealtime())
                            hold.record("drop", trial, checkNotNull(trial.droppedAt))
                            watchRelease(worker, hold, trial)
                        }
                        if (trial.droppedAt == null) {
                            return@withDrillHold RpcExecutionResult(
                                RpcResponse.failure(
                                    request.requestId, clock.wallTime(), RpcErrorCode.RESULT_UNKNOWN,
                                    "transport_disconnect_failed",
                                ),
                                EffectVerification.UNKNOWN,
                            )
                        }
                        worker.checkRecovery()
                        true
                    }
                    "release" -> {
                        val trial = execution.checkedCommit {
                            hold.current?.takeIf(hold::clear)
                        }
                        if (trial != null) finishRelease(worker, hold, trial, "explicit")
                        trial != null
                    }
                    "status" -> {
                        execution.checkpointDenial()?.let { fail(it.code, it.reason) }
                        false
                    }
                    else -> fail(RpcErrorCode.INVALID_ARGUMENT)
                }
                val trial = hold.current?.takeIf { hold.blocksReconnect() }
                val result = buildJsonObject {
                    put("held", trial != null)
                    put("connected", channel.isConnected())
                    put("armed_elapsed_ms", trial?.armedAt)
                    put("dropped_elapsed_ms", trial?.droppedAt)
                    put("expires_elapsed_ms", trial?.expiresAt)
                }
                RpcExecutionResult(buildJsonObject {
                    put("request_id", request.requestId)
                    put("phase", "FINAL")
                    put("status", "SUCCEEDED")
                    put("started_at", startedAt.toString())
                    put("finished_at", clock.wallTime().toString())
                    put("result", result)
                    put("effect", buildJsonObject {
                        put("changed", changed)
                        put("verification", "OBSERVED")
                    })
                }, EffectVerification.OBSERVED)
            }
        return if (action == "status") executeOnChannel() else worker.withRpcRecoveryWrite { executeOnChannel() }
    }

    internal fun watchRelease(worker: McpMaintenance, hold: LocalAdbHold, trial: LocalAdbHold.Trial) {
        trial.releaseJob = worker.rpcDrillScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var reason = "worker_stopped"
            try {
                suspend fun awaitStop() = RpcStopAllSignal.transitions.onSubscription {
                    if (RpcStopAllSignal.isRaised()) emit(true)
                }.first { it }
                val expiresAt = trial.expiresAt
                val stopped = if (expiresAt == null) awaitStop() else {
                    withTimeoutOrNull(expiresAt - SystemClock.elapsedRealtime()) { awaitStop() }
                }
                reason = if (stopped == true) "stop_all" else "expired"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                // Release even if a long recovery pass owns recoveryCheck or the worker is stopping.
                withContext(NonCancellable) {
                    worker.rpcAdbChannel.withDrillHold { _, _ ->
                        release(worker, hold, trial, reason)
                    }
                }
            }
        }
    }

    internal fun release(worker: McpMaintenance, hold: LocalAdbHold, trial: LocalAdbHold.Trial, reason: String) {
        if (hold.clear(trial)) finishRelease(worker, hold, trial, reason)
    }

    private fun finishRelease(worker: McpMaintenance, hold: LocalAdbHold, trial: LocalAdbHold.Trial, reason: String) {
        hold.record("release", trial, SystemClock.elapsedRealtime(), reason)
        worker.checkRecovery()
        if (reason == "explicit") trial.releaseJob?.cancel()
    }

    private fun JsonObject.action(): String? =
        (get("action") as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun <T> RpcExecution.checkedCommit(effect: () -> T): T = when (val result = commit(effect)) {
        is CommitDecision.Committed -> result.value
        is CommitDecision.Denied -> fail(result.code, result.reason)
    }
}
