package ai.closepaw.rpc

import ai.closepaw.app.SelfRestartDiagnostics
import android.content.Context
import android.os.Process
import android.os.UserManager
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Process-scoped adapter driven by ClosePaw's existing recovery sync. */
object RpcResidency {
    private const val AUDIT_TAG = "ClosePawMcpAudit"

    private var manager: RpcConnectionManager? = null
    private var runtime: RpcChannelRuntime? = null
    private var activeEndpoint: RpcEndpoint? = null
    private val channelState = RpcRuntimeState()

    private val driverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var driver: RpcResidencyDriver? = null

    @Volatile
    private var lastSelfCheckKey: String? = null

    @Synchronized
    fun transport(): RpcTransport? = manager

    /**
     * Starts the residency layer's own periodic driver (design F1), which
     * re-evaluates [sync] every 30 seconds for the life of the process.
     * Called from every process entry point (application onCreate, both
     * services' onCreate); idempotent — the first call wins and the rest
     * are no-ops. This removes the residency's dependence on triggers
     * owned by other components: a BFU-born process whose unlock
     * broadcast, foreground-service promotion or accessibility bind was
     * dropped still gets a sync pass within one driver interval of any
     * later state change, so the manager is created (and starts dialing)
     * without any component having to remember to ask.
     */
    fun ensureDriver(context: Context) {
        val app = context.applicationContext
        val current = driver ?: synchronized(this) {
            driver ?: RpcResidencyDriver { driverPass(app) }.also { driver = it }
        }
        current.ensureStarted(driverScope)
    }

    private fun driverPass(app: Context) {
        runCatching { sync(app) }
        runCatching { recordSelfCheck(app) }
    }

    /**
     * Post-boot self-verification, device side (design 6.1/6.3): on each
     * driver pass after the user is unlocked, D1 (manager exists), D2
     * (connection ACTIVE) and D3 (credential state usable) are evaluated.
     * Only transitions are written to the audit log — a persistent unmet
     * state leaves exactly one line, and recovery leaves one more — so
     * the failure is visible over the independent MCP leg (F6 exposes
     * the same snapshot in the recovery status) without a line per pass.
     * RPC disabled in settings is "not applicable", never unmet.
     */
    private fun recordSelfCheck(app: Context) {
        if (app.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return
        if (!runCatching { RpcSettingsStore(app).isEnabled() }.getOrDefault(false)) return
        val unmet = mutableListOf<String>()
        val current = manager
        if (current == null) {
            unmet += "manager_absent"
        } else {
            val snap = current.snapshot.value
            if (snap.state != RpcState.ACTIVE) unmet += "state=${snap.state.name}"
            if (snap.credentialState == RpcCredentialState.UNAVAILABLE) unmet += "credential_unavailable"
        }
        val key = unmet.joinToString(",")
        if (key == lastSelfCheckKey) return
        val previous = lastSelfCheckKey
        lastSelfCheckKey = key
        if (unmet.isEmpty()) {
            if (previous != null) {
                Log.i(AUDIT_TAG, "rpc self-check recovered: residency ACTIVE with usable credentials")
            }
        } else {
            Log.w(AUDIT_TAG, "rpc self-check unmet: $key")
        }
    }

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

        if (endpoint == activeEndpoint) {
            // Design F5: an unchanged endpoint keeps the manager, but a
            // runtime that could not be created at manager birth (the
            // enrolled identity was not readable yet) is completed here
            // instead of waiting for an endpoint change that may never
            // come — without this, the connection would dial with no
            // consumer for its inbound frames.
            completeRuntime(app)
            return
        }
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
            heartbeatFields = RpcHeartbeatFieldsProvider { heartbeatFields(app) },
            resumePosition = { RpcResumePosition(capabilitiesDigest = capabilitiesDigest()) },
        )
        connection.start()
        manager = connection
        activeEndpoint = endpoint
        startRuntime(app, connection, provider)
    }

    /**
     * Creates the method runtime for [connection] if an enrolled identity
     * is readable. The runtime exists only with an identity: the ledger
     * and the dispatcher are keyed by device_id.
     */
    private fun startRuntime(app: Context, connection: RpcConnectionManager, provider: AndroidRpcCredentialProvider) {
        if (runtime != null) return
        val identity = runCatching { provider.status().identity }.getOrNull() ?: return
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

    /** Retroactively creates the runtime for the live manager (design F5). */
    private fun completeRuntime(app: Context) {
        val connection = manager ?: return
        val endpoint = activeEndpoint ?: return
        val provider = AndroidRpcCredentialProvider(RpcSettingsStore(app), endpoint)
        val identityPresent = runCatching { provider.status().identity }.getOrNull() != null
        if (!rpcRuntimeCompletionNeeded(
                managerPresent = true,
                runtimePresent = runtime != null,
                identityPresent = identityPresent,
            )
        ) return
        startRuntime(app, connection, provider)
    }

    /**
     * Heartbeat extension fields (design 4.3): executor state, queue depth,
     * last completed request, local ADB summary, capabilities digest, and
     * persisted self-restart diagnostics. The connection manager calls this
     * on its IO worker. The runtime keeps [channelState] fresh
     * (re-read every [RpcSnapshotRefresh.INTERVAL_MS], plus on welcome and
     * around requests).
     */
    private fun heartbeatFields(app: Context): Map<String, JsonElement> {
        val fields = mutableMapOf<String, JsonElement>()
        channelState.snapshot?.let { snap ->
            fields["local_adb_state"] = JsonPrimitive(snap.adb.status.name)
            snap.adb.trustProbeClassification?.let {
                fields["local_adb_trust_probe_classification"] = JsonPrimitive(it)
            }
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
        runCatching { SelfRestartDiagnostics.read(app) }.getOrNull()?.let { heal ->
            fields["heal_last_decision"] = JsonPrimitive(heal.lastDecision)
            fields["heal_decision_at"] = JsonPrimitive(heal.decisionAtMs?.let {
                Instant.ofEpochMilli(it).toString()
            })
            fields["heal_restarts_24h"] = JsonPrimitive(heal.restarts24h)
            // Item 1: co-death dispatches are counted apart from the F2 budget above.
            fields["heal_codeath_restarts_24h"] = JsonPrimitive(heal.coDeathRestarts24h)
            fields["heal_death_class"] = JsonPrimitive(heal.lastDeathClass)
            // Item 6: whether the running server still shares adbd's cgroup (separate / blocked / ...).
            fields["server_cgroup"] = JsonPrimitive(heal.serverCgroup)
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
