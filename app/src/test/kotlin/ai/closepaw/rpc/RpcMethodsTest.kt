package ai.closepaw.rpc

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

/**
 * Retargeted at integration: squad C's original tests drove its own
 * RpcDispatcher/RpcWriteGate, which were replaced by squad B's canonical
 * gate + ledger + dispatcher. The catalog assertions are unchanged; the
 * gate-condition assertions now run against squad B's RpcWriteGate with
 * the production registry (rpcMethodRegistry), and the write-flow
 * assertions run through the full canonical stack (offer -> dispatch ->
 * RpcMethodExecutor). Squad C's per-condition codes map onto squad B's
 * gate as follows: lease missing/expired/wrong-epoch/wrong-class is
 * POLICY_DENIED (squad B does not split lease codes), and the executor's
 * FINAL failure bodies carry squad B's canonical status mapping.
 */
class RpcMethodsTest {
    private val drillRequests = mapOf(
        "drill_hold_local_adb" to buildJsonObject { put("action", "arm") },
        "drill_arm_manifest" to buildJsonObject {
            put("window_start", 1_800_000_000_000L)
            put("window_end", 1_800_000_060_000L)
            put("min_battery_pct", 50)
            put("require_idle", true)
        },
        "drill_disarm" to buildJsonObject {},
        "drill_manifest_status" to buildJsonObject {},
    )

    @Test fun methodTable() {
        val productionMethods = setOf(
            "get_device_state", "get_service_health", "get_wireless_debugging_state",
            "set_wireless_debugging", "get_local_adb_state", "restart_local_adb",
            "get_capabilities", "get_rpc_health", "cancel_request", "get_request_status",
        )
        val expectedMethods = if (DRILL_RPC_ENABLED) productionMethods + drillRequests.keys else productionMethods
        assertEquals(expectedMethods, RpcMethods.all.keys)
        val expectedWriteCount = 2 + if (DRILL_RPC_ENABLED) drillRequests.size else 0
        assertEquals(expectedWriteCount, RpcMethods.all.values.count { it.safetyClass == RpcClass.WRITE_RECOVERY })
        RpcMethods.all.values.forEach {
            assertEquals(RpcUiEffect.NONE, it.uiEffect)
            assertEquals(it.safetyClass == RpcClass.WRITE_RECOVERY, it.requiresWriteLease)
            assertTrue(it.maxRuntimeMs > 0)
        }
    }

    @Test fun registryMapping() {
        val registry = rpcMethodRegistry(FakeDevice())
        val wireless = registry.find("set_wireless_debugging")!!
        assertEquals(SafetyClass.WRITE_RECOVERY, wireless.safetyClass)
        assertTrue(wireless.desiredState)
        assertEquals(15_000, wireless.maxRuntimeMs)
        // Section 7.2: a non-cancellable write must fit inside the lease.
        assertEquals(15_000, wireless.minimumLeaseRemainingMs)
        val restart = registry.find("restart_local_adb")!!
        assertEquals(SafetyClass.WRITE_RECOVERY, restart.safetyClass)
        assertFalse(restart.desiredState)
        assertEquals(25_000, restart.minimumLeaseRemainingMs)
        // CONTROL gates as READ_ONLY; the catalog keeps CONTROL only for
        // capabilities reporting.
        assertEquals(SafetyClass.READ_ONLY, registry.find("cancel_request")!!.safetyClass)
        assertEquals(SafetyClass.READ_ONLY, registry.find("get_device_state")!!.safetyClass)
        assertNull(registry.find("unknown_method"))
    }

