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
    data class Denied(val code: RpcErrorCode) : WriteDecision
}

sealed interface CommitDecision<out T> {
    data class Committed<T>(val value: T) : CommitDecision<T>
    data class Denied(val code: RpcErrorCode) : CommitDecision<Nothing>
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
        common(connectionEpoch)?.let { return@withContext WriteDecision.Denied(it) }
        try {
            when (val replay = ledger.replayIfKnown(deviceId, request, clock.wallTime())) {
                is LedgerAdmission.Replay -> return@withContext WriteDecision.Replay(replay.record)
                is LedgerAdmission.Denied -> return@withContext WriteDecision.Denied(replay.code)
                else -> Unit
            }
        } catch (_: Exception) {
            return@withContext WriteDecision.Denied(RpcErrorCode.INTERNAL_ERROR)
        }
        val descriptor = method(request.method)
        val methodDenial = try {
            descriptorDenial(descriptor, request, write = true)
        } catch (_: Exception) {
            RpcErrorCode.INTERNAL_ERROR
        }
        val permit = stopAll.withSnapshot { stop ->
            val reason = common(connectionEpoch) ?: deadlines.check(deadline, write = true)
                ?: stopDenial(stop, queuedSafetyEpoch)
                ?: knownSafetyDenial()
                ?: methodDenial
            if (reason != null) return@withSnapshot null to reason
            val definition = checkNotNull(descriptor)
            val lease = validLease(connectionEpoch, definition.safetyClass, definition.minimumLeaseRemainingMs)
                ?: return@withSnapshot null to RpcErrorCode.POLICY_DENIED
            RpcWritePermit(connectionEpoch, lease.leaseId, stop.safetyEpoch, definition.safetyClass,
                deadline, this@RpcWriteGate, deviceId, request.requestId, request.maxRuntimeMs) to null
        }
        val approval = permit.first ?: return@withContext WriteDecision.Denied(checkNotNull(permit.second))
        try {
            when (val decision = ledger.admit(deviceId, request, checkNotNull(descriptor).desiredState, clock.wallTime())) {
                is LedgerAdmission.New -> WriteDecision.Allowed(approval, decision.record)
                is LedgerAdmission.Replay -> WriteDecision.Replay(decision.record)
                is LedgerAdmission.Denied -> WriteDecision.Denied(decision.code)
            }
        } catch (_: Exception) {
            WriteDecision.Denied(RpcErrorCode.INTERNAL_ERROR)
        }
    }

    /** Persist RUNNING before the first effect. Call from the lifecycle-owned worker. */
    suspend fun start(permit: RpcWritePermit): RpcErrorCode? = withContext(Dispatchers.IO) {
        val denial = stopAll.withSnapshot {
            validate(permit, it) ?: if (permit.startedAtMs != null) RpcErrorCode.DUPLICATE_REQUEST else null
        }
        if (denial != null) return@withContext denial
        if (!ledger.start(permit.deviceId, permit.requestId)) return@withContext RpcErrorCode.DUPLICATE_REQUEST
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
    fun revalidate(permit: RpcWritePermit): RpcErrorCode? = stopAll.withSnapshot { validate(permit, it) }

    /** Use for the immediate synchronous effect. Never block waiting for another STOP-ALL consumer. */
    fun <T> commit(permit: RpcWritePermit, effect: () -> T): CommitDecision<T> = stopAll.withSnapshot {
        val reason = validate(permit, it)
            ?: if (permit.startedAtMs == null) RpcErrorCode.POLICY_DENIED else null
        if (reason != null) CommitDecision.Denied(reason) else CommitDecision.Committed(effect())
    }

    internal fun common(epoch: Long): RpcErrorCode? = when {
        state.connectionEpoch() != epoch -> RpcErrorCode.CONNECTION_FENCED
        state.credentialsValid() != true -> RpcErrorCode.UNAUTHORIZED
        else -> null
    }

    internal fun descriptorDenial(
        descriptor: RpcMethodDescriptor?,
        request: RpcRequest,
        write: Boolean,
    ): RpcErrorCode? = when {
        descriptor == null -> RpcErrorCode.UNKNOWN_METHOD
        descriptor.isWrite != write || descriptor.safetyClass != request.safety.safetyClass ||
            descriptor.safetyClass == SafetyClass.OWNER_INTERACTIVE ||
            descriptor.uiEffect != UiEffect.NONE || request.safety.uiEffect != UiEffect.NONE ->
            RpcErrorCode.POLICY_DENIED
        request.maxRuntimeMs !in 1..descriptor.maxRuntimeMs ||
            (write && request.idempotencyKey.isNullOrBlank()) ||
            request.nonce.isBlank() || descriptor.validateParams(request.params) != true ->
            RpcErrorCode.INVALID_ARGUMENT
        descriptor.preconditions(request.params) != true -> RpcErrorCode.PRECONDITION_FAILED
        else -> null
    }

    private fun stopDenial(stop: StopAllSnapshot, expected: Long): RpcErrorCode? = when {
        stop.active == true || stop.safetyEpoch != expected -> RpcErrorCode.STOP_ALL_ACTIVE
        stop.active == null -> RpcErrorCode.SAFETY_STATE_UNKNOWN
        else -> null
    }

    private fun knownSafetyDenial() =
        if (state.safetyKnown() != true) RpcErrorCode.SAFETY_STATE_UNKNOWN else null

    private fun validLease(epoch: Long, safetyClass: SafetyClass, neededMs: Long): WriteLease? {
        val lease = state.writeLease() ?: return null
        val wall = deadlines.estimatedServerTime() ?: return null
        val elapsed = clock.monotonicMs() - lease.receivedMonotonicMs
        val wallLeft = millisBetween(wall, lease.expiresAt)
        val monoBudget = minOf(lease.remainingAtReceiptMs, millisBetween(lease.issuedAt, lease.expiresAt))
        if (lease.leaseId.isBlank() || lease.connectionEpoch != epoch || safetyClass !in lease.allowedClasses ||
            wall < lease.issuedAt || wall >= lease.expiresAt || elapsed !in 0 until monoBudget ||
            minOf(wallLeft, monoBudget - elapsed) < neededMs) return null
        return lease
    }

    private fun validate(permit: RpcWritePermit, stop: StopAllSnapshot): RpcErrorCode? {
        if (permit.gate !== this || permit.closed) return RpcErrorCode.POLICY_DENIED
        val started = permit.startedAtMs
        if (started != null && clock.monotonicMs() - started !in 0 until permit.maxRuntimeMs) {
            return RpcErrorCode.MAX_RUNTIME_EXCEEDED
        }
        return stopDenial(stop, permit.safetyEpoch) ?: common(permit.connectionEpoch)
            ?: deadlines.check(permit.deadline, write = true) ?: knownSafetyDenial()
            ?: if (validLease(permit.connectionEpoch, permit.safetyClass, 0)?.leaseId != permit.leaseId) {
                RpcErrorCode.POLICY_DENIED
            } else null
    }
}
