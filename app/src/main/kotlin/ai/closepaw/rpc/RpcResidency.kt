package ai.closepaw.rpc

import android.content.Context
import android.os.Process
import android.os.UserManager
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Process-scoped adapter driven by ClosePaw's existing recovery sync. */
object RpcResidency {
    private var manager: RpcConnectionManager? = null
    private var runtime: RpcChannelRuntime? = null
    private var activeEndpoint: RpcEndpoint? = null
    private val channelState = RpcRuntimeState()

    @Synchronized
    fun transport(): RpcTransport? = manager

    /**
     * Pokes the live connection manager (if any) to retry now. Driven by
     * the USER_UNLOCKED path: a manager parked in AUTH_BLOCKED by a
     * BFU-era failure, or waiting out a backoff, retries immediately on
     * unlock instead of waiting for a process restart.
     */
    @Synchronized
    fun requestReconnect(reason: String) {
        manager?.requestReconnect(reason)
    }

    @Synchronized
    fun sync(context: Context) {
        val app = context.applicationContext
        // Install the durable STOP-ALL journal before any evaluation that can
        // raise the latch, so every firing in this process is recorded. The
        // journal is a device-local audit artifact: it is installed whether or
        // not the RPC endpoint is enabled.
        RpcStopAllSignal.installJournal(
            RpcStopAllJournal(
                FileRpcLedgerStore(
                    File(
                        File(app.filesDir, "rpc").apply { mkdirs() },
                        "stop_all_journal.json",
                    ).toPath(),
                ),
            ),
            processBoot = "pid=${Process.myPid()}",
        )
        // The unified STOP-ALL state is evaluated even when the endpoint
        // does not change: RpcStopAllSignal is the write gate's authority,
        // and its app-side latch lives in McpMaintenance.
        RpcStopAllSignal.evaluateFromApp()
        val endpoint = runCatching {
            if (app.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return@runCatching null
            val store = RpcSettingsStore(app)
            if (!store.isEnabled()) return@runCatching null
            store.endpoint()?.also { it.httpsUrl() }
        }.getOrNull()

        if (endpoint == activeEndpoint) return
        runtime?.stop()
        runtime = null
        manager?.stop()
        manager = null
        activeEndpoint = null
        if (endpoint == null) return

        val store = RpcSettingsStore(app)
        val provider = AndroidRpcCredentialProvider(store, endpoint)
        val connection = RpcConnectionManager(
            app, endpoint, provider,
            stopAll = { RpcStopAllSignal.transportStopped() },
            heartbeatFields = RpcHeartbeatFieldsProvider { heartbeatFields() },
            resumePosition = { RpcResumePosition(capabilitiesDigest = capabilitiesDigest()) },
        )
        connection.start()
        manager = connection
        activeEndpoint = endpoint

        // The method runtime exists only with an enrolled identity: the
        // ledger and the dispatcher are keyed by device_id.
        val identity = runCatching { provider.status().identity }.getOrNull()
        if (identity != null) {
            val channelRuntime = RpcChannelRuntime(
                app, connection, AndroidRpcDevice(app), identity.deviceId, channelState,
                credentialExpiresAt = {
                    runCatching { provider.status().identity?.notAfterEpochMs }
                        .getOrNull()?.let(Instant::ofEpochMilli)
                },
            )
            channelRuntime.start()
            runtime = channelRuntime
        }
    }

    /**
     * Heartbeat extension fields (design 4.3): executor state, queue depth,
     * last completed request, local ADB summary, capabilities digest. Read
     * by the connection manager under its own lock; everything here is a
     * cheap volatile read — the runtime keeps [channelState] fresh.
     */
    private fun heartbeatFields(): Map<String, JsonElement> {
        val fields = mutableMapOf<String, JsonElement>()
        channelState.snapshot?.let { snap ->
            fields["local_adb_state"] = JsonPrimitive(snap.adb.status.name)
            fields["wireless_debugging_state"] = JsonPrimitive(when {
                snap.wirelessEnabled != true -> "DISABLED"
                snap.listenerObserved == true -> "LISTENING"
                else -> "ENABLED_UNOBSERVED"
            })
            fields["executor_state"] = JsonPrimitive(snap.executorState)
        }
        fields["queue_depth"] = JsonPrimitive(channelState.queueDepth)
        channelState.lastCompletedRequestId?.let {
            fields["last_completed_request_id"] = JsonPrimitive(it)
        }
        fields["capabilities"] = JsonArray(RpcMethods.all.keys.map { JsonPrimitive(it) })
        fields["capabilities_digest"] = JsonPrimitive(capabilitiesDigest())
        manager?.snapshot?.value?.credentialState?.let {
            fields["credential_state"] = JsonPrimitive(it.name)
        }
        return fields
    }

    private fun capabilitiesDigest(): String {
        val material = RpcMethods.all.keys.joinToString(",")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return "sha256:" + digest.joinToString("") { "%02x".format(it) }
    }
}
