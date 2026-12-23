package ai.closepaw.app

import ai.closepaw.BuildConfig
import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.mcp.McpBackend
import ai.closepaw.mcp.McpHandler
import ai.closepaw.mcp.McpHttpServer
import ai.closepaw.mcp.McpRunRegistry
import ai.closepaw.mcp.McpSettingsStore
import ai.closepaw.onboarding.OnboardingStore
import ai.closepaw.update.SelfUpdate
import ai.closepaw.util.EventJournal
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

internal object McpRunStatus {
    fun of(kind: ShellyRunState.Finished.Kind): McpRunRegistry.Status = when (kind) {
        ShellyRunState.Finished.Kind.DONE -> McpRunRegistry.Status.COMPLETED
        ShellyRunState.Finished.Kind.STOPPED -> McpRunRegistry.Status.CANCELLED
        ShellyRunState.Finished.Kind.FAILED -> McpRunRegistry.Status.FAILED
    }

    /** Records a background run's terminal state for [handle] (first report wins). */
    fun complete(registry: McpRunRegistry, handle: String, finished: ShellyRunState.Finished): Boolean =
        registry.complete(handle, of(finished.kind), ShellyResultCallback.truncateSummary(finished.message))

    /** Message returned to the MCP client for a refused start. */
    fun refusalMessage(block: ShellyBackgroundRun.Block): String = when (block) {
        ShellyBackgroundRun.Block.ACCESSIBILITY_OFF -> "ClosePaw's accessibility service is not bound"
        ShellyBackgroundRun.Block.ONBOARDING_REQUIRED -> "ClosePaw setup is not finished"
        ShellyBackgroundRun.Block.OVERLAY_PERMISSION_MISSING -> "ClosePaw lacks the display-over-other-apps permission"
        ShellyBackgroundRun.Block.CREDENTIALS_MISSING -> "No credentials for ClosePaw's selected model"
        ShellyBackgroundRun.Block.BUSY -> "ClosePaw is busy with another task"
        ShellyBackgroundRun.Block.VIRTUAL_DISPLAY_UNAVAILABLE ->
            "ClosePaw's virtual display is unavailable (background execution is not ready)"
    }
}

/** Service readiness and result callbacks for externally driven sessions. */
internal class AgentServiceMcpBackend(
    private val app: Context,
) : McpBackend {
    @Volatile var brainStopHandler: ((String) -> Boolean)? = null

    internal fun reportExternalRefusal(
        correlation: ShellyBackgroundRun.ResultCorrelation,
        message: String?,
    ): Boolean {
        return try {
            val payload = ShellyPendingResult(correlation).claimFailed(message, System.currentTimeMillis())
                ?: return false
            ShellyResultCallback.send(app, payload, logRequestId = false)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "External refusal callback failed: ${e.javaClass.simpleName}")
            false
        }
    }

    internal fun sendBrainResult(payload: ShellyResultCallback.Payload?) {
        payload ?: return
        try {
            ShellyResultCallback.send(app, payload, logRequestId = false)
        } catch (e: Throwable) {
            Log.e(TAG, "External session callback failed: ${e.javaClass.simpleName}")
        }
    }

    internal fun externalPrecheck(): (AgentService) -> ShellyBackgroundRun.Decision {
        val onboardingCompleted = OnboardingStore(app).isCompleted
        val canDrawOverlays = Settings.canDrawOverlays(app)
        val displayAdmission = ShizukuReadiness.verifyForAdmission()
        return { service ->
            ShellyBackgroundRun.precheck(
                accessibilityConnected = AgentService.instance === service,
                onboardingCompleted = onboardingCompleted,
                canDrawOverlays = canDrawOverlays,
                // The external driver never calls ClosePaw's LLM.
                credentialsMissing = false,
                sessionBusy = service.isSessionBusy(),
                virtualDisplayReady = ShizukuReadiness.canAdmit(displayAdmission),
                allowMainDisplay = false,
            )
        }
    }

    override fun stopRun(runHandle: String): Boolean = brainStopHandler?.invoke(runHandle) == true

    override fun status(): McpBackend.Status {
        val bound = AgentService.instance != null
        val settingOn = accessibilitySettingOn(app)
        return McpBackend.Status(
            version = BuildConfig.VERSION_NAME,
            virtualDisplayReady = probeVirtualDisplayReady(),
            accessibilityReady = bound,
            accessibilitySettingOn = settingOn,
        )
    }

    companion object {
        private const val TAG = "ClosePawMcp"
    }
}

