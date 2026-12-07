package ai.closepaw.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

sealed interface DispatchOffer {
    data class Queued(val ticket: RpcDispatchTicket) : DispatchOffer
    data class Rejected(val code: RpcErrorCode) : DispatchOffer
}

class RpcDispatchTicket internal constructor(
    val deviceId: String,
    val connectionEpoch: Long,
    val request: RpcRequest,
    internal val deadline: RpcDeadline,
    internal val safetyEpoch: Long,
    internal val dispatcher: RpcDispatcher,
) {
    internal var claimed = false
    internal var acked = false
    internal var done = false
}

data class RpcExecutionResult(val response: JsonObject, val verification: EffectVerification)

class RpcExecution internal constructor(
    private val gate: RpcWriteGate,
    private val permit: RpcWritePermit?,
    private val checkTime: () -> RpcErrorCode?,
) {
    /** Call at each safe cancellation point. */
    fun checkpoint(): RpcErrorCode? = checkpointDenial()?.code

    internal fun checkpointDenial(): WriteDecision.Denied? = checkTime()?.let {
        WriteDecision.Denied(it, "${it.name}: execution_checkpoint")
    } ?: permit?.let(gate::revalidateDenial)

    /** Performs the immediate side effect under the STOP-ALL transition lock. */
    fun <T> commit(effect: () -> T): CommitDecision<T> {
        val writePermit = permit ?: return CommitDecision.Denied(
            RpcErrorCode.POLICY_DENIED, "commit_permit_missing",
        )
        val code = checkTime()
        return if (code == null) gate.commit(writePermit, effect)
        else CommitDecision.Denied(code, "${code.name}: execution_commit_time")
    }
}

