package ai.closepaw.rpc

import ai.closepaw.adb.DrillManifestRequirements
import ai.closepaw.adb.DrillManifestStore
import ai.closepaw.app.McpMaintenance
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal object DrillManifestRpc {
    private const val ARM = "drill_arm_manifest"
    private const val DISARM = "drill_disarm"
    private const val STATUS = "drill_manifest_status"
    private const val MAX_RUNTIME_MS = 15_000L

    val methods = setOf(ARM, DISARM, STATUS).associateWith {
        RpcMethod(
            RpcClass.WRITE_RECOVERY, false, RpcRetryPolicy.NEVER_RETRY, MAX_RUNTIME_MS,
            null, RpcUiEffect.NONE, false, false, RpcVerification.OBSERVED, true,
        )
    }

    fun descriptor(method: String): RpcMethodDescriptor? {
        if (method !in methods) return null
        return RpcMethodDescriptor(
            method = method,
            safetyClass = SafetyClass.WRITE_RECOVERY,
            maxRuntimeMs = MAX_RUNTIME_MS,
            uiEffect = UiEffect.NONE,
            exclusionGroup = ADB_RECOVERY_EXCLUSION_GROUP,
            minimumLeaseRemainingMs = MAX_RUNTIME_MS,
            validateParams = {
                if (method == ARM) DrillManifestRequirements.parse(it) != null else it.isEmpty()
            },
            preconditions = { true },
        )
    }

    suspend fun execute(
        request: RpcRequest,
        execution: RpcExecution,
        startedAt: Instant,
        clock: RpcClock,
    ): RpcExecutionResult? {
        if (request.method !in methods) return null
        val worker = McpMaintenance.active ?: fail(RpcErrorCode.PRECONDITION_FAILED, "maintenance_unavailable")
        return withContext(Dispatchers.IO) {
            val filesDir = worker.rpcDrillFilesDir
            val (result, changed) = when (request.method) {
                ARM -> {
                    val requirements = DrillManifestRequirements.parse(request.params)
                        ?: fail(RpcErrorCode.INVALID_ARGUMENT)
                    val manifest = execution.checkedCommit {
                        DrillManifestStore.arm(filesDir, requirements) { !worker.rpcDrillManifestBusy() }
                            ?: fail(RpcErrorCode.PRECONDITION_FAILED, "drill_in_progress")
                    }
                    manifest.toJson() to true
                }
                DISARM -> {
                    if (request.params.isNotEmpty()) fail(RpcErrorCode.INVALID_ARGUMENT)
                    val removed = execution.checkedCommit { DrillManifestStore.disarm(filesDir) }
                    buildJsonObject { put("disarmed", true) } to removed
                }
                else -> {
                    if (request.params.isNotEmpty()) fail(RpcErrorCode.INVALID_ARGUMENT)
                    execution.checkpointDenial()?.let { fail(it.code, it.reason) }
                    DrillManifestStore.status(filesDir) to false
                }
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
    }

    private fun <T> RpcExecution.checkedCommit(effect: () -> T): T = when (val result = commit(effect)) {
        is CommitDecision.Committed -> result.value
        is CommitDecision.Denied -> fail(result.code, result.reason)
    }
}