/**
 * Owns the MCP HTTP server. The server runs only while the settings toggle is ON (default OFF):
 * [sync] is called when AgentService is created or connects, and whenever the toggle changes.
 * Call off the main thread (Keystore-backed token read, socket bind).
 */
internal object McpServerController {
    private var adbChannel: AdbShellChannel? = null
    private const val TAG = "ClosePawMcp"
    private const val AUDIT_TAG = "ClosePawMcpAudit"

    sealed interface State {
        data object Off : State
        data class Running(val port: Int) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()

    private val registry = McpRunRegistry()
    @Volatile internal var brainSessions: AgentServiceBrainSessions? = null
        private set

    @Volatile private var token: String? = null
    private var server: McpHttpServer? = null
    private var handler: McpHandler? = null
    private var monitorJob: Job? = null
    private var outstanding: McpLoopbackProbe? = null
    private var generation = 0L
    @Volatile private var plan = McpSocketMonitor()
    val probeSnapshot: McpProbeSnapshot get() = plan.snapshot
    @Volatile private var socketStatus = JsonObject(emptyMap())
    private var maintenance: McpMaintenance? = null

    @Synchronized
    fun sync(context: Context) {
        val app = context.applicationContext
        runCatching { ai.closepaw.rpc.RpcResidency.sync(app) }
        val runStore = RunRecoveryStore.get(app)
        val store = McpSettingsStore(app)
        if (!store.isEnabled()) {
            stopLocked()
            return
        }
        if (server != null) {
            if (server?.isRunning == false) bindLocked()
            return
        }
        token = store.tokenOrCreate()
        val channel = adbChannel ?: AdbShellChannel(app).also { adbChannel = it }
        val worker = maintenance ?: McpMaintenance(
            app, channel, runStore,
            activeRuns = { registry.activeCount() + (brainSessions?.activeCount() ?: 0) },
            engageRestartLatch = { holdMs ->
                val now = android.os.SystemClock.elapsedRealtime()
                brainSessions?.tryEngageSelfRestartLatch(now, holdMs)
                    ?: true.also { SelfRestartLatch.engage(now, holdMs) }
            },
        ).also {
            maintenance = it
            it.start()
        }
        // Design F3 (second half): the residency sync at the top of this
        // pass ran before McpMaintenance existed, so the unified
        // STOP-ALL state may still have been unknown when the connection
        // manager was born in this same pass. Re-sync now that
        // maintenance exists: the state is evaluated, and the manager —
        // its endpoint unchanged — keeps running and dials with the
        // determined state. (The manager also re-evaluates per tick, so
        // this is belt and braces for the birth pass itself.)
        runCatching { ai.closepaw.rpc.RpcResidency.sync(app) }
        val backend = AgentServiceMcpBackend(app)
        val brains = brainSessions ?: AgentServiceBrainSessions({ AgentService.instance }, backend, runStore)
            .also { brainSessions = it }
        brains.updateBackend(backend)
        backend.brainStopHandler = brains::stop
        val deviceOps = McpDeviceOps(app, worker::obtainLogcatService) { line -> Log.i(AUDIT_TAG, line) }
        val coordinatorOps by lazy { CoordinatorOperationTools(worker.coordinatorJournal, worker::duplicateAdjudicationLive, worker::checkRecovery) }
        val h = McpHandler(
            expectedToken = { token },
            registry = registry,
            backend = backend,
            audit = { line -> Log.i(AUDIT_TAG, line) },
            serverVersion = BuildConfig.VERSION_NAME,
            adbStatus = {
                val ports = channel.portStatus()
                McpHandler.AdbStatus(
                    paired = channel.paired,
                    connected = channel.isConnected(),
                    lastPort = ports.lastPort,
                    lastSuccessfulAt = ports.lastSuccessfulAt,
                    discoveredPort = ports.discoveredPort,
                    discoveredAt = ports.discoveredAt,
                    discoverySource = ports.discoverySource,
                    lastConnectionError = channel.lastConnectionError,
                )
            },
            selfUpdate = SelfUpdate.mcpHook(app, channel),
            typedOps = { name, args ->
                when (name) {
                    CoordinatorOperationTools.APPLY, CoordinatorOperationTools.QUERY -> coordinatorOps.call(name, args)
                    else -> deviceOps.call(name, args)
                }
            },
            sessionOps = brains::handle,
            sessionResults = brains,
            sessionStartRefusal = brains::reportRefusedStart,
            recoveryStatus = worker::status,
            socketStatus = { socketStatus },
        )
        handler = h
        val journal = EventJournal(File(app.filesDir, "mcp-sockets.jsonl"))
        replaceLocked(worker, journal)
        // Initial bind failures still wait for sync. A failed transport restart retries on ticks.
        if (server?.isRunning == true) {
            monitorJob = monitor(worker, journal)
        } else {
            server = null
            handler = null
        }
    }