    @Test fun gateConditions() = runTest {
        suspend fun evaluate(stack: RpcTestStack, request: RpcRequest): WriteDecision =
            stack.gate.evaluate(RPC_TEST_DEVICE, 1, request, stack.deadlines.receive(request))

        val allowed = RpcTestStack(FakeDevice()).apply { grantLease() }
        assertTrue(evaluate(allowed, allowed.request("set_wireless_debugging", enabledParams(true)))
            is WriteDecision.Allowed)

        val cases: List<Pair<RpcErrorCode, RpcTestStack.() -> Unit>> = listOf(
            RpcErrorCode.CONNECTION_FENCED to { state.epoch = 2 },
            RpcErrorCode.UNAUTHORIZED to { state.credentials = null },
            RpcErrorCode.STOP_ALL_ACTIVE to { stopAll.transition(true) },
            RpcErrorCode.SAFETY_STATE_UNKNOWN to { state.safe = null },
            RpcErrorCode.POLICY_DENIED to { /* no lease granted */ },
            RpcErrorCode.POLICY_DENIED to { grantLease(); state.lease = state.lease!!.copy(connectionEpoch = 2) },
            RpcErrorCode.POLICY_DENIED to { grantLease(); state.lease = state.lease!!.copy(allowedClasses = emptySet()) },
            RpcErrorCode.INVALID_ARGUMENT to { grantLease() },
        )
        for ((code, setup) in cases) {
            val stack = RpcTestStack(FakeDevice()).apply(setup)
            val request = if (code == RpcErrorCode.INVALID_ARGUMENT) {
                stack.request("set_wireless_debugging", JsonObject(emptyMap()))
            } else {
                stack.request("set_wireless_debugging", enabledParams(true))
            }
            assertEquals(code, (evaluate(stack, request) as WriteDecision.Denied).code)
        }

        // Unknown STOP-ALL state (never determined) denies as unknown,
        // never as clear.
        val undetermined = RpcTestStack(FakeDevice(), stopAllInitial = null).apply { grantLease() }
        assertEquals(
            RpcErrorCode.SAFETY_STATE_UNKNOWN,
            (evaluate(undetermined, undetermined.request("set_wireless_debugging", enabledParams(true)))
                as WriteDecision.Denied).code,
        )

        // Precondition failure: enabling while Wi-Fi is unavailable.
        val noWifi = RpcTestStack(FakeDevice().apply { wifi = false }).apply { grantLease() }
        assertEquals(
            RpcErrorCode.PRECONDITION_FAILED,
            (evaluate(noWifi, noWifi.request("set_wireless_debugging", enabledParams(true)))
                as WriteDecision.Denied).code,
        )

        // Nonce replay across different requests is denied.
        val replay = RpcTestStack(FakeDevice()).apply { grantLease() }
        val first = replay.request("set_wireless_debugging", enabledParams(true), key = "k1", nonce = "n1")
        assertTrue(evaluate(replay, first) is WriteDecision.Allowed)
        val reused = replay.request("set_wireless_debugging", enabledParams(true), key = "k2", nonce = "n1")
        assertEquals(RpcErrorCode.NONCE_REPLAY, (evaluate(replay, reused) as WriteDecision.Denied).code)
    }

    @Test fun drillMethodsUseWriteGateOnlyInDrill() = runTest {
        for ((method, params) in drillRequests) {
            val stack = RpcTestStack(FakeDevice())
            if (!DRILL_RPC_ENABLED) {
                assertNull(stack.gate.method(method))
                continue
            }

            val request = stack.request(method, params)
            suspend fun evaluate(): WriteDecision =
                stack.gate.evaluate(RPC_TEST_DEVICE, 1, request, stack.deadlines.receive(request))

            assertEquals(RpcErrorCode.POLICY_DENIED, (evaluate() as WriteDecision.Denied).code)
            stack.grantLease()
            stack.state.epoch = 2
            assertEquals(RpcErrorCode.CONNECTION_FENCED, (evaluate() as WriteDecision.Denied).code)
            stack.state.epoch = 1
            stack.stopAll.transition(true)
            assertEquals(RpcErrorCode.STOP_ALL_ACTIVE, (evaluate() as WriteDecision.Denied).code)
            stack.stopAll.transition(false)
            val permit = (evaluate() as WriteDecision.Allowed).permit
            assertNull(stack.gate.start(permit))
            stack.stopAll.transition(true)
            val commit = stack.gate.commit(permit) { error("STOP-ALL must fence $method") }
            assertEquals(RpcErrorCode.STOP_ALL_ACTIVE, (commit as CommitDecision.Denied).code)
        }
    }

