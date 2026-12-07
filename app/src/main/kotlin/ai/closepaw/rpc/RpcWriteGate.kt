package ai.closepaw.rpc

import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

data class WriteLease(
    val leaseId: String,
    val connectionEpoch: Long,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val allowedClasses: Set<SafetyClass>,
    val receivedMonotonicMs: Long,
    val remainingAtReceiptMs: Long,
)

interface RpcWriteState {
    /** Null means disconnected or unknown. */
    fun connectionEpoch(): Long?
    fun credentialsValid(): Boolean?
    fun safetyKnown(): Boolean?
    fun writeLease(): WriteLease?
}

data class StopAllSnapshot(val active: Boolean?, val safetyEpoch: Long)

interface RpcStopAllProvider {
    /** Serialize the block and all authoritative STOP-ALL transitions with the same lock. */
    fun <T> withSnapshot(block: (StopAllSnapshot) -> T): T
}

class RpcStopAllState(initial: Boolean? = null) : RpcStopAllProvider {
    private var snapshot = StopAllSnapshot(initial, 0)

    @Synchronized
    fun transition(active: Boolean?) {
        if (snapshot.active != active) {
            snapshot = StopAllSnapshot(active, Math.addExact(snapshot.safetyEpoch, 1L))
        }
    }

    @Synchronized
    override fun <T> withSnapshot(block: (StopAllSnapshot) -> T): T = block(snapshot)
}

const val ADB_RECOVERY_EXCLUSION_GROUP = "adb_recovery"

data class RpcMethodDescriptor(
    val method: String,
    val safetyClass: SafetyClass,
    val maxRuntimeMs: Long,
    val uiEffect: UiEffect,
    val desiredState: Boolean = false,
    val exclusionGroup: String? = null,
    val minimumLeaseRemainingMs: Long = 0,
    val validateParams: (JsonObject) -> Boolean?,
    val preconditions: (JsonObject) -> Boolean?,
) {
    val isWrite: Boolean get() = safetyClass != SafetyClass.READ_ONLY

    internal val effectiveExclusionGroup: String?
        get() = when (method) {
            "restart_local_adb", "set_wireless_debugging" -> ADB_RECOVERY_EXCLUSION_GROUP
            else -> exclusionGroup
        }
}

fun interface RpcMethodRegistry {
    /** Supply descriptors only for allowlisted methods. */
    fun find(method: String): RpcMethodDescriptor?
}

class RpcWritePermit internal constructor(
    val connectionEpoch: Long,
    val leaseId: String,
    val safetyEpoch: Long,
    internal val safetyClass: SafetyClass,
    internal val deadline: RpcDeadline,
    internal val gate: RpcWriteGate,
    internal val deviceId: String,
    internal val requestId: String,
    internal val maxRuntimeMs: Long,
) {
    internal var startedAtMs: Long? = null
    internal var closed = false
}

sealed interface WriteDecision {
    data class Allowed(val permit: RpcWritePermit, val record: LedgerRecord) : WriteDecision
    data class Replay(val record: LedgerRecord) : WriteDecision
    data class Denied(val code: RpcErrorCode, val reason: String = code.name) : WriteDecision
}

sealed interface CommitDecision<out T> {
    data class Committed<T>(val value: T) : CommitDecision<T>
    data class Denied(val code: RpcErrorCode, val reason: String = code.name) : CommitDecision<Nothing>
}