/** One lifecycle-owned instance shares its limits across all callers and recovery routes. */
class RpcDispatcher(
    private val gate: RpcWriteGate,
    private val clock: RpcClock,
    private val deadlines: RpcClockOffset,
) {
    private val tickets = mutableMapOf<String, MutableSet<RpcDispatchTicket>>()
    private val writes = Semaphore(1)
    private val reads = Semaphore(4)
    private val groups = mutableMapOf<String, Semaphore>()

    fun offer(deviceId: String, connectionEpoch: Long, request: RpcRequest): DispatchOffer {
        val ticket = RpcDispatchTicket(deviceId, connectionEpoch, request, deadlines.receive(request),
            gate.safetyEpoch(), this)
        synchronized(this) {
            val pending = tickets[deviceId]
            if (pending != null && (pending.count { !it.acked } >= UNACKED_LIMIT || pending.size >= QUEUE_LIMIT)) {
                return DispatchOffer.Rejected(RpcErrorCode.BUSY)
            }
            tickets.getOrPut(deviceId) { mutableSetOf() }.add(ticket)
        }
        return DispatchOffer.Queued(ticket)
    }

    /** Release delivery credit only once the caller has sent the acknowledgement. */
    @Synchronized
    fun acknowledge(ticket: RpcDispatchTicket) {
        require(ticket.dispatcher === this)
        ticket.acked = true
        if (ticket.done) remove(ticket)
    }

    /** Release a ticket the owning lifecycle abandoned before dispatch or after completion. */
    @Synchronized
    fun discard(ticket: RpcDispatchTicket): Boolean {
        require(ticket.dispatcher === this)
        if (ticket.claimed && !ticket.done) return false
        ticket.claimed = true
        return remove(ticket)
    }

    fun isPriorityEvent(eventKind: String): Boolean =
        eventKind == "heartbeat" || eventKind == "stop_all_changed"

    suspend fun dispatch(
        ticket: RpcDispatchTicket,
        onAccepted: suspend (JsonObject) -> Unit,
        execute: suspend (RpcExecution) -> RpcExecutionResult,
    ): JsonObject {
        synchronized(this) {
            require(ticket.dispatcher === this && !ticket.claimed)
            ticket.claimed = true
        }
        try {
            return withContext(Dispatchers.IO) {
                gate.commonDenial(ticket.connectionEpoch)?.let {
                    return@withContext failure(ticket, it.code, it.reason)
                }
                try {
                    when (val replay = gate.ledger.replayIfKnown(ticket.deviceId, ticket.request, clock.wallTime())) {
                        is LedgerAdmission.Replay -> return@withContext replay.record.replay(ticket.request.requestId)
                        is LedgerAdmission.Denied -> return@withContext failure(ticket, replay.code, replay.reason)
                        else -> Unit
                    }
                } catch (_: Exception) {
                    return@withContext failure(ticket, RpcErrorCode.INTERNAL_ERROR)
                }
                val descriptor = gate.method(ticket.request.method)
                    ?: return@withContext failure(ticket, RpcErrorCode.UNKNOWN_METHOD)
                val lane = if (descriptor.isWrite) writes else reads
                val group = descriptor.effectiveExclusionGroup?.let { name ->
                    synchronized(this@RpcDispatcher) { groups.getOrPut(name) { Semaphore(1) } }
                }
                if (group != null) {
                    group.withPermit { lane.withPermit { run(ticket, descriptor, onAccepted, execute) } }
                } else {
                    lane.withPermit { run(ticket, descriptor, onAccepted, execute) }
                }
            }
        } finally {
            synchronized(this) {
                ticket.done = true
                if (ticket.acked) remove(ticket)
            }
        }
    }

    private suspend fun run(
        ticket: RpcDispatchTicket,
        descriptor: RpcMethodDescriptor,
        onAccepted: suspend (JsonObject) -> Unit,
        execute: suspend (RpcExecution) -> RpcExecutionResult,
    ): JsonObject {
        val request = ticket.request
        val device = ticket.deviceId
        val id = request.requestId
        var permit: RpcWritePermit? = null
        var admitted: LedgerRecord? = null
        var started = false
        try {
            if (descriptor.isWrite) {
                when (val decision = gate.evaluate(device, ticket.connectionEpoch, request,
                    ticket.deadline, ticket.safetyEpoch)) {
                    is WriteDecision.Denied -> return failure(ticket, decision.code, decision.reason)
                    is WriteDecision.Replay -> return decision.record.replay(id)
                    is WriteDecision.Allowed -> {
                        permit = decision.permit
                        admitted = decision.record
                    }
                }
            } else {
                val reason = gate.common(ticket.connectionEpoch) ?: deadlines.check(ticket.deadline, write = false)
                    ?: gate.descriptorDenial(descriptor, request, write = false)
                if (reason != null) return failure(ticket, reason)
                when (val decision = gate.ledger.admit(device, request, descriptor.desiredState, clock.wallTime())) {
                    is LedgerAdmission.Denied -> return failure(ticket, decision.code, decision.reason)
                    is LedgerAdmission.Replay -> return decision.record.replay(id)
                    is LedgerAdmission.New -> admitted = decision.record
                }
            }
            onAccepted(checkNotNull(admitted).replay(id))
            val beforeStart = permit?.let(gate::revalidateDenial)
                ?: gate.commonDenial(ticket.connectionEpoch)
                ?: deadlines.check(ticket.deadline, descriptor.isWrite)?.let {
                    WriteDecision.Denied(it, "${it.name}: dispatch_before_start")
                }
            if (beforeStart != null) {
                return finish(ticket, failure(ticket, beforeStart.code, beforeStart.reason),
                    EffectVerification.NOT_APPLIED)
            }
            val startError = if (permit != null) {
                gate.startDenial(permit)
            } else if (gate.ledger.start(device, id)) {
                null
            } else {
                WriteDecision.Denied(RpcErrorCode.DUPLICATE_REQUEST, "DUPLICATE_REQUEST: dispatch_ledger_start")
            }
            if (startError != null) {
                return finish(ticket, failure(ticket, startError.code, startError.reason),
                    EffectVerification.NOT_APPLIED)
            }
            started = true

            val startMs = clock.monotonicMs()
            val execution = RpcExecution(gate, permit) {
                deadlines.check(ticket.deadline, descriptor.isWrite)
                    ?: if (clock.monotonicMs() - startMs !in 0 until request.maxRuntimeMs) {
                        RpcErrorCode.MAX_RUNTIME_EXCEEDED
                    } else null
            }
            execution.checkpointDenial()?.let {
                return finish(ticket, failure(ticket, it.code, it.reason), EffectVerification.NOT_APPLIED)
            }
            val result = execute(execution)
            val completionDenial = execution.checkpointDenial()
            permit?.let(gate::close)
            val response = if (completionDenial == null) result.response else {
                val checkpoint = completionDenial.code
                val field = when (checkpoint) {
                    RpcErrorCode.DEADLINE_EXCEEDED -> "completed_after_deadline"
                    RpcErrorCode.MAX_RUNTIME_EXCEEDED -> "completed_after_max_runtime"
                    else -> "completion_gate_error"
                }
                val metadata = JsonObject(result.response + (field to when (field) {
                    "completion_gate_error" -> JsonPrimitive(checkpoint.name)
                    else -> JsonPrimitive(true)
                }))
                if (checkpoint == RpcErrorCode.DEADLINE_EXCEEDED || checkpoint == RpcErrorCode.MAX_RUNTIME_EXCEEDED) {
                    JsonObject(metadata + failure(ticket, checkpoint, completionDenial.reason))
                } else metadata
            }
            return finish(ticket, response, result.verification)
        } catch (cancelled: CancellationException) {
            permit?.let(gate::close)
            if (admitted != null) withContext(NonCancellable) { recordInterruption(ticket, started) }
            throw cancelled
        } catch (_: Exception) {
            permit?.let(gate::close)
            if (admitted != null) return recordInterruption(ticket, started)
            return failure(ticket, RpcErrorCode.INTERNAL_ERROR)
        } finally {
            permit?.let(gate::close)
        }
    }

    private fun recordInterruption(ticket: RpcDispatchTicket, started: Boolean): JsonObject {
        val body = failure(ticket, if (started) RpcErrorCode.RESULT_UNKNOWN else RpcErrorCode.INTERNAL_ERROR)
        return try {
            finish(ticket, body, if (started) EffectVerification.UNKNOWN else EffectVerification.NOT_APPLIED)
        } catch (_: Exception) {
            failure(ticket, RpcErrorCode.RESULT_UNKNOWN)
        }
    }

    private fun finish(ticket: RpcDispatchTicket, response: JsonObject, verification: EffectVerification): JsonObject {
        check(gate.ledger.finish(ticket.deviceId, ticket.request.requestId, response, verification, clock.wallTime()))
        return response
    }

    private fun failure(ticket: RpcDispatchTicket, code: RpcErrorCode, reason: String? = null): JsonObject =
        RpcResponse.failure(ticket.request.requestId, clock.wallTime(), code, reason)

    private fun remove(ticket: RpcDispatchTicket): Boolean {
        val pending = tickets[ticket.deviceId] ?: return false
        val removed = pending.remove(ticket)
        if (pending.isEmpty()) tickets.remove(ticket.deviceId)
        return removed
    }

    companion object {
        const val UNACKED_LIMIT = 16
        private const val QUEUE_LIMIT = 32
    }
}