    @Test fun writesUseGateAndDesiredState() = runTest {
        val device = FakeDevice()
        val stack = RpcTestStack(device)

        // Without a lease the gate refuses before any effect.
        var body = stack.call(stack.request("set_wireless_debugging", enabledParams(true)))
        assertEquals("REJECTED", body.status())
        assertEquals("POLICY_DENIED", body.errorCode())
        assertEquals(0, device.writes)

        stack.grantLease()

        // Already in the desired state: success without a write.
        body = stack.call(stack.request("set_wireless_debugging", enabledParams(false)))
        assertEquals("SUCCEEDED", body.status())
        assertEquals(false, body.effectObj().boolean("changed"))
        assertEquals(0, device.writes)

        // Enabling while Wi-Fi is unavailable fails the precondition.
        device.wifi = false
        body = stack.call(stack.request("set_wireless_debugging", enabledParams(true)))
        assertEquals("PRECONDITION_FAILED", body.errorCode())
        assertEquals(0, device.writes)
        device.wifi = true

        body = stack.call(stack.request("set_wireless_debugging", enabledParams(true)))
        assertEquals("SUCCEEDED", body.status())
        assertEquals(true, body.effectObj().boolean("changed"))
        assertEquals(1, device.writes)

        body = stack.call(stack.request("set_wireless_debugging", enabledParams(false)))
        assertEquals("SUCCEEDED", body.status())
        assertEquals(2, device.writes)

        body = stack.call(stack.request("restart_local_adb"))
        assertEquals("SUCCEEDED", body.status())
        assertEquals(1, device.reconnects)

        body = stack.call(stack.request("unknown_method"))
        assertEquals("UNKNOWN_METHOD", body.errorCode())
    }

    @Test fun restartReturnsLeaseDenialBeforeDisconnect() = runTest {
        val device = FakeDevice()
        val stack = RpcTestStack(device).apply { grantLease() }
        device.beforeDisconnectCheck = { stack.state.lease = null }

        val response = RpcResponse.fromJson(stack.call(stack.request("restart_local_adb")))

        assertEquals(RpcError(RpcErrorCode.POLICY_DENIED, "lease_missing", retryable = false), response.error)
        assertEquals(0, device.reconnects)
    }

    private class FakeDevice : RpcDevice {
        var wifi = true
        var enabled = false
        var writes = 0
        var reconnects = 0
        var beforeDisconnectCheck: () -> Unit = {}
        override suspend fun snapshot() = RpcDeviceSnapshot(
            wirelessEnabled = enabled, wifiAvailable = wifi, safetyKnown = true,
            canWriteSettings = true, adb = RpcAdbState(RpcAdbStatus.AUTHENTICATED, paired = true),
        )
        override suspend fun setWirelessDebugging(enabled: Boolean) {
            writes++
            this.enabled = enabled
        }
        override suspend fun reconnectAdb(beforeDisconnect: suspend () -> Unit): Boolean {
            beforeDisconnectCheck()
            beforeDisconnect()
            reconnects++
            return true
        }
    }
}

// -- Shared fixture for the integrated-stack tests (also used by
//    RpcDispatcherTest). Mirrors the production wiring: squad B's gate,
//    ledger and dispatcher, the production registry, and the executor. --

internal const val RPC_TEST_DEVICE = "device-test"

internal class RpcTestClock(var wall: Instant, var elapsed: Long = 100L) : RpcClock {
    override fun wallTime(): Instant = wall
    override fun monotonicMs(): Long = elapsed
}