class RpcWriteGate(
    private val state: RpcWriteState,
    private val stopAll: RpcStopAllProvider,
    private val methods: RpcMethodRegistry,
    internal val ledger: RpcLedger,
    private val clock: RpcClock,
    private val deadlines: RpcClockOffset,
) {
    fun safetyEpoch(): Long = stopAll.withSnapshot { it.safetyEpoch }

    fun method(name: String): RpcMethodDescriptor? = methods.find(name)?.takeIf { it.method == name }

    suspend fun evaluate(
        deviceId: String,
        connectionEpoch: Long,
        request: RpcRequest,
        deadline: RpcDeadline,
        queuedSafetyEpoch: Long = safetyEpoch(),
    ): WriteDecision = withContext(Dispatchers.IO) {
        commonDenial(connectionEpoch)?.let { return@withContext it }
        try {
            when (val replay = ledger.replayIfKnown(deviceId, request, clock.wallTime())) {
                is LedgerAdmission.Replay -> return@withContext WriteDecision.Replay(replay.record)
                is LedgerAdmission.Denied -> return@withContext WriteDecision.Denied(replay.code, replay.reason)
                else -> Unit
            }
        } catch (_: Exception) {
            return@withContext denialAt(RpcErrorCode.INTERNAL_ERROR, "ledger_replay_lookup")
        }
        val descriptor = method(request.method)
        val methodDenial = try {
            descriptorDenialWithReason(descriptor, request, write = true)
        } catch (_: Exception) {
            denialAt(RpcErrorCode.INTERNAL_ERROR, "descriptor_validation")
        }
        val permit = stopAll.withSnapshot { stop ->
            val denial = commonDenial(connectionEpoch)
                ?: deadlines.check(deadline, write = true)?.let { denialAt(it, "evaluate_deadline") }
                ?: stopDenial(stop, queuedSafetyEpoch)
                ?: knownSafetyDenial()
                ?: methodDenial
            if (denial != null) return@withSnapshot null to denial
            val definition = checkNotNull(descriptor)
            val (lease, leaseDenial) = validLease(connectionEpoch, definition.safetyClass, definition.minimumLeaseRemainingMs)
            if (lease == null) return@withSnapshot null to checkNotNull(leaseDenial)
            RpcWritePermit(connectionEpoch, lease.leaseId, stop.safetyEpoch, definition.safetyClass,
                deadline, this@RpcWriteGate, deviceId, request.requestId, request.maxRuntimeMs) to null
        }
        val approval = permit.first ?: return@withContext checkNotNull(permit.second)
        try {
            when (val decision = ledger.admit(deviceId, request, checkNotNull(descriptor).desiredState, clock.wallTime())) {
                is LedgerAdmission.New -> WriteDecision.Allowed(approval, decision.record)
                is LedgerAdmission.Replay -> WriteDecision.Replay(decision.record)
                is LedgerAdmission.Denied -> WriteDecision.Denied(decision.code, decision.reason)
            }
        } catch (_: Exception) {
            denialAt(RpcErrorCode.INTERNAL_ERROR, "ledger_admit")
        }
    }

    /** Persist RUNNING before the first effect. Call from the lifecycle-owned worker. */
    suspend fun start(permit: RpcWritePermit): RpcErrorCode? = startDenial(permit)?.code

    internal suspend fun startDenial(permit: RpcWritePermit): WriteDecision.Denied? = withContext(Dispatchers.IO) {
        val denial = stopAll.withSnapshot {
            validate(permit, it) ?: if (permit.startedAtMs != null) {
                denialAt(RpcErrorCode.DUPLICATE_REQUEST, "start_permit_already_started")
            } else null
        }
        if (denial != null) return@withContext denial
        if (!ledger.start(permit.deviceId, permit.requestId)) {
            return@withContext denialAt(RpcErrorCode.DUPLICATE_REQUEST, "ledger_start_rejected")
        }
        stopAll.withSnapshot {
            permit.startedAtMs = clock.monotonicMs()
            validate(permit, it)
        }
    }

    fun close(permit: RpcWritePermit) {
        require(permit.gate === this)
        stopAll.withSnapshot { permit.closed = true }
    }

    /** Null means the operation may proceed to its next cancellation checkpoint. */
    fun revalidate(permit: RpcWritePermit): RpcErrorCode? = revalidateDenial(permit)?.code

    internal fun revalidateDenial(permit: RpcWritePermit): WriteDecision.Denied? =
        stopAll.withSnapshot { validate(permit, it) }

    /** Use for the immediate synchronous effect. Never block waiting for another STOP-ALL consumer. */
    fun <T> commit(permit: RpcWritePermit, effect: () -> T): CommitDecision<T> = stopAll.withSnapshot {
        val denial = validate(permit, it)
            ?: if (permit.startedAtMs == null) policyDenial("commit_permit_not_started") else null
        if (denial != null) CommitDecision.Denied(denial.code, denial.reason) else CommitDecision.Committed(effect())
    }

    internal fun common(epoch: Long): RpcErrorCode? = commonDenial(epoch)?.code

    internal fun commonDenial(epoch: Long): WriteDecision.Denied? = when {
        state.connectionEpoch() != epoch -> denialAt(RpcErrorCode.CONNECTION_FENCED, "common_connection_epoch")
        state.credentialsValid() != true -> denialAt(RpcErrorCode.UNAUTHORIZED, "common_credentials")
        else -> null
    }

    internal fun descriptorDenial(
        descriptor: RpcMethodDescriptor?,
        request: RpcRequest,
        write: Boolean,
    ): RpcErrorCode? = descriptorDenialWithReason(descriptor, request, write)?.code

    internal fun descriptorDenialWithReason(
        descriptor: RpcMethodDescriptor?,
        request: RpcRequest,
        write: Boolean,
    ): WriteDecision.Denied? = when {
        descriptor == null -> denialAt(RpcErrorCode.UNKNOWN_METHOD, "descriptor_lookup")
        descriptor.isWrite != write ->
            policyDenial("descriptor_is_write_mismatch: descriptor=${descriptor.isWrite} expected=$write")
        descriptor.safetyClass != request.safety.safetyClass -> policyDenial(
            "descriptor_safety_class_mismatch: descriptor=${descriptor.safetyClass} request=${request.safety.safetyClass}",
        )
        descriptor.safetyClass == SafetyClass.OWNER_INTERACTIVE -> policyDenial("descriptor_owner_interactive")
        descriptor.uiEffect != UiEffect.NONE -> policyDenial("descriptor_ui_effect_mismatch: effect=${descriptor.uiEffect}")
        request.safety.uiEffect != UiEffect.NONE -> policyDenial("request_ui_effect_mismatch: effect=${request.safety.uiEffect}")
        request.maxRuntimeMs !in 1..descriptor.maxRuntimeMs ||
            (write && request.idempotencyKey.isNullOrBlank()) ||
            request.nonce.isBlank() || descriptor.validateParams(request.params) != true ->
            denialAt(RpcErrorCode.INVALID_ARGUMENT, "descriptor_arguments")
        descriptor.preconditions(request.params) != true ->
            denialAt(RpcErrorCode.PRECONDITION_FAILED, "descriptor_preconditions")
        else -> null
    }

    private fun stopDenial(stop: StopAllSnapshot, expected: Long): WriteDecision.Denied? = when {
        stop.active == true || stop.safetyEpoch != expected -> denialAt(RpcErrorCode.STOP_ALL_ACTIVE, "stop_all_snapshot")
        stop.active == null -> denialAt(RpcErrorCode.SAFETY_STATE_UNKNOWN, "stop_all_snapshot")
        else -> null
    }

    private fun knownSafetyDenial() =
        if (state.safetyKnown() != true) denialAt(RpcErrorCode.SAFETY_STATE_UNKNOWN, "write_state_safety") else null

    private fun validLease(
        epoch: Long,
        safetyClass: SafetyClass,
        neededMs: Long,
    ): Pair<WriteLease?, WriteDecision.Denied?> {
        val lease = state.writeLease() ?: return null to policyDenial("lease_missing")
        val wall = deadlines.estimatedServerTime() ?: return null to policyDenial("lease_server_time_unknown")
        val elapsed = clock.monotonicMs() - lease.receivedMonotonicMs
        val wallLeft = millisBetween(wall, lease.expiresAt)
        val monoBudget = minOf(lease.remainingAtReceiptMs, millisBetween(lease.issuedAt, lease.expiresAt))
        val reason = when {
            lease.leaseId.isBlank() -> "lease_id_blank"
            lease.connectionEpoch != epoch -> "lease_epoch_mismatch: leaseEpoch=${lease.connectionEpoch} connectionEpoch=$epoch"
            safetyClass !in lease.allowedClasses -> "lease_class_not_allowed: class=$safetyClass allowed=${lease.allowedClasses}"
            wall < lease.issuedAt -> "lease_wall_before_issued: wall=$wall issuedAt=${lease.issuedAt}"
            wall >= lease.expiresAt -> "lease_expired: wall=$wall expiresAt=${lease.expiresAt}"
            elapsed !in 0 until monoBudget -> "lease_monotonic_budget_exceeded: elapsed=$elapsed budget=$monoBudget"
            else -> {
                val remaining = minOf(wallLeft, monoBudget - elapsed)
                if (remaining < neededMs) "lease_remaining_below_minimum: remaining=$remaining needed=$neededMs" else null
            }
        }
        return if (reason != null) null to policyDenial(reason) else lease to null
    }

    private fun validate(permit: RpcWritePermit, stop: StopAllSnapshot): WriteDecision.Denied? {
        if (permit.gate !== this) return policyDenial("permit_foreign_gate")
        if (permit.closed) return policyDenial("permit_closed")
        val started = permit.startedAtMs
        if (started != null && clock.monotonicMs() - started !in 0 until permit.maxRuntimeMs) {
            return denialAt(RpcErrorCode.MAX_RUNTIME_EXCEEDED, "validate_permit_runtime")
        }
        val denial = stopDenial(stop, permit.safetyEpoch) ?: commonDenial(permit.connectionEpoch)
            ?: deadlines.check(permit.deadline, write = true)?.let { denialAt(it, "validate_deadline") }
            ?: knownSafetyDenial()
        if (denial != null) return denial
        val (lease, leaseDenial) = validLease(permit.connectionEpoch, permit.safetyClass, 0)
        return leaseDenial ?: if (lease?.leaseId != permit.leaseId) policyDenial("lease_id_changed") else null
    }

    private fun denialAt(code: RpcErrorCode, check: String) = WriteDecision.Denied(code, "${code.name}: $check")

    private fun policyDenial(reason: String) = WriteDecision.Denied(RpcErrorCode.POLICY_DENIED, reason)
}