    private fun replaceLocked(worker: McpMaintenance, journal: EventJournal) {
        outstanding?.close()
        outstanding = null
        server?.stop()
        lateinit var listener: McpHttpServer
        listener = McpHttpServer(
            checkNotNull(handler),
            onError = { Log.w(TAG, it) },
            onAcceptExit = { reason ->
                synchronized(this) {
                    if (server === listener) {
                        val action = plan.acceptExit(SystemClock.elapsedRealtime(), System.currentTimeMillis(), reason)
                        recordLocked(worker, journal, action, null, listener.inFlightCount)
                    }
                }
            },
        )
        server = listener
        generation++
        bindLocked()
    }

    private fun bindLocked() {
        val listener = checkNotNull(server)
        try {
            listener.start()
            plan.beginGeneration(generation)
            _state.value = State.Running(listener.boundPort)
            Log.i(TAG, "MCP server listening on 0.0.0.0:${listener.boundPort}")
        } catch (e: IOException) {
            Log.w(TAG, "MCP server failed to start: ${e.javaClass.simpleName}")
            _state.value = State.Failed(e.javaClass.simpleName)
        }
    }

    @Synchronized
    fun checkRecovery() {
        maintenance?.checkRecovery()
    }

    @Synchronized
    fun setEnabled(context: Context, enabled: Boolean) {
        McpSettingsStore(context.applicationContext).setEnabled(enabled)
        sync(context)
        if (enabled) {
            McpRecoveryService.ensureStarted(context, "settings_enabled")
        } else {
            context.stopService(android.content.Intent(context, McpRecoveryService::class.java))
        }
    }

    /** Current token (created on first use), for the settings screen. */
    @Synchronized
    fun tokenForDisplay(context: Context): String = McpSettingsStore(context.applicationContext).tokenOrCreate()

    /** New token; the old one is rejected from the next request on, and all sessions are dropped. */
    @Synchronized
    fun regenerateToken(context: Context): String {
        val fresh = McpSettingsStore(context.applicationContext).regenerateToken()
        token = fresh
        handler?.clearSessions()
        Log.i(AUDIT_TAG, "mcp token regenerated")
        return fresh
    }

    private fun closeWait(): Int? = runCatching {
        File("/proc/net/tcp").useLines { McpSocketMonitor.count(it) }
    }.getOrNull()