internal class RpcTestState : RpcWriteState {
    var epoch: Long? = 1
    var credentials: Boolean? = true
    var safe: Boolean? = true
    var lease: WriteLease? = null
    override fun connectionEpoch(): Long? = epoch
    override fun credentialsValid(): Boolean? = credentials
    override fun safetyKnown(): Boolean? = safe
    override fun writeLease(): WriteLease? = lease
}

internal class RpcTestStack(
    val device: RpcDevice,
    stopAllInitial: Boolean? = false,
) {
    val clock = RpcTestClock(Instant.parse("2026-11-30T12:00:00Z"))
    val deadlines = RpcClockOffset(clock).apply { updateOffset(0) }
    val state = RpcTestState()
    val stopAll = RpcStopAllState(stopAllInitial)
    val ledger = RpcLedger(MemoryRpcLedgerStore())
    val gate = RpcWriteGate(state, stopAll, rpcMethodRegistry(device), ledger, clock, deadlines)
    val dispatcher = RpcDispatcher(gate, clock, deadlines)
    val channel = RpcChannelState(epoch = 1, credentialsValid = true, heartbeatRttMs = 12)
    val executor = RpcMethodExecutor(
        device, RpcChannelStateProvider { channel }, ledger, RPC_TEST_DEVICE, clock,
    ) { stopAll.withSnapshot { it.active } }
    private var seq = 0

    fun grantLease() {
        state.lease = WriteLease(
            "lease-1", state.epoch ?: 1, clock.wall, clock.wall.plusSeconds(120),
            setOf(SafetyClass.WRITE_RECOVERY), clock.monotonicMs(), 120_000,
        )
    }

    fun request(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        safetyClass: SafetyClass? = null,
        maxRuntimeMs: Long? = null,
        key: String? = null,
        nonce: String? = null,
    ): RpcRequest {
        val catalog = RpcMethods.all[method]
        val cls = safetyClass ?: when (catalog?.safetyClass) {
            RpcClass.WRITE_RECOVERY -> SafetyClass.WRITE_RECOVERY
            else -> SafetyClass.READ_ONLY
        }
        seq += 1
        return RpcRequest(
            requestId = UUID.randomUUID().toString(),
            method = method,
            params = params,
            createdAt = clock.wall,
            expiresAt = clock.wall.plusSeconds(60),
            maxRuntimeMs = maxRuntimeMs ?: catalog?.maxRuntimeMs ?: 5_000,
            retryPolicy = when (catalog?.retryPolicy) {
                RpcRetryPolicy.NEVER_RETRY -> RetryPolicy.NEVER_RETRY
                RpcRetryPolicy.SAFE_RETRY -> RetryPolicy.SAFE_RETRY
                else -> RetryPolicy.RETRY_IF_NOT_STARTED
            },
            idempotencyKey = key ?: if (cls == SafetyClass.WRITE_RECOVERY) "key-$seq" else null,
            nonce = nonce ?: "nonce-$seq",
            safety = RpcSafety(
                cls, cls == SafetyClass.WRITE_RECOVERY,
                cls == SafetyClass.WRITE_RECOVERY, UiEffect.NONE,
            ),
            trace = JsonObject(emptyMap()),
        )
    }

    suspend fun call(request: RpcRequest): JsonObject {
        val ticket = (dispatcher.offer(RPC_TEST_DEVICE, 1, request) as DispatchOffer.Queued).ticket
        return dispatcher.dispatch(ticket, {}) { execution -> executor.execute(request, execution) }
    }
}

internal fun enabledParams(enabled: Boolean): JsonObject =
    buildJsonObject { put("enabled", enabled) }

internal fun JsonObject.status(): String? = (this["status"] as? JsonPrimitive)?.content

internal fun JsonObject.errorCode(): String? =
    ((this["error"] as? JsonObject)?.get("code") as? JsonPrimitive)?.content

internal fun JsonObject.resultObj(): JsonObject = this["result"] as JsonObject

internal fun JsonObject.effectObj(): JsonObject = this["effect"] as JsonObject

internal fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull
