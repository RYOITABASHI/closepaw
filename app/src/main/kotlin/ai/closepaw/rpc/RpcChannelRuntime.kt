package ai.closepaw.rpc

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/**
 * Cheap-to-read channel state shared between the connection manager's
 * heartbeat/resume providers (squad A) and this runtime. Written only by
 * the runtime; read from arbitrary threads, hence @Volatile fields.
 */
internal class RpcRuntimeState {
    @Volatile
    var snapshot: RpcDeviceSnapshot? = null

    @Volatile
    var queueDepth: Int = 0

    @Volatile
    var lastCompletedRequestId: String? = null
}

/**
 * Channel runtime (integration): wires squad A's transport to squad B's
 * dispatcher/gate/ledger and squad C's method executor.
 *
 * Owns: the inbound frame pump (request envelopes -> offer/dispatch ->
 * responses via sendText), write-lease tracking from `write_lease` frames,
 * the clock-offset estimation fed by welcome / heartbeat_ack server times,
 * the [RpcWriteState] the gate reads, and `stop_all_changed` event emission
 * on unified STOP-ALL transitions.
 *
 * The §7.3 split lives in the transport (RpcConnectionManager.sendText
 * permits ACTIVE and SUSPENDED): under STOP-ALL the device originates only
 * responses and events on this channel — requests flow VM -> device only —
 * and write *execution* is denied fail-closed by squad B's gate with
 * STOP_ALL_ACTIVE. Read replies, FINAL write refusals and STOP-ALL state
 * reports therefore keep flowing, as design 7.3 requires.
 */
