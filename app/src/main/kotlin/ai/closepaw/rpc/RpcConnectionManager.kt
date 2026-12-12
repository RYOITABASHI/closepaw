package ai.closepaw.rpc

import ai.closepaw.util.EventJournal
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import java.io.File
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

class RpcConnectionManager(
    context: Context,
    private val endpoint: RpcEndpoint,
    private val credentials: RpcCredentialProvider,
    private val stopAll: () -> Boolean,
    private val heartbeatFields: RpcHeartbeatFieldsProvider = RpcHeartbeatFieldsProvider { emptyMap() },
    private val resumePosition: () -> RpcResumePosition = { RpcResumePosition() },
) : RpcTransport {
    private companion object {
        // Residency can replace the manager without restarting the process.
        @Volatile
        private var hasBuiltClientAuth = false
    }

    private val app = context.applicationContext
    private val authJournal = EventJournal { File(app.createDeviceProtectedStorageContext().filesDir, "auth-events.jsonl") }
    private var lastAuthTransition: RpcAuthTransition? = null
    private var authHistoryLoaded = false
    private val connectivity = checkNotNull(context.applicationContext.getSystemService(ConnectivityManager::class.java))
    private val users = checkNotNull(context.applicationContext.getSystemService(UserManager::class.java))
    private val power = context.applicationContext.getSystemService(PowerManager::class.java)
    private val lock = Any()
    private val pulse = Channel<Unit>(Channel.CONFLATED)
    private val lifecycle = RpcLifecycle()
    private val localAuthRetry = RpcLocalAuthRetry()
    private val epoch = RpcEpoch()
    private val snapshots = MutableStateFlow(RpcConnectionSnapshot())
    private val frames = MutableSharedFlow<RpcInboundFrame>(extraBufferCapacity = 16)
    override val snapshot = snapshots.asStateFlow()
    override val inboundFrames = frames.asSharedFlow()
    private var scope: CoroutineScope? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var network: Network? = null
    private var networkDirty = true
    private var socket: WebSocket? = null
    private var client: OkHttpClient? = null
    private var status = RpcCredentialStatus(null, RpcCredentialState.NOT_ENROLLED)
    private var stopped = false
    private var attempts = 0
    private var retryAt = 0L
    private var handshakeDeadline = 0L
    private var lastHeartbeatResponse = 0L
    private var nextHeartbeat = 0L
    private var connectedSince: Long? = null
    private var disconnectReason: String? = null
    private var welcome: RpcWelcome? = null
    private var explicitRetry = false
    private val unlockTracker = RpcUnlockTracker()

    /** The welcome carries peer resume positions and the opaque lease description. */
    private val welcomes = MutableStateFlow<RpcWelcome?>(null)
    val negotiatedWelcome = welcomes.asStateFlow()

    override fun start() {
        synchronized(lock) {
            if (scope != null) return
            val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = worker
            val listener = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = signal(worker, networkChanged = true)
                override fun onLost(network: Network) = signal(worker, networkChanged = true)
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    signal(worker, networkChanged = true)
            }
            try {
                connectivity.registerDefaultNetworkCallback(listener)
                callback = listener
            } catch (_: RuntimeException) {
                disconnectReason = "network_callback_unavailable"
                publish()
            }
            worker.launch {
                val last = runCatching {
                    authJournal.latest()?.let {
                        RpcAuthTransition(
                            RpcAuthTransitionKind.valueOf(it.getString("event")),
                            Instant.parse(it.getString("at")),
                        )
                    }
                }.getOrNull()
                synchronized(lock) {
                    if (scope !== worker) return@launch
                    if (lastAuthTransition == null) lastAuthTransition = last
                    authHistoryLoaded = true
                }
                Log.w("ClosePawMcpAudit", "rpc tick loop started")
                while (true) {
                    val sleep = synchronized(lock) {
                        if (scope !== worker) return@launch
                        tick()
                        nextCheckDelay()
                    }
                    withTimeoutOrNull(sleep) { pulse.receive() }
                }
            }
        }
    }

    override fun stop() {
        Log.w("ClosePawMcpAudit", "rpc manager stop() called")
        synchronized(lock) {
            scope?.cancel()
            scope = null
            callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            callback = null
            network = null
            networkDirty = true
            explicitRetry = false
            attempts = 0
            closeSocket("stopped")
            move(RpcLifecycleEvent.DISABLE)
        }
    }

    override fun requestReconnect(reason: String) {
        synchronized(lock) {
            val worker = scope ?: return
            explicitRetry = true
            // The caller's reason is not copied into telemetry because it may contain sensitive text.
            signal(worker)
        }
    }

    override suspend fun sendText(frame: String): RpcSendResult = synchronized(lock) {
        applyStopAll()
        // Design 7.3 split (integration): section 7 gates WRITES, and under
        // STOP-ALL reads, heartbeat, STOP-ALL state reports and credential
        // processing must continue. In v1 the device originates only
        // responses and events on this channel (requests flow VM -> device
        // only) and write execution is denied fail-closed by the write gate,
        // so sending is permitted in SUSPENDED as well as ACTIVE: read
        // replies, FINAL write refusals and stop_all_changed reports keep
        // flowing while the socket is held open in SUSPENDED.
        if (lifecycle.state != RpcState.ACTIVE && lifecycle.state != RpcState.SUSPENDED) {
            return@synchronized RpcSendResult.NotActive(lifecycle.state)
        }
        if (frame.toByteArray(Charsets.UTF_8).size > RPC_MAX_MESSAGE_BYTES) {
            return@synchronized RpcSendResult.IoFailure("frame_too_large")
        }
        if (socket?.send(frame) == true) return@synchronized RpcSendResult.Sent
        fail("send_failed")
        RpcSendResult.IoFailure("send_failed")
    }

    private fun signal(worker: CoroutineScope, networkChanged: Boolean = false) {
        worker.launch {
            synchronized(lock) {
                if (scope !== worker) return@launch
                networkDirty = networkDirty || networkChanged
                if (authHistoryLoaded) tick()
            }
        }
    }

    private fun tick() {
        val unlocked = users.isUserUnlocked
        val unlockEdge = unlockTracker.sample(unlocked)
        val previousStatus = status
        status = if (unlocked) credentials.status() else RpcCredentialStatus(null, RpcCredentialState.UNAVAILABLE)
        if (!unlocked || status.state == RpcCredentialState.NOT_ENROLLED) {
            if (socket != null) closeSocket("credentials_unavailable")
            parkDiag("locked_or_not_enrolled")
            move(RpcLifecycleEvent.DISABLE)
            return
        }
        move(RpcLifecycleEvent.ENABLE)
        if (status.state == RpcCredentialState.UNAVAILABLE) {
            // Credential material is temporarily unreadable (e.g. this
            // process was born before the first unlock and keystore / CE
            // storage access has not recovered): retry with backoff
            // instead of parking in AUTH_BLOCKED. The status is re-read
            // on every tick; once it recovers, the explicit-retry path
            // below fires on the UNAVAILABLE-to-usable transition.
            if (socket != null) closeSocket("credentials_unavailable")
            if (lifecycle.state != RpcState.BACKOFF) {
                move(RpcLifecycleEvent.AUTH_FAILURE_RETRYABLE)
                scheduleRetry(null)
            }
            return
        }
        if (status.state == RpcCredentialState.EXPIRED) {
            if (socket != null) closeSocket("credentials_unavailable")
            localAuthRetry.clear()
            move(RpcLifecycleEvent.AUTH_FAILURE, "credentials_expired")
            return
        }

        val oldNetwork = network
        if (networkDirty) {
            networkDirty = false
            network = connectivity.activeNetwork?.takeIf {
                connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            }
        }
        val activeNetwork = network
        val changed = oldNetwork != activeNetwork
        // Design F3: re-evaluate the unified STOP-ALL state on every
        // tick, immediately before it is consumed. A manager born in a
        // single sync pass — residency sync ran before McpMaintenance
        // existed, so the state was still unknown — would otherwise hold
        // the fail-closed "unknown = stopped" reading until some later
        // sync pass happened by, and never dial. Once the state is
        // determined this is a volatile read, so it costs nothing per
        // tick; the determination itself (folding the app-side latch)
        // is idempotent.
        RpcStopAllSignal.evaluateFromApp()
        applyStopAll()
        if (activeNetwork == null && (changed || lifecycle.state == RpcState.CONNECTING)) {
            closeSocket("network_lost")
            move(RpcLifecycleEvent.NETWORK_LOST)
        } else if (changed && socket != null) {
            if (lifecycle.state == RpcState.ACTIVE) {
                closeSocket("network_changed")
                move(RpcLifecycleEvent.NETWORK_CHANGED)
                return
            } else {
                closeSocket("network_changed")
            }
        }
        if (stopped) {
            parkDiag("stopped")
            maintainHeartbeat()
            return
        }
        if (activeNetwork == null) {
            parkDiag("no_network")
            return
        }
        parkDiag("reached_retry_eval")

        // A fresh user unlock is an explicit-retry trigger: it is the
        // event that proves credential storage is reachable again, and it
        // must free a manager parked by a BFU-era failure (AUTH_BLOCKED)
        // or waiting out a backoff, without waiting for the deadline.
        if (unlockEdge) explicitRetry = true
        if (explicitRetry || previousStatus.identity != status.identity ||
            previousStatus.state == RpcCredentialState.UNAVAILABLE) {
            explicitRetry = false
            if (lifecycle.state in setOf(RpcState.AUTH_BLOCKED, RpcState.ACTIVE, RpcState.BACKOFF)) {
                closeSocket("reconnect_requested")
                move(RpcLifecycleEvent.EXPLICIT_RETRY, "explicit_retry")
            }
        } else if (localAuthRetry.isDue(lifecycle.state, status.state, now())) {
            move(RpcLifecycleEvent.EXPLICIT_RETRY, "local_retry_timer")
        }
        move(RpcLifecycleEvent.DRAINED)
        move(RpcLifecycleEvent.NETWORK_READY)
        if (lifecycle.state == RpcState.BACKOFF && now() >= retryAt) move(RpcLifecycleEvent.RETRY_TIMER)
        if (lifecycle.state == RpcState.CONNECTING) {
            if (socket == null) connect(activeNetwork)
            else if (now() >= handshakeDeadline) fail("welcome_timeout")
        }
        maintainHeartbeat()
    }

    private fun applyStopAll() {
        stopped = stopAll()
        if (stopped) {
            if (lifecycle.state == RpcState.CONNECTING) closeSocket("stop_all")
            if (lifecycle.state == RpcState.ACTIVE) resetStableAttempts()
            move(RpcLifecycleEvent.STOP_ALL)
        } else if (lifecycle.state == RpcState.SUSPENDED &&
            status.state in setOf(RpcCredentialState.ENROLLED, RpcCredentialState.EXPIRING_SOON)) {
            if (socket != null) closeSocket("stop_all_cleared")
            move(RpcLifecycleEvent.RESUME)
        } else {
            publish()
        }
    }

    private fun connect(boundNetwork: Network) {
        val identity = status.identity ?: return
        val auth = try {
            credentials.buildClientAuth(identity)
        } catch (error: Exception) {
            val reason = rpcClientAuthFailureReason(error)
            closeSocket(reason)
            move(localAuthRetry.onBuildFailure(hasBuiltClientAuth, now()), "client_auth_unavailable")
            scheduleRetry(null)
            Log.w("ClosePawMcpAudit", reason)
            return
        }
        hasBuiltClientAuth = true
        try {
            val connectionClient = auth.clientBuilder()
                .socketFactory(boundNetwork.socketFactory)
                .dns(Dns { hostname -> boundNetwork.getAllByName(hostname).toList() })
                .build()
            client = connectionClient
            handshakeDeadline = now() + 30_000
            socket = connectionClient.newWebSocket(Request.Builder().url(endpoint.httpsUrl()).build(), listener(identity))
        } catch (_: Exception) {
            fail("client_auth_unavailable", auth = true)
        }
    }

    private fun listener(identity: RpcIdentity) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = onSocket(webSocket) {
            if (lifecycle.state != RpcState.CONNECTING) return@onSocket
            if (response.handshake?.localCertificates.isNullOrEmpty()) {
                fail("client_certificate_not_presented", auth = true)
                return@onSocket
            }
            val resume = runCatching(resumePosition).getOrElse {
                fail("resume_position_unavailable")
                return@onSocket
            }
            val hello = RpcHello(rig_id = identity.rigId, device_id = identity.deviceId,
                client_instance_id = rpcClientInstanceId, boot_id = rpcBootId, connection_id = UUID.randomUUID().toString(),
                last_server_seq_acked = resume.lastServerSeqAcked, last_client_seq_acked = resume.lastClientSeqAcked,
                capabilities_digest = resume.capabilitiesDigest, stop_all = stopped,
                client_wall_time = Instant.now().toString(), client_monotonic_ms = now())
            if (!webSocket.send(RPC_JSON.encodeToString(hello))) fail("hello_send_failed")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val receivedAt = now()
            onSocket(webSocket) { receive(text, receivedAt) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onSocket(webSocket) {
            rejectMessage(if (bytes.size > RPC_MAX_MESSAGE_BYTES) 1009 else 1003, "binary_frame")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = onSocket(webSocket) {
            fail(if (code == 1008) "peer_policy_rejected" else "peer_closed", auth = code == 1008)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val retryAfter = parseRetryAfter(response?.header("Retry-After"))
            runCatching { response?.close() }
            onSocket(webSocket) {
                Log.w("ClosePawMcpAudit", "rpc socket failure (diag): http=$code chain=" +
                    generateSequence(t) { it.cause }.take(5)
                        .joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message?.take(120)}" })
                val authError = code == 401 || code == 403 || generateSequence(t) { it.cause }
                    .any { it is SSLHandshakeException || it is SSLPeerUnverifiedException ||
                        it is java.security.cert.CertificateException ||
                        it is SSLException && it.message.orEmpty().contains("certificate", ignoreCase = true) }
                fail(if (authError) "authentication_failed" else "socket_io_failure", authError, retryAfter)
            }
        }
    }

    private inline fun onSocket(source: WebSocket, action: () -> Unit) {
        synchronized(lock) {
            if (socket !== source) return
            applyStopAll()
            if (socket === source) action()
        }
    }

    private fun receive(text: String, receivedAt: Long) {
        if (text.toByteArray(Charsets.UTF_8).size > RPC_MAX_MESSAGE_BYTES) {
            rejectMessage(1009, "frame_too_large")
            return
        }
        val message = runCatching { RPC_JSON.parseToJsonElement(text) as JsonObject }.getOrElse {
            rejectMessage(1007, "invalid_json")
            return
        }
        val type = message.string("type")
        val hasEpoch = "connection_epoch" in message
        val frameEpoch = (message["connection_epoch"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        if (lifecycle.state != RpcState.CONNECTING &&
            ((hasEpoch && frameEpoch == null) || !epoch.accepts(frameEpoch))) return
        if (type == "go_away") {
            val body = message["body"] as? JsonObject ?: message
            val reason = body.string("reason")
            val retry = (body["retry_after_ms"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
            fail(
                when (reason) {
                    "credential_revoked", "rig_mismatch", "epoch_rejected" -> reason
                    else -> "go_away"
                },
                auth = reason == "credential_revoked" || reason == "rig_mismatch",
                retryAfterMs = retry,
            )
            return
        }
        if (lifecycle.state == RpcState.CONNECTING) {
            val handshake = runCatching { decodeWelcome(text) }.getOrElse {
                fail("invalid_welcome")
                return
            }
            if (!epoch.adopt(handshake.connection_epoch)) {
                fail("stale_welcome_epoch")
                return
            }
            welcome = handshake
            welcomes.value = handshake
            connectedSince = receivedAt
            lastHeartbeatResponse = receivedAt
            nextHeartbeat = receivedAt + RpcTiming.heartbeat()
            move(RpcLifecycleEvent.WELCOME)
            return
        }
        if (type == "welcome") {
            fail("duplicate_welcome")
            return
        }
        if (type == "heartbeat_ack") lastHeartbeatResponse = receivedAt
        val current = epoch.current ?: return
        if (!frames.tryEmit(RpcInboundFrame(text, receivedAt, current))) fail("inbound_consumer_overflow")
    }

    private fun maintainHeartbeat() {
        val current = epoch.current ?: return
        if (lifecycle.state == RpcState.ACTIVE) resetStableAttempts()
        val at = now()
        if (at - lastHeartbeatResponse >= RpcTiming.HEARTBEAT_TIMEOUT_MS) {
            fail("heartbeat_timeout")
            return
        }
        if (at < nextHeartbeat) return
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        val extension = runCatching { heartbeatFields.fields() }.getOrDefault(emptyMap())
        val heartbeat = buildJsonObject {
            extension.forEach { (key, value) -> put(key, value) }
            put("type", "heartbeat")
            put("connection_epoch", current)
            put("client_monotonic_ms", at)
            put("stop_all", stopped)
            put("connection_state", lifecycle.state.name)
            put("auth_blocked", lifecycle.state == RpcState.AUTH_BLOCKED)
            put("auth_last_transition", JsonPrimitive(lastAuthTransition?.kind?.name))
            put("auth_last_transition_at", JsonPrimitive(lastAuthTransition?.at?.toString()))
            put("power_save", power?.isPowerSaveMode == true)
            put("network_type", when {
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "vpn"
                else -> "other"
            })
        }
        if (socket?.send(heartbeat.toString()) != true) fail("heartbeat_send_failed")
        else nextHeartbeat = at + RpcTiming.heartbeat()
    }

    private fun rejectMessage(code: Int, reason: String) {
        socket?.close(code, reason)
        fail(reason, cancelSocket = false)
    }

    private fun fail(reason: String, auth: Boolean = false, retryAfterMs: Long? = null, cancelSocket: Boolean = true) {
        closeSocket(reason, cancelSocket)
        // An auth failure observed while the credential store is
        // unreachable (user still locked, or the provider reads
        // UNAVAILABLE) is transient — at the TLS layer it is
        // indistinguishable from a bad certificate, but BFU must never
        // park the client permanently. rpcAuthFailureEvent routes it to
        // the retryable event; only a rejection with usable material in
        // hand while unlocked parks in AUTH_BLOCKED.
        val event = if (auth) {
            rpcAuthFailureEvent(users.isUserUnlocked, status.state)
        } else {
            RpcLifecycleEvent.IO_FAILURE
        }
        move(event, reason)
        if (event != RpcLifecycleEvent.AUTH_FAILURE) scheduleRetry(retryAfterMs)
    }

    private fun scheduleRetry(retryAfterMs: Long?) {
        if (lifecycle.state == RpcState.BACKOFF) {
            val at = now()
            retryAt = at + RpcTiming.backoff(attempts, retryAfterMs).coerceAtMost(Long.MAX_VALUE - at)
            attempts = (attempts + 1).coerceAtMost(9)
            pulse.trySend(Unit)
        }
    }

    private fun closeSocket(reason: String, cancelSocket: Boolean = true) {
        if (lifecycle.state == RpcState.ACTIVE) resetStableAttempts()
        if (cancelSocket) socket?.cancel()
        socket = null
        client?.connectionPool?.evictAll()
        client = null
        epoch.invalidate()
        connectedSince = null
        welcome = null
        welcomes.value = null
        disconnectReason = reason
    }

    private fun move(event: RpcLifecycleEvent, reason: String? = null) {
        val previous = lifecycle.state
        lifecycle.move(event)
        val kind = rpcAuthTransitionKind(previous, lifecycle.state, event, lastAuthTransition?.kind)
        if (kind != null) {
            val transition = RpcAuthTransition(kind, Instant.now())
            lastAuthTransition = transition
            runCatching {
                authJournal.append(JSONObject().apply {
                    put("event", kind.name)
                    put("at", transition.at.toString())
                    put("reason", reason)
                })
            }
        }
        if (lifecycle.state == RpcState.AUTH_BLOCKED) {
            // Arm the local retry deadline on entry only: ticks keep
            // calling move() while parked, and re-arming on every call
            // would push the deadline forward forever.
            if (previous != RpcState.AUTH_BLOCKED) {
                localAuthRetry.onParked(now())
                Log.w("ClosePawMcpAudit", "rpc auth retry armed: deadline_in_ms=120000")
            }
        } else {
            localAuthRetry.clear()
        }
        if (reason == "local_retry_timer") {
            Log.w("ClosePawMcpAudit", "rpc local retry timer fired")
        }
        publish()
    }

    private var lastParkDiag: String? = null

    /**
     * Diagnostic: while parked in AUTH_BLOCKED, name the tick branch that
     * keeps the manager from re-entering connect(). Logged only when the
     * blocker changes, so the audit log stays lean.
     */
    private fun parkDiag(blocker: String) {
        if (lifecycle.state != RpcState.AUTH_BLOCKED) {
            if (lastParkDiag != null) {
                lastParkDiag = null
                Log.w("ClosePawMcpAudit", "rpc park cleared")
            }
            return
        }
        if (blocker == lastParkDiag) return
        lastParkDiag = blocker
        Log.w("ClosePawMcpAudit", "rpc park blocker: $blocker deadline=${localAuthRetry.deadline()} now=${now()}")
    }

    private fun publish() {
        snapshots.value = RpcConnectionSnapshot(lifecycle.state, epoch.current, welcome?.session_id,
            connectedSince, disconnectReason, stopped, status.state)
    }

    private fun nextCheckDelay(): Long {
        val deadline = when {
            epoch.current != null -> minOf(nextHeartbeat, lastHeartbeatResponse + RpcTiming.HEARTBEAT_TIMEOUT_MS)
            lifecycle.state == RpcState.BACKOFF -> retryAt
            lifecycle.state == RpcState.CONNECTING && socket != null -> handshakeDeadline
            lifecycle.state == RpcState.DRAINING -> return 1L
            else -> return 1_000L
        }
        return (deadline - now()).coerceIn(1L, 1_000L)
    }

    private fun resetStableAttempts() {
        val since = connectedSince ?: return
        if (RpcTiming.stable(now() - since)) attempts = 0
    }

    private fun now() = SystemClock.elapsedRealtime()
}

private fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun parseRetryAfter(header: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    if (header == null) return null
    val value = header.trim()
    value.toLongOrNull()?.let {
        return it.takeIf { seconds -> seconds >= 0 }?.coerceAtMost(Long.MAX_VALUE / 1_000)?.times(1_000)
    }
    return runCatching {
        (ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMs)
            .coerceAtLeast(0)
    }.getOrNull()
}
