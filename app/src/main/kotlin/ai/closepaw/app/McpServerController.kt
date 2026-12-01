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
import android.content.Context
import android.provider.Settings
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    private val adbChannel: AdbShellChannel,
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
        val virtualDisplayReady = probeVirtualDisplayReady(app, adbChannel)
        return { service ->
            ShellyBackgroundRun.precheck(
                accessibilityConnected = AgentService.instance === service,
                onboardingCompleted = onboardingCompleted,
                canDrawOverlays = canDrawOverlays,
                // The external driver never calls ClosePaw's LLM.
                credentialsMissing = false,
                sessionBusy = service.isSessionBusy(),
                virtualDisplayReady = virtualDisplayReady,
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
            virtualDisplayReady = probeVirtualDisplayReady(app, adbChannel),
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
    private var maintenance: McpMaintenance? = null

    @Synchronized
    fun sync(context: Context) {
        val app = context.applicationContext
        runCatching { ai.closepaw.rpc.RpcResidency.sync(app) }
        if (BuildConfig.PULL_SPIKE) syncPullSpike(app)
        val runStore = RunRecoveryStore.get(app)
        val store = McpSettingsStore(app)
        if (!store.isEnabled()) {
            stopLocked()
            return
        }
        if (server?.isRunning == true) return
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
        val backend = AgentServiceMcpBackend(app, channel)
        val brains = brainSessions ?: AgentServiceBrainSessions({ AgentService.instance }, backend, runStore)
            .also { brainSessions = it }
        brains.updateBackend(backend)
        backend.brainStopHandler = brains::stop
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
                )
            },
            selfUpdate = SelfUpdate.mcpHook(app, channel),
            typedOps = McpDeviceOps(app) { line -> Log.i(AUDIT_TAG, line) }::call,
            sessionOps = brains::handle,
            sessionResults = brains,
            sessionStartRefusal = brains::reportRefusedStart,
            recoveryStatus = worker::status,
        )
        val s = McpHttpServer(h, onError = { Log.w(TAG, it) })
        try {
            s.start()
            server = s
            handler = h
            _state.value = State.Running(s.boundPort)
            Log.i(TAG, "MCP server listening on 0.0.0.0:${s.boundPort}")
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

    /**
     * B2-0 measurement spike entry point. The class exists only in
     * `-PpullSpike=true` builds, so it is reached reflectively; in normal
     * builds [BuildConfig.PULL_SPIKE] is compile-time false and this is
     * never called.
     */
    private fun syncPullSpike(app: Context) {
        runCatching {
            val type = Class.forName("ai.closepaw.spike.PullSpikeResidency")
            val instance = type.getField("INSTANCE").get(null)
            type.getMethod("sync", Context::class.java).invoke(instance, app)
        }
    }

    private fun stopLocked() {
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
