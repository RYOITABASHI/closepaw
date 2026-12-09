package ai.closepaw.rpc

import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/**
 * Method executor (integration): squad C's method layer (RpcMethods catalog,
 * RpcDevice state source, RpcStateJson builders) running on squad B's
 * canonical dispatcher/gate/ledger.
 *
 * The executor is the `execute` lambda of [RpcDispatcher.dispatch]. Squad B's
 * dispatcher owns admission (ledger), the write gate, lanes, deadlines and
 * the durable finish; this class owns only the method bodies. Deliberate
 * failures are RETURNED as FINAL failure bodies with
 * [EffectVerification.NOT_APPLIED] — never thrown — because squad B's
 * dispatcher turns a thrown exception into RESULT_UNKNOWN once a request has
 * started. CancellationException is always rethrown (squad B records the
 * interruption itself).
 *
 * Divergences from squad C's retired dispatcher, by design of the canonical
 * stack: an explicitly cancelled in-flight execution is recorded by the
 * ledger as RESULT_UNKNOWN once started (design 6.6.6), not CANCELLED;
 * CANCELLED survives only as the outcome string of a cancel_request result
 * and in the VM queue's local-cancel path. Squad C's FAILED status for
 * effect-time precondition failures becomes REJECTED via
 * [RpcResponse.failure]'s canonical code-to-status mapping.
 */