    private fun monitor(worker: McpMaintenance, journal: EventJournal): Job =
        CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                val waiting = closeWait()
                synchronized(this@McpServerController) {
                    if (!isActive || maintenance !== worker) return@launch
                    val listener = server ?: return@launch
                    if (!listener.isRunning) bindLocked()
                    val flight = listener.inFlightCount
                    val action = plan.sample(SystemClock.elapsedRealtime(), waiting, flight)
                    val startProbe = listener.isRunning && plan.probeDue() &&
                        outstanding == null && !plan.snapshot.recovering
                    if (startProbe) {
                        val probe = McpLoopbackProbe(listener.boundPort)
                        outstanding = probe
                        val tag = generation
                        val busy = McpSocketMonitor.underPressure(waiting, flight)
                        launch { exchange(probe, tag, busy, worker, journal) }
                    }
                    recordLocked(worker, journal, action, waiting, flight, pending = startProbe)
                }
                delay(McpSocketMonitor.PERIOD_MS)
            }
        }

    private suspend fun exchange(
        probe: McpLoopbackProbe,
        tag: Long,
        busyAtStart: Boolean,
        worker: McpMaintenance,
        journal: EventJournal,
    ) {
        val result = probe.run()
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val waiting = closeWait()
        synchronized(this) {
            if (outstanding !== probe || generation != tag) return
            outstanding = null
            val flight = server?.inFlightCount ?: return
            val decision = plan.probe(
                tag, result, elapsed, wall,
                busyAtStart || McpSocketMonitor.underPressure(waiting, flight),
            ) ?: return
            recordLocked(worker, journal, decision, waiting, flight, result, probe.connected)
        }
    }

    // All detectors commit under the controller lock. Only the transport is replaced.
    private fun recordLocked(
        worker: McpMaintenance,
        journal: EventJournal,
        action: McpSocketMonitor.Action,
        waiting: Int?,
        flight: Int,
        outcome: ProbeOutcome = ProbeOutcome.SKIPPED,
        connected: Boolean? = null,
        pending: Boolean = false,
    ) {
        val sampled = plan.snapshot
        val accepted = server?.lastAcceptAtMs
        val pressure = plan.suspectedWorkerPressure
        if (action == McpSocketMonitor.Action.RESTART || action == McpSocketMonitor.Action.ESCALATE) {
            replaceLocked(worker, journal)
        }
        val escalation = if (action == McpSocketMonitor.Action.ESCALATE) {
            // The coordinator retains STOP-ALL, active-run and budget gates.
            runCatching { worker.requestExternalSelfRestart() }.getOrDefault("failed")
        } else null
        val evidence = plan.snapshot
        socketStatus = buildJsonObject {
            put("atMs", System.currentTimeMillis())
            put("closeWait", waiting?.let { JsonPrimitive(it) } ?: JsonNull)
            put("inFlight", flight)
            put("decision", action.name)
            put("listening", server?.isRunning == true)
            escalation?.let { put("escalation", it) }
            put("sampleGeneration", sampled.generation)
            put("sampleProbeFailures", sampled.consecutiveProbeFailures)
            put("lastAcceptAtMs", JsonPrimitive(accepted))
            put("probe", if (pending) "PENDING" else outcome.name)
            connected?.let { put("connected", it) }
            if (pressure && connected != null) put("classification", "suspected worker pressure")
            put("generation", evidence.generation)
            put("lastProbeSuccessAtMs", JsonPrimitive(evidence.lastProbeSuccessAtMs))
            put("lastProbeSuccessWallMs", JsonPrimitive(evidence.lastProbeSuccessWallMs))
            put("lastOutcomeAtMs", JsonPrimitive(evidence.lastOutcomeAtMs))
            put("lastOutcomeWallMs", JsonPrimitive(evidence.lastOutcomeWallMs))
            put("consecutiveProbeFailures", evidence.consecutiveProbeFailures)
            put("lastRestartAt", JsonPrimitive(evidence.lastRestartAt))
            put("lastRestartReason", JsonPrimitive(evidence.lastRestartReason))
            put("acceptExitReason", JsonPrimitive(evidence.acceptExitReason))
            put("restartCount", evidence.restartCount)
            put("failureWindowStartWallMs", JsonPrimitive(evidence.failureWindowStartWallMs))
            put("lastFailureWallMs", JsonPrimitive(evidence.lastFailureWallMs))
            put("recovering", evidence.recovering)
        }
        journal.append(JSONObject(socketStatus.toString()))
    }

    private fun stopLocked() {
        monitorJob?.cancel()
        monitorJob = null
        outstanding?.close()
        outstanding = null
        plan = McpSocketMonitor()
        socketStatus = JsonObject(emptyMap())
        maintenance?.stop()
        maintenance = null
        server?.stop()
        server = null
        handler = null
        token = null
        if (_state.value != State.Off) Log.i(TAG, "MCP server stopped")
        _state.value = State.Off
    }
}
