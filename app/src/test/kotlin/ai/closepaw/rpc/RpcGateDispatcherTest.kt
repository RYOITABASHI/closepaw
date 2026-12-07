package ai.closepaw.rpc

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class RpcGateDispatcherTest {
    private class Fixture : RpcClock, RpcWriteState {
        var wall = Instant.parse("2026-11-30T12:00:00Z")
        var elapsed = 100L
        var epoch: Long? = 1
        var credentials: Boolean? = true
        var safe: Boolean? = true
        var lease: WriteLease? = WriteLease("lease", 1, wall, wall.plusSeconds(120),
            setOf(SafetyClass.WRITE_RECOVERY), elapsed, 120_000)
        val stop = RpcStopAllState(false)
        val deadlines = RpcClockOffset(this).apply { updateOffset(0) }
        val ledger = RpcLedger(MemoryRpcLedgerStore())
        var descriptor: RpcMethodDescriptor? = RpcMethodDescriptor(
            "restart_local_adb", SafetyClass.WRITE_RECOVERY, 10_000, UiEffect.NONE,
            validateParams = { true }, preconditions = { true },
        )
        val gate = RpcWriteGate(this, stop, RpcMethodRegistry { descriptor }, ledger, this, deadlines)
        val dispatcher = RpcDispatcher(gate, this, deadlines)

        override fun wallTime() = wall
        override fun monotonicMs() = elapsed
        override fun connectionEpoch() = epoch
        override fun credentialsValid() = credentials
        override fun safetyKnown() = safe
        override fun writeLease() = lease

        fun request(key: String = UUID.randomUUID().toString()) = RpcRequest(
            UUID.randomUUID().toString(), "restart_local_adb", JsonObject(emptyMap()), wall,
            wall.plusSeconds(60), 10_000, RetryPolicy.RETRY_IF_NOT_STARTED, key, UUID.randomUUID().toString(),
            RpcSafety(SafetyClass.WRITE_RECOVERY, true, true, UiEffect.NONE), JsonObject(emptyMap()),
        )

        suspend fun evaluate(request: RpcRequest = request(), requestEpoch: Long = 1) =
            gate.evaluate("device", requestEpoch, request, deadlines.receive(request))

        fun offer(request: RpcRequest = request()) =
            (dispatcher.offer("device", 1, request) as DispatchOffer.Queued).ticket
    }

    @Test fun gateDeniesIndividually() = runBlocking {
        val checks: List<Pair<RpcErrorCode, Fixture.() -> Unit>> = listOf(
            RpcErrorCode.CONNECTION_FENCED to { epoch = 2 },
            RpcErrorCode.UNAUTHORIZED to { credentials = null },
            RpcErrorCode.STOP_ALL_ACTIVE to { stop.transition(true) },
            RpcErrorCode.SAFETY_STATE_UNKNOWN to { stop.transition(null) },
            RpcErrorCode.SAFETY_STATE_UNKNOWN to { safe = null },
            RpcErrorCode.SAFETY_STATE_UNKNOWN to { deadlines.updateOffset(300_001) },
            RpcErrorCode.POLICY_DENIED to { elapsed += 120_000 },
            RpcErrorCode.POLICY_DENIED to { lease = lease!!.copy(expiresAt = wall) },
            RpcErrorCode.POLICY_DENIED to { lease = lease!!.copy(connectionEpoch = 2) },
            RpcErrorCode.UNKNOWN_METHOD to { descriptor = null },
            RpcErrorCode.POLICY_DENIED to { descriptor = descriptor!!.copy(uiEffect = UiEffect.UNKNOWN) },
            RpcErrorCode.INVALID_ARGUMENT to { descriptor = descriptor!!.copy(validateParams = { false }) },
            RpcErrorCode.PRECONDITION_FAILED to { descriptor = descriptor!!.copy(preconditions = { null }) },
        )
        for ((code, fail) in checks) {
            val fixture = Fixture().apply(fail)
            assertEquals(code, (fixture.evaluate() as WriteDecision.Denied).code)
        }
        val fixture = Fixture()
        val first = fixture.request("same")
        assertTrue(fixture.evaluate(first) is WriteDecision.Allowed)
        val reuse = fixture.request("other").copy(nonce = first.nonce)
        assertEquals(RpcErrorCode.NONCE_REPLAY, (fixture.evaluate(reuse) as WriteDecision.Denied).code)
        val conflicting = fixture.request("same").copy(params = kotlinx.serialization.json.buildJsonObject {
            put("flag", kotlinx.serialization.json.JsonPrimitive(true))
        })
        assertEquals(RpcErrorCode.POLICY_DENIED, (fixture.evaluate(conflicting) as WriteDecision.Denied).code)
    }

    @Test fun leaseDenialsIdentifyTheFailedCondition() = runBlocking {
        val checks: List<Pair<String, Fixture.() -> Unit>> = listOf(
            "lease_missing" to { lease = null },
            "lease_id_blank" to { lease = lease!!.copy(leaseId = "") },
            "lease_epoch_mismatch" to { lease = lease!!.copy(connectionEpoch = 2) },
            "lease_class_not_allowed" to { lease = lease!!.copy(allowedClasses = setOf(SafetyClass.DEVICE_CONTROL)) },
            "lease_wall_before_issued" to { lease = lease!!.copy(issuedAt = wall.plusSeconds(1)) },
            "lease_expired" to { lease = lease!!.copy(expiresAt = wall.minusSeconds(1)) },
            "lease_monotonic_budget_exceeded" to { elapsed += 120_000 },
            "lease_remaining_below_minimum" to {
                descriptor = descriptor!!.copy(minimumLeaseRemainingMs = 120_001)
            },
        )
        for ((reason, fail) in checks) {
            val fixture = Fixture().apply(fail)
            val decision = fixture.evaluate() as WriteDecision.Denied
            assertEquals(reason, RpcErrorCode.POLICY_DENIED, decision.code)
            assertEquals(reason, decision.reason.substringBefore(':'))
        }
    }

    @Test fun descriptorDenialsIdentifyTheFailedCondition() = runBlocking {
        val checks: List<Pair<String, RpcMethodDescriptor.() -> RpcMethodDescriptor>> = listOf(
            "descriptor_is_write_mismatch" to { copy(safetyClass = SafetyClass.READ_ONLY) },
            "descriptor_safety_class_mismatch" to { copy(safetyClass = SafetyClass.DEVICE_CONTROL) },
            "descriptor_ui_effect_mismatch" to { copy(uiEffect = UiEffect.UNKNOWN) },
        )
        for ((reason, mutate) in checks) {
            val fixture = Fixture()
            fixture.descriptor = fixture.descriptor!!.mutate()
            val decision = fixture.evaluate() as WriteDecision.Denied
            assertEquals(reason, RpcErrorCode.POLICY_DENIED, decision.code)
            assertEquals(reason, decision.reason.substringBefore(':'))
        }

        val fixture = Fixture()
        val request = fixture.request()
        fixture.descriptor = fixture.descriptor!!.copy(safetyClass = SafetyClass.OWNER_INTERACTIVE)
        val ownerRequest = request.copy(safety = request.safety.copy(safetyClass = SafetyClass.OWNER_INTERACTIVE))
        val ownerDenial = fixture.evaluate(ownerRequest) as WriteDecision.Denied
        assertEquals(RpcErrorCode.POLICY_DENIED, ownerDenial.code)
        assertEquals("descriptor_owner_interactive", ownerDenial.reason.substringBefore(':'))

        fixture.descriptor = fixture.descriptor!!.copy(safetyClass = SafetyClass.WRITE_RECOVERY)
        val uiRequest = request.copy(safety = request.safety.copy(uiEffect = UiEffect.UNKNOWN))
        val uiDenial = fixture.evaluate(uiRequest) as WriteDecision.Denied
        assertEquals(RpcErrorCode.POLICY_DENIED, uiDenial.code)
        assertEquals("request_ui_effect_mismatch", uiDenial.reason.substringBefore(':'))
    }

    @Test fun dispatchIncludesLeaseDenialInResponse() = runBlocking {
        val fixture = Fixture().apply { lease = null }
        val response = fixture.dispatcher.dispatch(fixture.offer(), { error("Denied write accepted") }) {
            error("Denied write executed")
        }
        assertEquals(RpcError(RpcErrorCode.POLICY_DENIED, "lease_missing", retryable = false),
            RpcResponse.fromJson(response).error)
    }

    @Test fun stopAllBetweenStartAndCommitEvenIfCleared() = runBlocking {
        val fixture = Fixture()
        val permit = (fixture.evaluate() as WriteDecision.Allowed).permit
        assertNull(fixture.gate.start(permit))
        fixture.stop.transition(true)
        fixture.stop.transition(false)
        assertEquals(RpcErrorCode.STOP_ALL_ACTIVE, fixture.gate.revalidate(permit))
        val denied = fixture.gate.commit(permit) {
            error("Stale permit committed")
        } as CommitDecision.Denied
        assertEquals(RpcErrorCode.STOP_ALL_ACTIVE, denied.code)
    }

    @Test fun writeExecutionIsSerialized() = runBlocking {
        val fixture = Fixture()
        val first = fixture.offer()
        val second = fixture.offer()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val running = java.util.concurrent.atomic.AtomicInteger()
        val job = async {
            fixture.dispatcher.dispatch(first, {}) {
                assertEquals(1, running.incrementAndGet())
                entered.complete(Unit)
                release.await()
                running.decrementAndGet()
                RpcExecutionResult(RpcResponse.failure(first.request.requestId, fixture.wall,
                    RpcErrorCode.PRECONDITION_FAILED), EffectVerification.NOT_APPLIED)
            }
        }
        entered.await()
        val waiting = async {
            fixture.dispatcher.dispatch(second, {}) {
                assertEquals(1, running.incrementAndGet())
                secondEntered.complete(Unit)
                running.decrementAndGet()
                RpcExecutionResult(RpcResponse.failure(second.request.requestId, fixture.wall,
                    RpcErrorCode.PRECONDITION_FAILED), EffectVerification.NOT_APPLIED)
            }
        }
        release.complete(Unit)
        job.await()
        waiting.await()
        assertTrue(secondEntered.isCompleted)
    }

    @Test fun capacityAndExpiredQueueEntries() = runBlocking {
        val fixture = Fixture()
        val tickets = List(16) { fixture.offer() }
        assertEquals(DispatchOffer.Rejected(RpcErrorCode.BUSY),
            fixture.dispatcher.offer("device", 1, fixture.request()))
        fixture.elapsed += 60_000
        val result = fixture.dispatcher.dispatch(tickets.first(), { error("Expired request accepted") }) {
            error("Expired request executed")
        }
        assertEquals(RpcErrorCode.DEADLINE_EXCEEDED, RpcResponse.fromJson(result).error?.code)
        fixture.dispatcher.acknowledge(tickets.first())
        assertTrue(fixture.dispatcher.offer("device", 1, fixture.request()) is DispatchOffer.Queued)
        assertTrue(fixture.dispatcher.isPriorityEvent("heartbeat"))
        assertTrue(fixture.dispatcher.isPriorityEvent("stop_all_changed"))
    }

    @Test fun skewedReadsUseRelativeTtlAndMonotonicClock() {
        val fixture = Fixture()
        fixture.deadlines.updateOffset(300_001)
        val deadline = fixture.deadlines.receive(fixture.request().copy(relativeTtlMs = 100))
        assertTrue(fixture.deadlines.skewed)
        assertNull(fixture.deadlines.check(deadline, write = false))
        fixture.elapsed += 100
        assertEquals(RpcErrorCode.DEADLINE_EXCEEDED, fixture.deadlines.check(deadline, write = false))
    }
}
