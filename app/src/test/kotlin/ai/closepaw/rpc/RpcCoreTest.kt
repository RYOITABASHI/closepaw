package ai.closepaw.rpc

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class RpcCoreTest {
    private val now = Instant.parse("2026-11-30T12:00:00Z")
    private fun request(
        key: String = "operation",
        policy: RetryPolicy = RetryPolicy.RETRY_IF_NOT_STARTED,
    ) = RpcRequest(
        UUID.randomUUID().toString(), "restart_local_adb", JsonObject(emptyMap()),
        now, now.plusSeconds(60), 1000, policy, key, UUID.randomUUID().toString(),
        RpcSafety(SafetyClass.WRITE_RECOVERY, true, true, UiEffect.NONE), JsonObject(emptyMap()),
    )

    @Test fun envelopesRoundTrip() {
        val req = request()
        for (body in listOf(
            req.toJson(),
            RpcResponse.accepted(req.requestId, now),
            RpcResponse.failure(req.requestId, now, RpcErrorCode.STOP_ALL_ACTIVE),
            buildJsonObject {
                put("event_id", UUID.randomUUID().toString())
                put("event_kind", "heartbeat")
                put("event_seq", 1)
                put("occurred_at", now.toString())
                put("severity", "INFO")
                put("payload", JsonObject(emptyMap()))
                put("trace", JsonObject(emptyMap()))
            },
        ).zip(listOf(MessageType.REQUEST, MessageType.RESPONSE, MessageType.RESPONSE, MessageType.EVENT))) {
            val envelope = RpcEnvelope(1, 1, UUID.randomUUID().toString(), body.second,
                UUID.randomUUID().toString(), 1, 2, now, body.first)
            assertEquals(RpcDecodeResult.Decoded(envelope), RpcEnvelopeCodec.decode(RpcEnvelopeCodec.encode(envelope)))
        }
        assertTrue(RpcEnvelopeCodec.decode(byteArrayOf(0xc0.toByte())) is RpcDecodeResult.Error)
        assertTrue(RpcEnvelopeCodec.decode(ByteArray(1024 * 1024 + 1)) is RpcDecodeResult.Error)
        val oversized = req.copy(params = buildJsonObject { put("padding", "x".repeat(65536)) })
        val envelope = RpcEnvelope(1, 1, UUID.randomUUID().toString(), MessageType.REQUEST,
            UUID.randomUUID().toString(), 1, 2, now, oversized.toJson())
        assertEquals(RpcDecodeResult.Error(RpcErrorCode.INVALID_ARGUMENT, "Message size limit"),
            RpcEnvelopeCodec.decode(RpcEnvelopeCodec.encode(envelope)))
    }

    @Test fun ledgerDeduplicatesAndRecoversRunning() {
        val store = MemoryRpcLedgerStore()
        val ledger = RpcLedger(store)
        val req = request()
        assertTrue(ledger.admit("device", req, false, now) is LedgerAdmission.New)
        assertTrue(ledger.admit("device", req, false, now) is LedgerAdmission.Replay)
        assertTrue(ledger.admit("device", request(), false, now) is LedgerAdmission.Replay)
        val conflicting = ledger.admit(
            "device", request().copy(params = buildJsonObject { put("different", true) }), false, now,
        ) as LedgerAdmission.Denied
        assertEquals(RpcErrorCode.POLICY_DENIED, conflicting.code)
        val nonceReplay = ledger.admit("device", request("different").copy(nonce = req.nonce), false, now)
            as LedgerAdmission.Denied
        assertEquals(RpcErrorCode.NONCE_REPLAY, nonceReplay.code)
        assertTrue(ledger.start("device", req.requestId))
        ledger.prune(now.plusSeconds(100 * 86400L))
        assertEquals(ExecutionState.RUNNING, ledger.lookup("device", req.requestId)?.state)
        val reopened = RpcLedger(store, recoveredAt = now)
        val result = reopened.admit("device", req, false, now) as LedgerAdmission.Replay
        assertEquals("RESULT_UNKNOWN", result.record.finalResult?.get("status")?.toString()?.trim('"'))
        assertFalse(reopened.start("device", req.requestId))
    }

    @Test fun retryAndCompaction() {
        val store = MemoryRpcLedgerStore()
        val ledger = RpcLedger(store)
        val never = request("never", RetryPolicy.NEVER_RETRY)
        val retry = request("retry")
        val safe = request("safe", RetryPolicy.SAFE_RETRY)
        ledger.admit("device", never, false, now)
        ledger.admit("device", retry, false, now)
        val unsafeRetry = ledger.admit("device", safe, false, now) as LedgerAdmission.Denied
        assertEquals(RpcErrorCode.POLICY_DENIED, unsafeRetry.code)
        assertTrue(ledger.admit("device", safe, true, now) is LedgerAdmission.New)
        val reopened = RpcLedger(store, recoveredAt = now)
        assertTrue(reopened.admit("device", never, false, now) is LedgerAdmission.Replay)
        assertTrue(reopened.admit("device", retry, false, now) is LedgerAdmission.New)
        assertTrue(reopened.admit("device", retry, false, now) is LedgerAdmission.Replay)
        val final = RpcResponse.failure(retry.requestId, now, RpcErrorCode.STOP_ALL_ACTIVE)
        assertTrue(reopened.finish("device", retry.requestId, final, EffectVerification.NOT_APPLIED, now))
        assertEquals(0, reopened.prune(now.plusSeconds(89 * 86400L)))
        reopened.prune(now.plusSeconds(91 * 86400L))
        assertNotNull(reopened.lookup("device", retry.requestId)?.finalResult)
        assertTrue(reopened.acknowledgeFinal("device", retry.requestId))
        assertTrue(reopened.prune(now.plusSeconds(91 * 86400L)) > 0)
        assertNotNull(reopened.lookup("device", retry.requestId)?.resultHash)
        assertNull(reopened.lookup("device", retry.requestId)?.finalResult)
    }
    @Test fun durableStoreAndConcurrentAdmission() {
        val dir = java.nio.file.Files.createTempDirectory("rpc-ledger-test")
        val file = dir.resolve("ledger.json")
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val req = request()
            val ledger = RpcLedger(FileRpcLedgerStore(file))
            val start = java.util.concurrent.CountDownLatch(1)
            val deliveries = List(2) {
                workers.submit(java.util.concurrent.Callable {
                    start.await()
                    ledger.admit("device", req, false, now)
                })
            }
            start.countDown()
            val results = deliveries.map { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(1, results.count { it is LedgerAdmission.New })
            assertEquals(1, results.count { it is LedgerAdmission.Replay })
            assertFalse(String(java.nio.file.Files.readAllBytes(file), Charsets.UTF_8).contains(req.nonce))
            val result = RpcResponse.failure(req.requestId, now, RpcErrorCode.PRECONDITION_FAILED)
            assertTrue(ledger.finish("device", req.requestId, result, EffectVerification.NOT_APPLIED, now))
            val restored = RpcLedger(FileRpcLedgerStore(file))
            assertEquals(result, restored.lookup("device", req.requestId)?.replay())
        } finally {
            workers.shutdownNow()
            java.nio.file.Files.deleteIfExists(file)
            java.nio.file.Files.deleteIfExists(dir)
        }
    }

}