internal class RpcChannelRuntime(
    context: Context,
    private val manager: RpcConnectionManager,
    private val device: RpcDevice,
    private val deviceId: String,
    private val state: RpcRuntimeState,
    private val credentialExpiresAt: () -> Instant?,
) {
    private val clock = object : RpcClock {
        override fun wallTime(): Instant = Instant.now()
        override fun monotonicMs(): Long = SystemClock.elapsedRealtime()
    }
    private val deadlines = RpcClockOffset(clock)
    private val ledger = RpcLedger(
        FileRpcLedgerStore(
            File(
                File(context.applicationContext.filesDir, "rpc").apply { mkdirs() },
                "ledger.json",
            ).toPath(),
        ),
    )

    @Volatile
    private var lease: WriteLease? = null

    @Volatile
    private var safetyKnown: Boolean? = null

    private val clientSeq = AtomicLong(0)
    private val eventSeq = AtomicLong(0)
    private val activeDispatches = AtomicInteger(0)

    private val writeState = object : RpcWriteState {
        override fun connectionEpoch(): Long? = manager.snapshot.value.connectionEpoch

        override fun credentialsValid(): Boolean? =
            when (manager.snapshot.value.credentialState) {
                RpcCredentialState.ENROLLED, RpcCredentialState.EXPIRING_SOON -> true
                RpcCredentialState.EXPIRED, RpcCredentialState.NOT_ENROLLED -> false
                RpcCredentialState.UNAVAILABLE -> null
            }

        override fun safetyKnown(): Boolean? = safetyKnown

        override fun writeLease(): WriteLease? = lease
    }

    private val gate = RpcWriteGate(
        writeState, RpcStopAllSignal.state, rpcMethodRegistry(device), ledger, clock, deadlines,
    )
    private val dispatcher = RpcDispatcher(gate, clock, deadlines)

    private val channelProvider = RpcChannelStateProvider {
        val snap = manager.snapshot.value
        RpcChannelState(
            epoch = snap.connectionEpoch,
            credentialsValid = writeState.credentialsValid(),
            lastDisconnectCode = snap.lastDisconnectReason,
            queueDepth = state.queueDepth,
            credentialExpiresAt = credentialExpiresAt(),
        )
    }

    private val executor = RpcMethodExecutor(device, channelProvider, ledger, deviceId, clock) {
        RpcStopAllSignal.state.withSnapshot { it.active }
    }

    private var scope: CoroutineScope? = null

    fun start() {
        if (scope != null) return
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = worker
        worker.launch { refreshSnapshot() }
        // Keeps the heartbeat's device fields current on an idle channel;
        // without it they froze at the welcome-time reading.
        worker.launch { RpcSnapshotRefresh.loop { refreshSnapshot() } }
        worker.launch {
            manager.negotiatedWelcome.collect { welcome ->
                if (welcome == null) return@collect
                // A new epoch never inherits a lease (the receiver drops
                // it too); a fresh write_lease frame re-arms writes.
                lease = null
                updateOffset(welcome.server_wall_time)
                refreshSnapshot()
            }
        }
        worker.launch { pump() }
        worker.launch {
            RpcStopAllSignal.transitions.collect { active -> emitStopAllChanged(active) }
        }
    }

    fun stop() {
        scope?.cancel()
        scope = null
    }

    private suspend fun pump() {
        val worker = scope ?: return
        manager.inboundFrames.collect { frame ->
            val root = runCatching {
                RPC_JSON.parseToJsonElement(frame.text) as? JsonObject
            }.getOrNull() ?: return@collect
            when (root.stringValue("type")) {
                "write_lease" -> updateLease(root["body"] as? JsonObject)
                "heartbeat_ack" -> (root["body"] as? JsonObject)
                    ?.stringValue("server_wall_time")?.let { updateOffset(it) }
                "request" -> {
                    RpcStopAllSignal.evaluateFromApp()
                    worker.launch { handleRequest(frame) }
                }
                // auth_error / go_away are consumed by the connection
                // manager itself; events and responses are not served on
                // this channel in v1.
                else -> Unit
            }
        }
    }

    private suspend fun handleRequest(frame: RpcInboundFrame) {
        refreshSnapshot()
        val decoded = RpcEnvelopeCodec.decode(frame.text.toByteArray(Charsets.UTF_8))
        if (decoded !is RpcDecodeResult.Decoded) {
            // Malformed frame: no valid envelope exists to answer in.
            return
        }
        val envelope = decoded.envelope
        val request = envelope.request()
        when (val offer = dispatcher.offer(deviceId, envelope.connectionEpoch, request)) {
            is DispatchOffer.Rejected -> sendEnvelope(
                MessageType.RESPONSE, envelope.sessionId, envelope.connectionEpoch,
                RpcResponse.failure(request.requestId, clock.wallTime(), offer.code),
            )
            is DispatchOffer.Queued -> {
                val ticket = offer.ticket
                val job = currentCoroutineContext().job
                executor.track(request.requestId, request.method, job)
                state.queueDepth = activeDispatches.incrementAndGet()
                try {
                    val final = dispatcher.dispatch(
                        ticket,
                        onAccepted = { accepted ->
                            sendEnvelope(
                                MessageType.RESPONSE, envelope.sessionId,
                                envelope.connectionEpoch, accepted,
                            )
                            dispatcher.acknowledge(ticket)
                        },
                        execute = { execution -> executor.execute(request, execution) },
                    )
                    state.lastCompletedRequestId = request.requestId
                    sendEnvelope(
                        MessageType.RESPONSE, envelope.sessionId,
                        envelope.connectionEpoch, final,
                    )
                } catch (_: CancellationException) {
                    // Cancelled (cancel_request): squad B's dispatcher has
                    // already recorded the interruption in the ledger; no
                    // FINAL is sent for it.
                } catch (_: Exception) {
                    // Dispatcher-level failure: nothing valid to send.
                } finally {
                    dispatcher.discard(ticket)
                    executor.untrack(request.requestId, job)
                    state.queueDepth = activeDispatches.decrementAndGet()
                    refreshSnapshot()
                }
            }
        }
    }

    private fun updateLease(body: JsonObject?) {
        body ?: return
        val leaseId = body.stringValue("lease_id")?.takeIf { it.isNotBlank() } ?: return
        val epoch = body.longValue("connection_epoch") ?: return
        val issuedAt = body.stringValue("issued_at")
            ?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return
        val expiresAt = body.stringValue("expires_at")
            ?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return
        val classes = (body["allowed_classes"] as? JsonArray)?.mapNotNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { name ->
                runCatching { SafetyClass.valueOf(name) }.getOrNull()
            }
        }?.toSet() ?: emptySet()
        val serverNow = deadlines.estimatedServerTime() ?: clock.wallTime()
        lease = WriteLease(
            leaseId, epoch, issuedAt, expiresAt, classes, clock.monotonicMs(),
            millisBetween(serverNow, expiresAt).coerceAtLeast(0),
        )
    }

    private fun updateOffset(serverWallTime: String) {
        val server = runCatching { Instant.parse(serverWallTime) }.getOrNull() ?: return
        deadlines.updateOffset(Duration.between(clock.wallTime(), server).toMillis())
    }

    /**
     * Serialized so a slow read that started earlier can never overwrite the
     * result of one that started later (periodic, welcome and request-driven
     * refreshes now overlap).
     */
    private suspend fun refreshSnapshot() = snapshotLock.withLock {
        val snap = runCatching { device.snapshot() }.getOrNull() ?: return@withLock
        state.snapshot = snap
        safetyKnown = snap.safetyKnown
    }

    private val snapshotLock = Mutex()

    private suspend fun emitStopAllChanged(active: Boolean) {
        val snap = manager.snapshot.value
        val sessionId = snap.sessionId ?: return
        val epoch = snap.connectionEpoch ?: return
        val body = buildJsonObject {
            put("event_id", UUID.randomUUID().toString())
            put("event_kind", "stop_all_changed")
            put("event_seq", eventSeq.incrementAndGet())
            put("occurred_at", clock.wallTime().toString())
            put("severity", "INFO")
            putJsonObject("payload") {
                put("active", active)
                RpcStopAllSignal.raisedSource?.let { put("source", it.wire) }
                if (RpcStopAllSignal.journalFailed) put("journal_failed", true)
            }
            putJsonObject("trace") {}
        }
        sendEnvelope(MessageType.EVENT, sessionId, epoch, body)
    }

    private suspend fun sendEnvelope(
        type: MessageType,
        sessionId: String,
        connectionEpoch: Long,
        body: JsonObject,
    ) {
        val envelope = RpcEnvelope(
            protocolVersion = 1,
            schemaVersion = 1,
            messageId = UUID.randomUUID().toString(),
            type = type,
            sessionId = sessionId,
            connectionEpoch = connectionEpoch,
            seq = clientSeq.incrementAndGet(),
            sentAt = clock.wallTime(),
            body = body,
        )
        manager.sendText(String(RpcEnvelopeCodec.encode(envelope), Charsets.UTF_8))
    }

    private fun JsonObject.stringValue(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.longValue(key: String): Long? =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
}