internal class RpcMethodExecutor(
    private val device: RpcDevice,
    private val channelProvider: RpcChannelStateProvider,
    private val ledger: RpcLedger,
    private val deviceId: String,
    private val clock: RpcClock,
    private val stopAll: () -> Boolean?,
) {
    private class InFlight(val method: String, val job: Job)

    private val inFlight = ConcurrentHashMap<String, InFlight>()

    /**
     * Track the lifecycle job that runs a request's dispatch so
     * cancel_request can stop it. Called by the channel runtime (the pump)
     * for every offered request; the executor itself never registers, so a
     * request still queued on squad B's write lane — admitted nowhere yet —
     * is cancellable through the same entry.
     */
    fun track(requestId: String, method: String, job: Job) {
        inFlight.putIfAbsent(requestId, InFlight(method, job))
    }

    fun untrack(requestId: String, job: Job) {
        synchronized(inFlight) {
            if (inFlight[requestId]?.job === job) inFlight.remove(requestId)
        }
    }

    suspend fun execute(request: RpcRequest, execution: RpcExecution): RpcExecutionResult {
        val startedAt = clock.wallTime()
        return try {
            when (request.method) {
                "set_wireless_debugging" -> writeWireless(request, execution, startedAt)
                "restart_local_adb" -> writeRestart(request, execution, startedAt)
                else -> {
                    val drill = if (DRILL_RPC_ENABLED) DrillHoldRpc.execute(request, execution, startedAt, clock) else null
                    drill ?: read(request, startedAt)
                }
            }
        } catch (failure: RpcMethodExecutorFailure) {
            RpcExecutionResult(
                RpcResponse.failure(request.requestId, clock.wallTime(), failure.code, failure.reason),
                EffectVerification.NOT_APPLIED,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            RpcExecutionResult(
                RpcResponse.failure(request.requestId, clock.wallTime(), RpcErrorCode.INTERNAL_ERROR),
                EffectVerification.NOT_APPLIED,
            )
        }
    }

    // -- reads (ported from squad C's dispatcher read()) --

    private suspend fun read(request: RpcRequest, startedAt: Instant): RpcExecutionResult {
        val params = request.params
        val result = when (request.method) {
            "get_request_status", "cancel_request" -> {
                params.only("request_id")
                val raw = params.string("request_id") ?: fail(RpcErrorCode.INVALID_ARGUMENT)
                val id = try {
                    UUID.fromString(raw)
                } catch (_: IllegalArgumentException) {
                    fail(RpcErrorCode.INVALID_ARGUMENT)
                }
                if (!id.toString().equals(raw, ignoreCase = true)) fail(RpcErrorCode.INVALID_ARGUMENT)
                if (request.method == "cancel_request") cancel(id.toString()) else requestStatus(id.toString())
            }
            "get_service_health" -> {
                params.only("service")
                val service = RpcService.entries.firstOrNull { it.name == params.string("service") }
                    ?: fail(RpcErrorCode.INVALID_ARGUMENT)
                val observation = if (service == RpcService.RPC_CHANNEL) {
                    channelProvider.current().health()
                } else {
                    device.snapshot().services[service]
                }
                serviceHealth(service, observation, clock.wallTime())
            }
            else -> {
                params.only()
                when (request.method) {
                    "get_device_state" -> device.snapshot().deviceState(channelProvider.current(), stopAll())
                    "get_wireless_debugging_state" -> device.snapshot().wirelessState()
                    "get_local_adb_state" -> device.localAdbState().json()
                    "get_capabilities" -> capabilities(device.snapshot(), channelProvider.current(), stopAll())
                    "get_rpc_health" -> channelProvider.current().json()
                    else -> fail(RpcErrorCode.UNKNOWN_METHOD)
                }
            }
        }
        return RpcExecutionResult(successBody(request, startedAt, result, null), EffectVerification.OBSERVED)
    }

    // -- writes (ported from squad C's dispatcher write()) --

    private suspend fun writeWireless(
        request: RpcRequest,
        execution: RpcExecution,
        startedAt: Instant,
    ): RpcExecutionResult {
        val enabled = request.params.boolean("enabled") ?: fail(RpcErrorCode.INVALID_ARGUMENT)
        val verify = request.params.boolean("verify_listener")
        return device.withRecoveryWrite {
            val snapshot = device.snapshot()
            // Effect-time precondition re-check; the gate already evaluated
            // the same condition at admission (registry preconditions).
            if (!(snapshot.wirelessEnabled != null &&
                    (enabled != true || snapshot.wifiAvailable == true) &&
                    (enabled == snapshot.wirelessEnabled || snapshot.canWriteSettings == true))
            ) {
                fail(RpcErrorCode.PRECONDITION_FAILED)
            }
            execution.checkpointDenial()?.let { fail(it.code, it.reason) }
            val changed = snapshot.wirelessEnabled != enabled
            if (changed) {
                // The settings put is a single synchronous-scale effect, so
                // it runs inside the gate's commit: squad B revalidates
                // STOP-ALL under the shared transition lock at the exact
                // commit point (design 13 spike 5 — no check-to-commit gap).
                when (val commit = execution.commit {
                    runBlocking { device.setWirelessDebugging(enabled) }
                }) {
                    is CommitDecision.Denied -> fail(commit.code, commit.reason)
                    is CommitDecision.Committed -> Unit
                }
            }
            if (device.wirelessSetting() != enabled) fail(RpcErrorCode.PRECONDITION_FAILED)
            val observed = if (verify == true) {
                withTimeoutOrNull(2_000) { device.observeWirelessListener(enabled) }
            } else {
                null
            }
            // An advertisement proves presence. A bounded scan without one
            // does not prove absence. (Squad C's rule, kept.)
            val verification = if (enabled && observed == true) {
                RpcVerification.OBSERVED
            } else {
                RpcVerification.READ_BACK
            }
            val body = successBody(request, startedAt, buildJsonObject {
                put("enabled", enabled)
                put("listener_observed", observed)
            }, RpcEffect(changed, verification))
            // Ledger-level verification is OBSERVED for every successful
            // write: the effect (the setting's value) was directly read
            // back above. The listener observation stays a separate,
            // explicitly reported field — it is not folded into the
            // ledger's effect verification.
            RpcExecutionResult(body, EffectVerification.OBSERVED)
        }
    }

    private suspend fun writeRestart(
        request: RpcRequest,
        execution: RpcExecution,
        startedAt: Instant,
    ): RpcExecutionResult {
        return device.withRecoveryWrite {
            execution.checkpointDenial()?.let { fail(it.code, it.reason) }
            val reconnected = try {
                device.reconnectAdb {
                    // Last gate before the current client generation is
                    // dropped (squad C re-ran its authorize() here; the
                    // canonical equivalent is a fresh precondition check
                    // plus the gate checkpoint under the shared lock).
                    if (device.snapshot().adb.paired != true) {
                        throw GateAbort(RpcErrorCode.PRECONDITION_FAILED)
                    }
                    execution.checkpointDenial()?.let { throw GateAbort(it.code, it.reason) }
                }
            } catch (abort: GateAbort) {
                fail(abort.code, abort.reason)
            }
            if (!reconnected) fail(RpcErrorCode.PRECONDITION_FAILED)
            val body = successBody(
                request, startedAt, device.localAdbState().json(),
                RpcEffect(true, RpcVerification.AUTHENTICATED),
            )
            // AUTHENTICATED (a fresh, identity-probed client generation)
            // maps to OBSERVED at the ledger: the new connection state was
            // directly observed, which is what the ledger's terminal rule
            // for write success requires.
            RpcExecutionResult(body, EffectVerification.OBSERVED)
        }
    }

    // -- get_request_status / cancel_request against the durable ledger --

    private fun requestStatus(targetId: String): JsonObject =
        statusJson(targetId, ledger.lookup(deviceId, targetId), outcome = null)

    private fun cancel(targetId: String): JsonObject {
        val record = ledger.lookup(deviceId, targetId)
        val flight = inFlight[targetId]
        val outcome = when {
            record == null && flight == null -> "UNKNOWN"
            record?.state == ExecutionState.FINAL ->
                if (record.finalResult.stringValue("status") == "CANCELLED") "CANCELLED" else "COMPLETED"
            flight != null -> {
                val method = RpcMethods.all[record?.method ?: flight.method]
                if (record?.state == ExecutionState.RUNNING && method?.cancellable == false) {
                    "NOT_CANCELLABLE"
                } else {
                    flight.job.cancel()
                    "CANCELLED"
                }
            }
            // Durable RECEIVED with no live execution: squad C's
            // cancelPending hook stays unimplemented — an atomic cancel of
            // a durable accepted entry (including any concurrent start) has
            // no safe implementation on the canonical stack either, so the
            // request reports NOT_CANCELLABLE rather than guessing success.
            else -> "NOT_CANCELLABLE"
        }
        return statusJson(targetId, record, outcome)
    }

    private fun statusJson(targetId: String, record: LedgerRecord?, outcome: String?): JsonObject =
        buildJsonObject {
            put("request_id", targetId)
            val final = record?.finalResult
            put("status", when (record?.state) {
                ExecutionState.FINAL -> final.stringValue("status") ?: "UNKNOWN"
                ExecutionState.RUNNING -> "RUNNING"
                ExecutionState.RECEIVED -> "ACCEPTED"
                null -> "UNKNOWN"
            })
            put("phase", when {
                record?.state == ExecutionState.FINAL -> "FINAL"
                record == null -> null
                else -> "ACCEPTED"
            })
            put("started_at", final.stringValue("started_at"))
            put("finished_at", record?.finishedAt)
            put("error_code", (final?.get("error") as? JsonObject).stringValue("code"))
            if (outcome != null) put("outcome", outcome)
        }

    // -- helpers --

    private fun successBody(
        request: RpcRequest,
        startedAt: Instant,
        result: JsonObject,
        effect: RpcEffect?,
    ): JsonObject = buildJsonObject {
        put("request_id", request.requestId)
        put("phase", "FINAL")
        put("status", "SUCCEEDED")
        put("started_at", startedAt.toString())
        put("finished_at", clock.wallTime().toString())
        put("result", result)
        effect?.let {
            putJsonObject("effect") {
                put("changed", it.changed)
                put("verification", it.verification.name)
            }
        }
    }

    private fun JsonObject.only(vararg allowed: String) {
        if (keys.any { it !in allowed }) fail(RpcErrorCode.INVALID_ARGUMENT)
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.boolean(key: String): Boolean? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    private fun JsonObject?.stringValue(key: String): String? =
        (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private class GateAbort(val code: RpcErrorCode, val reason: String? = null) : RuntimeException()
}

internal fun fail(code: RpcErrorCode, reason: String? = null): Nothing =
    throw RpcMethodExecutorFailure(code, reason)

// Failure carrier for the file-local fail(): deliberate method failures are
// caught in execute() and returned as FINAL failure bodies.
private class RpcMethodExecutorFailure(val code: RpcErrorCode, val reason: String?) : RuntimeException()

/**
 * Build squad B's method registry from squad C's catalog (integration).
 *
 * Class mapping: WRITE_RECOVERY stays WRITE_RECOVERY; READ_ONLY stays
 * READ_ONLY; cancel_request's catalog class CONTROL gates as READ_ONLY —
 * the wire safety.class for cancel_request is READ_ONLY as well (design 6.3
 * never uses CONTROL as a safety.class value; 8.3 calls cancel a control
 * method only). The catalog keeps CONTROL for capabilities reporting.
 *
 * The section 7.2 lease-covers-runtime rule for non-cancellable writes is
 * expressed as minimumLeaseRemainingMs = the method's max runtime: squad B's
 * gate refuses admission when the lease's remaining budget is below it.
 */
internal fun rpcMethodRegistry(device: RpcDevice): RpcMethodRegistry = RpcMethodRegistry { method ->
    if (DRILL_RPC_ENABLED) DrillHoldRpc.descriptor(method)?.let { return@RpcMethodRegistry it }
    val catalog = RpcMethods.all[method] ?: return@RpcMethodRegistry null
    RpcMethodDescriptor(
        method = method,
        safetyClass = when (catalog.safetyClass) {
            RpcClass.WRITE_RECOVERY -> SafetyClass.WRITE_RECOVERY
            else -> SafetyClass.READ_ONLY
        },
        maxRuntimeMs = catalog.maxRuntimeMs,
        uiEffect = UiEffect.NONE,
        desiredState = method == "set_wireless_debugging",
        minimumLeaseRemainingMs = if (catalog.safetyClass == RpcClass.WRITE_RECOVERY &&
            !catalog.cancellable
        ) {
            catalog.maxRuntimeMs
        } else {
            0
        },
        validateParams = { params -> rpcValidateParams(method, params) },
        preconditions = { params -> rpcPreconditions(device, method, params) },
    )
}

/** Pure parameter-shape checks, ported from squad C's write() validation. */
private fun rpcValidateParams(method: String, params: JsonObject): Boolean = when (method) {
    "set_wireless_debugging" -> {
        val desired = params.booleanValue("enabled")
        val verify = params.booleanValue("verify_listener")
        params.keys.all { it == "enabled" || it == "verify_listener" } && desired != null &&
            ("verify_listener" !in params || verify != null)
    }
    "restart_local_adb" ->
        params.keys.all { it == "mode" || it == "preserve_pairing" } &&
            ("mode" !in params || params.stringValue("mode") == "RECONNECT_CLIENT") &&
            ("preserve_pairing" !in params || params.booleanValue("preserve_pairing") == true)
    else -> true
}

/**
 * Snapshot-based preconditions, ported from squad C's authorize(). The gate
 * calls these synchronously (inside its evaluation, on an I/O dispatcher),
 * so the snapshot is taken with runBlocking; AndroidRpcDevice.snapshot is
 * bounded settings/state reads. A null result fails closed
 * (PRECONDITION_FAILED at the gate).
 */
private fun rpcPreconditions(device: RpcDevice, method: String, params: JsonObject): Boolean =
    when (method) {
        "set_wireless_debugging" -> {
            val desired = params.booleanValue("enabled")
            if (desired == null) {
                false
            } else {
                val snapshot = runBlocking { device.snapshot() }
                snapshot.wirelessEnabled != null &&
                    (desired != true || snapshot.wifiAvailable == true) &&
                    (desired == snapshot.wirelessEnabled || snapshot.canWriteSettings == true)
            }
        }
        "restart_local_adb" -> runBlocking { device.snapshot() }.adb.paired == true
        else -> true
    }

private fun JsonObject.booleanValue(key: String): Boolean? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun JsonObject.stringValue(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
