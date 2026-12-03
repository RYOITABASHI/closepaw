package ai.closepaw.app

import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.browser.cdp.shizuku.ShizukuUserServiceProvider
import ai.closepaw.browser.cdp.shizuku.UserServiceTransport
import ai.closepaw.browser.cdp.wireless.AdbWirelessManager
import ai.closepaw.mcp.ADB_WIFI_ENABLED
import ai.closepaw.mcp.McpSettingsStore
import ai.closepaw.platform.virtualdisplay.ShizukuClient
import ai.closepaw.platform.virtualdisplay.ShizukuHealGate
import ai.closepaw.platform.virtualdisplay.VirtualDisplayPlatform
import android.content.Context
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import android.content.pm.PackageManager
import android.os.PowerManager
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Background work scoped to the enabled MCP controller. */
internal class McpMaintenance(
    private val app: Context,
    private val channel: AdbShellChannel,
    private val runStore: RunRecoveryStore,
    private val activeRuns: () -> Int = { 0 },
    private val engageRestartLatch: (holdMs: Long) -> Boolean = { true },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastRecovery: Long? = null
    private var lastScan: Long? = null
    private var activeScan: CompletableDeferred<Unit>? = null

    private val shizuku = ShizukuClient()
    private data class ShizukuPingSample(val alive: Boolean, val atMs: Long)

    @Volatile private var lastShizukuPing: ShizukuPingSample? = null
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        lastShizukuPing = ShizukuPingSample(false, SystemClock.elapsedRealtime())
        // Death witness W-3: the app process survives the death, so snapshot now.
        scope.launch { onBinderDeadWitness() }
        checkRecovery()
    }
    /** Set while a live server is known but this process holds no binder (heal v2 H-2). */
    @Volatile private var unreachableIdentity: ShizukuServerIdentity.Present? = null
    private var lastTerminalCheckMs: Long? = null
    private var lastWatchdogAttemptMs: Long? = null
    private var lastWatchdogDegradedMs: Long? = null
    private var lastWatchdogSurfaceMask = 0
    private var lastWatchdogResidentPid: Int? = null

    /** Latest probed layer-2 watchdog residency, surfaced in status(). */
    @Volatile private var watchdogResidency: WatchdogResidency = WatchdogResidency.Unknown
    private val healAuthority = "${app.packageName}.mcpcredential"
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        lastShizukuPing = ShizukuPingSample(true, SystemClock.elapsedRealtime())
        unreachableIdentity = null
        recordHeal("shizuku_binder_reacquired")
        scope.launch {
            appendRingEvent(DeathWitnessPlan.KIND_BINDER_ALIVE, "binder reacquired")
        }
    }
    private val healPrefs by lazy { app.getSharedPreferences(HEAL_PREFS, Context.MODE_PRIVATE) }
    private val witnessStore by lazy { IdentityWitnessStore(app) }
    private val deathWitnessStore by lazy { DeathWitnessStore(app) }

    // Death witness W-3 observers: registered once from start(), removed in stop().
    @Volatile private var deathWitnessRegistered = false
    @Volatile private var lastAdbWifiSetting: String? = null
    @Volatile private var lastAdbEnabledSetting: String? = null
    private var deathSettingsObserver: ContentObserver? = null
    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = recordNetworkEvent(network, wifi = true, available = true)
        override fun onLost(network: Network) = recordNetworkEvent(network, wifi = true, available = false)
    }
    private val cellNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = recordNetworkEvent(network, wifi = false, available = true)
        override fun onLost(network: Network) = recordNetworkEvent(network, wifi = false, available = false)
    }
    private val shizukuAttempts = ArrayDeque<Long>()
    private val adbWifiAttempts = ArrayDeque<Long>()
    private val adbTrustRepairAttempts = ArrayDeque<Long>()
    private val deviceOps = McpDeviceOps(app) { Log.i(TAG, it) }

    /**
     * Trust-repair stack, built lazily: constructing the provider does not
     * bind anything, and the Shizuku user service is only obtained inside an
     * actual repair attempt (the binder provider runs per binder call).
     */
    private val userServiceProvider by lazy { ShizukuUserServiceProvider(app) }
    private val adbTrustRepair by lazy {
        AdbTrustRepair(
            app = app,
            channel = channel,
            wirelessManager = AdbWirelessManager(
                binderProvider = {
                    val transport = userServiceProvider.obtain() as? UserServiceTransport
                        ?: error("UserServiceProvider returned non-UserServiceTransport")
                    transport.binder
                },
            ),
            recordEvent = { detail, evidence -> recordHeal(detail, evidence) },
        )
    }
    // The shell watchdog consults this same lifetime latch through the local provider.
    @Volatile internal var automaticHealingStopped = false
        private set

    fun stopAutomaticHealing(source: ai.closepaw.rpc.RpcStopAllSource? = null) {
        automaticHealingStopped = true
        // A real STOP-ALL firing (not the teardown in stop()) leaves its
        // provenance in the heal record, so the disarm can be traced to the
        // path that raised it from inside the device as well.
        if (source != null) recordHeal("stop_all_raised", "source=${source.wire}")
    }

    private data class Check(
        val atMs: Long,
        val accessibility: String,
        val adb: String,
        val shizuku: String,
        val watchdog: String,
    )
    private data class Heal(val atMs: Long, val detail: String)

    @Volatile private var lastCheck: Check? = null
    @Volatile private var lastHeal: Heal? = null

    fun status() = buildJsonObject {
        val check = lastCheck
        val heal = lastHeal
        val writes = runStore.writeStatus
        put("runStoreWritesFailing", writes.failing)
        put("runStoreLastWriteFailureAtMs", writes.lastFailureAtMs?.let(::JsonPrimitive) ?: JsonNull)
        put("resident", McpRecoveryService.resident)
        put("residentStartFailure", McpRecoveryService.startFailure?.let(::JsonPrimitive) ?: JsonNull)
        put("lastCheckAtMs", check?.atMs?.let(::JsonPrimitive) ?: JsonNull)
        put("accessibility", check?.accessibility ?: "pending")
        put("adb", check?.adb ?: "pending")
        put("shizuku", check?.shizuku ?: "pending")
        put("watchdog", check?.watchdog ?: "pending")
        put(
            "watchdogPid",
            (watchdogResidency as? WatchdogResidency.Resident)?.pid?.let(::JsonPrimitive) ?: JsonNull,
        )
        put("lastHealAtMs", heal?.atMs?.let(::JsonPrimitive) ?: JsonNull)
        put("lastHeal", heal?.detail?.let(::JsonPrimitive) ?: JsonNull)
        put("writeSecureSettingsGranted", app.canWriteSecureSettings())
        put("readLogsGranted", app.checkSelfPermission(android.Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED)
        val batteryExempt = try {
            app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName)
        } catch (e: Exception) {
            Log.w(TAG, "Battery optimization exemption query failed: ${e.javaClass.simpleName}")
            null
        }
        put("batteryOptimizationExempt", batteryExempt?.let(::JsonPrimitive) ?: JsonNull)
        put("shizukuPermissionGranted", shizuku.permissionGrantedOrNull()?.let(::JsonPrimitive) ?: JsonNull)
        put("shizukuAlive", shizuku.isAvailable())
        put("accessibilityBound", AgentService.instance != null)
        put("adbConnected", channel.isConnected())
        put("rpc", rpcStatus())
    }

    /**
     * The RPC channel's own snapshot, exposed in the recovery status
     * (design F6) so the channel's state — including "manager never
     * created" — is readable over this independent MCP leg precisely
     * while the RPC channel itself is down. A missing manager is
     * reported as absent, not as an error; the snapshot's fields are
     * the connection manager's own published values, unmodified.
     */
    private fun rpcStatus() = buildJsonObject {
        val transport = ai.closepaw.rpc.RpcResidency.transport()
        if (transport == null) {
            put("present", false)
            return@buildJsonObject
        }
        val snap = transport.snapshot.value
        put("present", true)
        put("state", snap.state.name)
        put("connectionEpoch", snap.connectionEpoch?.let(::JsonPrimitive) ?: JsonNull)
        put("connected", snap.state == ai.closepaw.rpc.RpcState.ACTIVE)
        put("stopAllActive", snap.stopAllActive)
        put("credentialState", snap.credentialState.name)
        put("lastDisconnectReason", snap.lastDisconnectReason?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun recordHeal(detail: String, evidence: String? = null) {
        val now = System.currentTimeMillis()
        lastHeal = Heal(now, detail)
        Log.i(TAG, "$detail at_ms=$now app_pid=${Process.myPid()}${evidence?.let { " $it" }.orEmpty()}")
    }

    fun stop() {
        stopAutomaticHealing()
        if (active === this) active = null
        try {
            unregisterDeathWitnessObservers()
            shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
            shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        } finally {
            scope.cancel()
        }
    }

    fun start() {
        active = this
        shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
        registerDeathWitnessObservers()
        verifyPendingSelfRestart()
        checkRecovery()
    }

    // ---- Death witness W-3 (bundle B, 2026-12-03): observation only. Every entry
    // point is wrapped so a witness failure can never fail or alter a heal pass. ----

    private fun uptimeS(): Long = SystemClock.elapsedRealtime() / 1_000

    private fun appendRingEvent(kind: String, detail: String) {
        try {
            deathWitnessStore.appendEvents(
                listOf(DeathRingEvent(System.currentTimeMillis(), uptimeS(), kind, detail)),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Death witness ring append failed: ${e.javaClass.simpleName}")
        }
    }

    private fun recordNetworkEvent(network: Network, wifi: Boolean, available: Boolean) {
        val kind = when {
            wifi && available -> DeathWitnessPlan.KIND_WIFI_AVAILABLE
            wifi -> DeathWitnessPlan.KIND_WIFI_LOST
            available -> DeathWitnessPlan.KIND_CELL_AVAILABLE
            else -> DeathWitnessPlan.KIND_CELL_LOST
        }
        var detail = if (wifi) "transport=wifi" else "transport=cellular"
        if (available) {
            try {
                val caps = app.getSystemService(ConnectivityManager::class.java)
                    ?.getNetworkCapabilities(network)
                val ssid = (caps?.transportInfo as? WifiInfo)?.ssid
                    ?.trim('"')?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
                detail += " validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}" +
                    " ssid=${ssid ?: "unavailable"}"
            } catch (e: Exception) {
                Log.w(TAG, "Death witness network detail failed: ${e.javaClass.simpleName}")
            }
        }
        scope.launch { appendRingEvent(kind, detail) }
    }

    /** One-time registration of the ring's event sources (network + settings writes). */
    private fun registerDeathWitnessObservers() {
        if (deathWitnessRegistered) return
        deathWitnessRegistered = true
        try {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            cm?.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                wifiNetworkCallback,
            )
            cm?.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).build(),
                cellNetworkCallback,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Death witness network callback registration failed: ${e.javaClass.simpleName}")
        }
        try {
            lastAdbWifiSetting = Settings.Global.getString(app.contentResolver, ADB_WIFI_ENABLED)
            lastAdbEnabledSetting =
                Settings.Global.getString(app.contentResolver, DeathWitnessPlan.ADB_ENABLED_KEY)
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = onDeathSettingChanged()
            }
            deathSettingsObserver = observer
            app.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(ADB_WIFI_ENABLED), false, observer,
            )
            app.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(DeathWitnessPlan.ADB_ENABLED_KEY), false, observer,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Death witness settings observer registration failed: ${e.javaClass.simpleName}")
        }
    }

    private fun unregisterDeathWitnessObservers() {
        if (!deathWitnessRegistered) return
        deathWitnessRegistered = false
        try {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            cm?.unregisterNetworkCallback(wifiNetworkCallback)
            cm?.unregisterNetworkCallback(cellNetworkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Death witness network callback removal failed: ${e.javaClass.simpleName}")
        }
        try {
            deathSettingsObserver?.let { app.contentResolver.unregisterContentObserver(it) }
            deathSettingsObserver = null
        } catch (e: Exception) {
            Log.w(TAG, "Death witness settings observer removal failed: ${e.javaClass.simpleName}")
        }
    }

    /** Records value transitions of the two trigger settings; the writer is not visible here. */
    private fun onDeathSettingChanged() {
        val wifi = try {
            Settings.Global.getString(app.contentResolver, ADB_WIFI_ENABLED)
        } catch (e: Exception) {
            return
        }
        if (wifi != lastAdbWifiSetting) {
            val from = lastAdbWifiSetting
            lastAdbWifiSetting = wifi
            scope.launch { appendRingEvent(DeathWitnessPlan.KIND_SETTING_ADB_WIFI, "$from->$wifi") }
        }
        val enabled = try {
            Settings.Global.getString(app.contentResolver, DeathWitnessPlan.ADB_ENABLED_KEY)
        } catch (e: Exception) {
            return
        }
        if (enabled != lastAdbEnabledSetting) {
            val from = lastAdbEnabledSetting
            lastAdbEnabledSetting = enabled
            scope.launch { appendRingEvent(DeathWitnessPlan.KIND_SETTING_ADB_ENABLED, "$from->$enabled") }
        }
    }

    private fun currentDeathSettings(): DeathSettings = DeathSettings(
        adbWifiEnabled = try {
            Settings.Global.getString(app.contentResolver, ADB_WIFI_ENABLED)
        } catch (e: Exception) {
            null
        },
        adbEnabled = try {
            Settings.Global.getString(app.contentResolver, DeathWitnessPlan.ADB_ENABLED_KEY)
        } catch (e: Exception) {
            null
        },
    )

    /** Connectivity at this moment; SSID is best-effort and never fails the read. */
    private fun currentWifiState(): DeathWifiState = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        if (caps == null) {
            DeathWifiState(connected = false, transport = null, ssid = null, validated = null)
        } else {
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> null
            }
            val ssid = (caps.transportInfo as? WifiInfo)?.ssid
                ?.trim('"')?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
            DeathWifiState(
                connected = true,
                transport = transport,
                ssid = ssid,
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Death witness wifi state read failed: ${e.javaClass.simpleName}")
        DeathWifiState(connected = false, transport = null, ssid = null, validated = null)
    }

    private fun onBinderDeadWitness() {
        appendRingEvent(DeathWitnessPlan.KIND_BINDER_DEAD, "shizuku binder dead")
        captureDeathSnapshot(DeathTrigger.BINDER_DEAD)
    }

    /**
     * Assembles and persists a death snapshot from the W-2 last-seen record, the
     * settings/wifi read at this moment, and the ring tail. Deduped within
     * [DEATH_SNAPSHOT_DEDUPE_MS] so the binder-dead listener and the recovery-pass
     * fallback cannot double-record one death; a listener capture inside the window
     * upgrades an insurance snapshot of the same death instead of being dropped.
     */
    private fun captureDeathSnapshot(trigger: DeathTrigger) {
        try {
            val now = System.currentTimeMillis()
            val newest = deathWitnessStore.loadSnapshots().lastOrNull()
            when (DeathWitnessPlan.captureAction(newest, now, trigger, DEATH_SNAPSHOT_DEDUPE_MS)) {
                DeathCaptureAction.SKIP -> return
                DeathCaptureAction.UPGRADE_TO_DEATH -> {
                    // The store merges this with the current file (harvest kept); a copy already
                    // staged as insurance loses its stage mark there and is staged again as a death.
                    val upgraded = checkNotNull(newest).copy(trigger = DeathTrigger.BINDER_DEAD, stagedAtMs = null)
                    deathWitnessStore.saveSnapshot(upgraded)
                    Log.i(TAG, "Death witness snapshot upgraded to binder_dead at_ms=${upgraded.detectedAtMs}")
                    return
                }
                DeathCaptureAction.CAPTURE -> Unit
            }
            val snapshot = DeathWitnessPlan.assemble(
                detectedAtMs = now,
                detectedUptimeS = uptimeS(),
                lastSeen = witnessStore.load(),
                settings = currentDeathSettings(),
                wifi = currentWifiState(),
                ring = deathWitnessStore.readEvents(),
                trigger = trigger,
            )
            deathWitnessStore.saveSnapshot(snapshot)
            Log.i(TAG, "Death witness snapshot captured at_ms=$now trigger=${trigger.wire} ring_tail=${snapshot.ringTail.size}")
        } catch (e: Exception) {
            Log.w(TAG, "Death witness snapshot capture failed: ${e.javaClass.simpleName}")
        }
    }

    /** The surface the witness steps use: Shizuku shell preferred, adb channel fallback. */
    private suspend fun preferredShellSurface(): WatchdogSurface? {
        val (shizukuSurface, channelSurface) = try {
            (shizuku.isAvailable() && shizuku.hasPermission()) to channel.isConnected()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Death witness surface evaluation failed: ${e.javaClass.simpleName}")
            false to false
        }
        return HealWatchdogPlan.preferredSurface(shizukuSurface, channelSurface)
    }

    private suspend fun execOnSurface(surface: WatchdogSurface, command: String, timeoutMs: Long): String? = try {
        when (surface) {
            WatchdogSurface.SHIZUKU -> shizuku.executeShellCommandCapturing(
                arrayOf("sh", "-c", command), timeoutMs,
            ).takeIf { it.exitCode == 0 && !it.truncated }?.stdout
            WatchdogSurface.CHANNEL -> channel.exec(command, timeoutMs)
                .takeIf { it.exitCode == 0 && !it.truncated }?.stdout
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Death witness surface exec failed: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Post-recovery harvest (design §3.3): on the first pass with a live surface,
     * complete each pending snapshot and stage a copy where the VM can collect it.
     * Also the insurance snapshot trigger: a dead binder with no snapshot inside the
     * ring window (DeathRecipient missed) captures one here.
     */
    private suspend fun harvestDeathSnapshots(): String {
        if (!pingShizukuBinder()) {
            val newest = deathWitnessStore.loadSnapshots().lastOrNull()
            if (newest == null ||
                System.currentTimeMillis() - newest.detectedAtMs >= DeathWitnessPlan.RING_TAIL_WINDOW_MS
            ) {
                captureDeathSnapshot(DeathTrigger.INSURANCE)
            }
        }
        val pending = deathWitnessStore.pendingSnapshots()
        val unstaged = deathWitnessStore.loadSnapshots().filter(DeathWitnessPlan::awaitingStage)
        if (pending.isEmpty() && unstaged.isEmpty()) return "none"
        val surface = preferredShellSurface() ?: return "no_surface"
        // A harvested snapshot whose stage-out failed is retried: until it is staged the VM
        // cannot collect it, and retention keeps protecting it if it is a death.
        var restaged = 0
        for (snapshot in unstaged) {
            if (stageDeathSnapshot(surface, snapshot)) restaged++
        }
        var completed = 0
        for (snapshot in pending) {
            val output = execOnSurface(
                surface,
                DeathWitnessPlan.buildHarvestCommand(snapshot.detectedAtMs),
                DEATH_HARVEST_TIMEOUT_MS,
            )
            val harvest = output?.let {
                DeathWitnessPlan.parseHarvest(it, snapshot.detectedAtMs, System.currentTimeMillis())
            } ?: continue
            val done = DeathWitnessPlan.completeHarvest(snapshot, harvest)
            deathWitnessStore.saveSnapshot(done)
            stageDeathSnapshot(surface, done)
            completed++
            Log.i(TAG, "Death witness harvest complete snapshot_at_ms=${snapshot.detectedAtMs}")
        }
        return "harvested=$completed/${pending.size} restaged=$restaged/${unstaged.size}"
    }

    /**
     * Stages a completed snapshot under [DeathWitnessPlan.STAGE_DIR]. The shell surface
     * runs as a different uid and cannot read app-private files, so the snapshot JSON
     * travels inside the command, base64-encoded (see [DeathWitnessPlan.buildStageCommand]).
     */
    private suspend fun stageDeathSnapshot(surface: WatchdogSurface, snapshot: DeathSnapshot): Boolean = try {
        val base64 = java.util.Base64.getEncoder().encodeToString(
            DeathWitnessPlan.encodeSnapshot(snapshot).toByteArray(Charsets.UTF_8),
        )
        val staged = execOnSurface(
            surface,
            DeathWitnessPlan.buildStageCommand(base64, snapshot.detectedAtMs),
            DEATH_STAGE_TIMEOUT_MS,
        ) != null
        // Recorded only on success: an unstaged death stays protected and is retried.
        if (staged) deathWitnessStore.saveSnapshot(snapshot.copy(stagedAtMs = System.currentTimeMillis()))
        staged
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Death witness stage-out failed: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Heal layer 2: the shell-uid watchdog asks whether it may run the restart sequence itself.
     * Same gates and shared history as H-3; on `go` the history, pending marker and start latch
     * are written here, so the next process reports the outcome exactly as for H-3.
     * Called on a binder thread (credential provider); must not block on the adb channel.
     */
    @Synchronized
    fun requestExternalSelfRestart(): String {
        if (automaticHealingStopped) return "stopped"
        val now = System.currentTimeMillis()
        val history = SelfRestartPlan.parseHistory(healPrefs.getString(PREF_SELF_RESTART_HISTORY, null))
        val decision = ExternalSelfRestartPlan.decide(
            binderAlive = pingShizukuBinder(),
            healInFlight = ShizukuHealGate.healInFlight,
            activeRuns = activeRuns(),
            vdBusy = vdBusy(),
            nowWallMs = now,
            historyWallMs = history,
        )
        if (decision == ExternalSelfRestartPlan.NOT_NEEDED) return decision
        if (decision != ExternalSelfRestartPlan.GO) {
            recordHeal("self_restart_external_skipped_$decision")
            return decision
        }
        if (!engageRestartLatch(SELF_RESTART_HOLD_MS)) {
            recordHeal("self_restart_external_skipped_${SelfRestartDecision.SKIP_ACTIVE_RUNS.code}")
            return SelfRestartDecision.SKIP_ACTIVE_RUNS.code
        }
        val persisted = healPrefs.edit()
            .putString(PREF_SELF_RESTART_HISTORY, SelfRestartPlan.appendHistory(history, now))
            .putLong(PREF_SELF_RESTART_PENDING_AT, now)
            .commit()
        if (!persisted) {
            // Without a persisted history entry the interval/budget could not hold after the restart.
            SelfRestartLatch.release()
            recordHeal("self_restart_external_skipped_persist_failed")
            return "persist_failed"
        }
        recordHeal("self_restart_external_go")
        return decision
    }

    /**
     * Keeps the layer-2 watchdog resident, evaluated on every recovery pass. Probes and
     * deployments prefer the Shizuku shell surface — usable whenever the server is up —
     * and fall back to the adb channel, so residency no longer depends on the channel
     * the watchdog exists to outlive (drill 2026-12-01: channel down + watchdog not
     * resident left no start surface at all). Returns the residency name for status().
     */
    private suspend fun ensureWatchdog(): String {
        val now = SystemClock.elapsedRealtime()
        val (shizukuSurface, channelSurface) = try {
            (shizuku.isAvailable() && shizuku.hasPermission()) to channel.isConnected()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog surface evaluation failed: ${e.javaClass.simpleName}")
            false to false
        }
        val mask = (if (shizukuSurface) SURFACE_SHIZUKU else 0) or
            (if (channelSurface) SURFACE_CHANNEL else 0)
        if ((mask and lastWatchdogSurfaceMask.inv()) != 0) {
            // A surface (re)appeared: deployment gets a fresh, unthrottled opportunity,
            // mirroring the reconnect rule the channel-only ensure used.
            lastWatchdogAttemptMs = null
        }
        lastWatchdogSurfaceMask = mask
        val surface = HealWatchdogPlan.preferredSurface(shizukuSurface, channelSurface)
        val residency = if (surface == null) WatchdogResidency.Unknown else probeWatchdog(surface)
        watchdogResidency = residency
        val attemptThrottled =
            lastWatchdogAttemptMs?.let { now - it < McpRecoveryService.CHECK_INTERVAL_MS } == true
        val degradedThrottled =
            lastWatchdogDegradedMs?.let { now - it < HealWatchdogPlan.DEGRADED_RECORD_INTERVAL_MS } == true
        when (HealWatchdogPlan.ensureAction(residency, surface != null, attemptThrottled, degradedThrottled)) {
            WatchdogEnsureAction.NONE -> {
                if (residency is WatchdogResidency.Resident && residency.pid != lastWatchdogResidentPid) {
                    lastWatchdogResidentPid = residency.pid
                    recordHeal("heal_watchdog_running", "watchdog_pid=${residency.pid}")
                }
            }
            WatchdogEnsureAction.DEPLOY -> deployWatchdog(checkNotNull(surface), now)
            WatchdogEnsureAction.DEGRADED_ABSENT -> {
                lastWatchdogDegradedMs = now
                recordHeal("heal_watchdog_absent", "surface=none")
            }
            WatchdogEnsureAction.DEGRADED_UNCONFIRMED -> {
                lastWatchdogDegradedMs = now
                recordHeal("heal_watchdog_unconfirmed", "surface=none")
            }
        }
        return watchdogResidency.wireName
    }

    /** Probes watchdog residency over [surface]; any failure reads as [WatchdogResidency.Unknown]. */
    private suspend fun probeWatchdog(surface: WatchdogSurface): WatchdogResidency {
        val command = HealWatchdogPlan.probeCommand()
        return try {
            val output = when (surface) {
                WatchdogSurface.SHIZUKU -> shizuku.executeShellCommandCapturing(
                    arrayOf("sh", "-c", command), WATCHDOG_PROBE_TIMEOUT_MS,
                ).takeIf { it.exitCode == 0 && !it.truncated }?.stdout
                WatchdogSurface.CHANNEL -> channel.exec(command, WATCHDOG_PROBE_TIMEOUT_MS)
                    .takeIf { it.exitCode == 0 && !it.truncated }?.stdout
            }
            output?.let { HealWatchdogPlan.parseProbe(it) } ?: WatchdogResidency.Unknown
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog probe failed: ${e.javaClass.simpleName}")
            WatchdogResidency.Unknown
        }
    }

    /** Runs the idempotent watchdog launch over [surface] and records the outcome. */
    private suspend fun deployWatchdog(surface: WatchdogSurface, now: Long) {
        lastWatchdogAttemptMs = now
        val script = HealWatchdogPlan.script(
            SelfRestartPlan.restartScript(
                app.packageName,
                AccessibilityServiceSetting.AGENT,
                aliases = listOf(AccessibilityServiceSetting.AGENT_SHORT),
            ),
            healAuthority,
        )
        val command = HealWatchdogPlan.launchCommand(script)
        val output = try {
            when (surface) {
                WatchdogSurface.SHIZUKU -> shizuku.executeShellCommandCapturing(
                    arrayOf("sh", "-c", command), WATCHDOG_LAUNCH_TIMEOUT_MS,
                ).takeIf { it.exitCode == 0 && !it.truncated }?.stdout
                WatchdogSurface.CHANNEL -> channel.exec(command, WATCHDOG_LAUNCH_TIMEOUT_MS)
                    .takeIf { it.exitCode == 0 && !it.truncated }?.stdout
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog launch failed: ${e.javaClass.simpleName}")
            null
        }
        val watchdog = output?.let { HealWatchdogPlan.parseLaunch(it) }
        if (watchdog == null) {
            Log.w(TAG, "heal_watchdog_launch_unclear surface=$surface")
            lastWatchdogDegradedMs = now
            recordHeal("heal_watchdog_absent", "surface=${surface.name.lowercase()} deploy=unclear")
            return
        }
        val (started, pid) = watchdog
        watchdogResidency = WatchdogResidency.Resident(pid)
        lastWatchdogResidentPid = pid
        recordHeal(if (started) "heal_watchdog_started" else "heal_watchdog_running", "watchdog_pid=$pid")
    }

    /**
     * Death-evidence witness (bundle W-2, 2026-12-01): once per recovery pass, probe the
     * server / watchdog / adbd identities over the same surfaces the pass already uses
     * (Shizuku shell preferred, adb channel fallback — the [HealWatchdogPlan] order) and
     * fold them into the durable last-seen record, logging every transition. Pure
     * observation: the result feeds no heal decision, and a pass with no surface records
     * nothing but [WitnessObservation.UNOBSERVED], which by construction cannot
     * overwrite a stored identity.
     */
    private suspend fun witnessIdentities(): String {
        val (shizukuSurface, channelSurface) = try {
            (shizuku.isAvailable() && shizuku.hasPermission()) to channel.isConnected()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Witness surface evaluation failed: ${e.javaClass.simpleName}")
            false to false
        }
        val surface = HealWatchdogPlan.preferredSurface(shizukuSurface, channelSurface)
        val observation = if (surface == null) {
            WitnessObservation.UNOBSERVED
        } else {
            val output = try {
                when (surface) {
                    WatchdogSurface.SHIZUKU -> shizuku.executeShellCommandCapturing(
                        arrayOf("sh", "-c", IdentityWitnessPlan.PROBE_COMMAND), WITNESS_PROBE_TIMEOUT_MS,
                    ).takeIf { it.exitCode == 0 && !it.truncated }?.stdout
                    WatchdogSurface.CHANNEL -> channel.exec(IdentityWitnessPlan.PROBE_COMMAND, WITNESS_PROBE_TIMEOUT_MS)
                        .takeIf { it.exitCode == 0 && !it.truncated }?.stdout
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Witness probe failed: ${e.javaClass.simpleName}")
                null
            }
            output?.let { IdentityWitnessPlan.parseProbe(it) } ?: WitnessObservation.UNOBSERVED
        }
        val now = System.currentTimeMillis()
        val stored = witnessStore.load()
        val (merged, transitions) = IdentityWitnessPlan.merge(stored, observation, now)
        if (transitions.isNotEmpty()) {
            witnessStore.appendTransitions(transitions.map { IdentityWitnessPlan.transitionLine(it, now) })
            for (transition in transitions) {
                Log.i(TAG, "Identity witness transition field=${transition.field}")
            }
            // W-3 ring linkage: reference the W-2 transition by time instead of
            // duplicating the identity in the ring (design §3.1).
            deathWitnessStore.appendEvents(transitions.map { transition ->
                DeathRingEvent(
                    atMs = now,
                    uptimeS = uptimeS(),
                    kind = when (transition.field) {
                        IdentityWitnessPlan.FIELD_SERVER -> DeathWitnessPlan.KIND_SERVER_IDENTITY
                        IdentityWitnessPlan.FIELD_WATCHDOG -> DeathWitnessPlan.KIND_WATCHDOG_IDENTITY
                        else -> DeathWitnessPlan.KIND_ADBD_IDENTITY
                    },
                    detail = "w2_transition field=${transition.field} atMs=$now",
                )
            })
        }
        if (merged != stored) witnessStore.save(merged)
        return if (observation.anyObserved) "recorded" else "unobserved"
    }

    /** Reports whether a self restart dispatched by the previous process brought the binder back. */
    private fun verifyPendingSelfRestart() {
        val pendingAt = healPrefs.getLong(PREF_SELF_RESTART_PENDING_AT, 0L)
        if (pendingAt == 0L) return
        healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).apply()
        if (System.currentTimeMillis() - pendingAt !in 0..SELF_RESTART_VERIFY_WINDOW_MS) return
        scope.launch {
            val recovered = awaitShizukuBinder(SELF_RESTART_BINDER_WAIT_MS, pollMs = 500L)
            recordHeal(if (recovered) "self_restart_recovered" else "self_restart_unrecovered")
        }
    }

    fun checkRecovery() {
        scope.launch {
            if (!recoveryCheck.tryLock()) return@launch
            try {
                val accessibility = checkStep("accessibility") {
                    checkAccessibility()
                    if (AgentService.instance != null && accessibilitySettingOn(app)) "ready" else "unavailable"
                }
                val adb = checkStep("adb") {
                    when {
                        channel.isConnected() -> "connected"
                        !channel.paired -> "unpaired"
                        else -> {
                            val enabling = healAdbWifi()
                            ensureRecentScan()
                            when {
                                channel.connectKnownPorts() -> {
                                    recordHeal("adb_reconnected")
                                    "connected"
                                }
                                // Known ports refuse us: if adbd has forgotten the
                                // channel key, only re-pairing restores the channel.
                                maybeRepairAdbTrust() -> "connected"
                                enabling -> "wireless_debugging_enabling"
                                else -> "unavailable"
                            }
                        }
                    }
                }
                val watchdog = checkStep("watchdog") { ensureWatchdog() }
                val shizukuState = checkStep("shizuku") {
                    healShizuku()
                    when {
                        !pingShizukuBinder() -> "unavailable"
                        !shizuku.hasPermission() -> "permission_missing"
                        else -> "ready"
                    }
                }
                lastCheck = Check(System.currentTimeMillis(), accessibility, adb, shizukuState, watchdog)
                Log.i(TAG, "Recovery check accessibility=$accessibility adb=$adb shizuku=$shizukuState")
                // Death-evidence witness (W-2): observation only, after the heal steps,
                // and through checkStep so it can never fail or alter the pass.
                checkStep("witness") { witnessIdentities() }
                // Death witness (W-3): fallback snapshot trigger + post-recovery harvest,
                // likewise observation only and isolated by checkStep.
                checkStep("deathHarvest") { harvestDeathSnapshots() }
            } finally {
                recoveryCheck.unlock()
            }
        }
    }

    private suspend fun checkStep(name: String, block: suspend () -> String): String = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Recovery check failed: $name", e)
        "error:${e.javaClass.simpleName}"
    }

    // Invoked under recoveryCheck, which serializes the attempt history with other checks.
    private fun healAdbWifi(): Boolean {
        if (automaticHealingStopped || !app.canWriteSecureSettings() || !ShizukuHealGate.tryClaimHeal()) return false
        try {
            val now = SystemClock.elapsedRealtime()
            if (!AdbWifiHealPlan.shouldEnable(
                    setting = Settings.Global.getString(app.contentResolver, ADB_WIFI_ENABLED),
                    paired = channel.paired,
                    connected = channel.isConnected(),
                    canWrite = app.canWriteSecureSettings(),
                    safeToHeal = activeRuns() == 0 && !vdBusy() &&
                        !SelfRestartLatch.isEngaged(now) && McpSettingsStore(app).isEnabled() && !automaticHealingStopped,
                    attemptsInLastHour = attemptsInLastHour(adbWifiAttempts, now),
                    msSinceLastAttempt = adbWifiAttempts.lastOrNull()?.let { now - it },
                )) return false
            if (adbWifiAttempts.size == AdbWifiHealPlan.MAX_ATTEMPTS_PER_HOUR) adbWifiAttempts.removeFirst()
            adbWifiAttempts.addLast(now)
            recordHeal("adb_wifi_enable_attempt")
            if (automaticHealingStopped) return false
            try {
                deviceOps.enableWirelessDebugging()
            } catch (e: Exception) {
                recordHeal("adb_wifi_enable_failed")
                Log.w(TAG, "Wireless debugging recovery failed: ${e.javaClass.simpleName}")
                return false
            }
            recordHeal("adb_wifi_enable_written")
            return true
        } finally {
            ShizukuHealGate.releaseHeal()
        }
    }

    /**
     * Attempts the local-ADB trust repair (re-pairing the channel identity)
     * under the same discipline as the other heals: serialized by the heal
     * gate, bounded by [AdbTrustRepairPlan]'s budget, and only while the pass
     * is safe to heal. Returns true when the channel ends up connected.
     * Shizuku readiness is required up front: the pairing service and the
     * authoritative trust check both ride its binder. If Shizuku is down the
     * repair simply waits for a later pass — the Shizuku heal later in this
     * same pass may restore it — and no budget is consumed.
     */
    private suspend fun maybeRepairAdbTrust(): Boolean {
        if (automaticHealingStopped || !ShizukuHealGate.tryClaimHeal()) return false
        try {
            val now = SystemClock.elapsedRealtime()
            if (!AdbTrustRepairPlan.shouldAttempt(
                    paired = channel.paired,
                    connected = channel.isConnected(),
                    userUnlocked = app.getSystemService(UserManager::class.java)?.isUserUnlocked == true,
                    shizukuReady = pingShizukuBinder() && shizuku.hasPermission(),
                    safeToHeal = activeRuns() == 0 && !vdBusy() &&
                        !SelfRestartLatch.isEngaged(now) && McpSettingsStore(app).isEnabled() && !automaticHealingStopped,
                    stopped = automaticHealingStopped,
                    attemptsInLastHour = attemptsInLastHour(adbTrustRepairAttempts, now),
                    msSinceLastAttempt = adbTrustRepairAttempts.lastOrNull()?.let { now - it },
                )) return false
            if (adbTrustRepairAttempts.size == AdbTrustRepairPlan.MAX_ATTEMPTS_PER_HOUR) {
                adbTrustRepairAttempts.removeFirst()
            }
            adbTrustRepairAttempts.addLast(now)
            return adbTrustRepair.run()
        } finally {
            ShizukuHealGate.releaseHeal()
        }
    }

    private suspend fun healShizuku() {
        if (!ShizukuHealGate.tryClaimHeal()) return
        try {
            healShizukuClaimed()
        } finally {
            ShizukuHealGate.releaseHeal()
        }
    }

    private suspend fun healShizukuClaimed() {
        if (awaitShizukuBinder(CONFIRM_DOWN_MS, pollMs = 100L)) return
        val now = SystemClock.elapsedRealtime()
        if (!ShizukuHealPlan.terminalRecheckDue(
                terminalRecorded = healPrefs.contains(PREF_TERMINAL_INSTALL_KEY),
                nowMs = now,
                lastTerminalCheckMs = lastTerminalCheckMs,
            )) return
        val plan = ShizukuHealPlan.decide(
            binderAlive = false,
            vdSessionActive = vdBusy(),
            channelPaired = channel.paired,
            attemptsInLastHour = attemptsInLastHour(shizukuAttempts, now),
            msSinceLastAttempt = shizukuAttempts.lastOrNull()?.let { now - it },
            stopped = automaticHealingStopped,
        )
        if (plan == ShizukuHealPlan.NO_OP) return

        if (!channel.isConnected()) {
            if (channel.paired) ensureRecentScan()
            if (!channel.paired || !channel.connectKnownPorts()) {
                recordHeal("shizuku_adb_unavailable")
                return
            }
            checkStep("watchdog") { ensureWatchdog() }
        }

        if (automaticHealingStopped || vdBusy() || pingShizukuBinder()) return
        // The check mutex guards the history. Only the most recent four claims can affect the gate.
        if (shizukuAttempts.size == ShizukuHealPlan.MAX_ATTEMPTS_PER_HOUR) shizukuAttempts.removeFirst()
        shizukuAttempts.addLast(SystemClock.elapsedRealtime())
        recordHeal("shizuku_attempt")
        var identity: ShizukuServerIdentity? = null
        var routeProbe: ShizukuRouteProbe? = null
        val disposition = try {
            val probe = channel.exec(ShizukuHealPlan.IDENTITY_PROBE_COMMAND, IDENTITY_TIMEOUT_MS)
            identity = if (probe.exitCode == 0 && !probe.truncated) {
                ShizukuHealPlan.parseServerIdentity(probe.stdout)
            } else null
            if (identity == ShizukuServerIdentity.Absent) {
                val result = channel.exec(ShizukuHealPlan.START_ROUTE_PROBE_COMMAND, ROUTE_PROBE_TIMEOUT_MS)
                routeProbe = if (result.exitCode == 0 && !result.truncated) {
                    ShizukuHealPlan.parseStartRoute(result.stdout)
                } else null
            }
            ShizukuHealPlan.disposition(identity, routeProbe?.let { it != ShizukuRouteProbe.Missing })
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ShizukuHealDisposition.PROBE_UNKNOWN
        }
        val available = routeProbe as? ShizukuRouteProbe.Available
        when (disposition) {
            ShizukuHealDisposition.START_SERVER ->
                Log.i(TAG, "Shizuku heal disposition: start_server route=extracted_libs")
            ShizukuHealDisposition.ALIVE_BUT_UNREACHABLE -> {
                (identity as? ShizukuServerIdentity.Present)?.let { onAliveButUnreachable(it) }
                return
            }
            ShizukuHealDisposition.START_ROUTE_MISSING -> {
                recordHeal("shizuku_start_route_missing")
                return
            }
            ShizukuHealDisposition.PROBE_UNKNOWN -> {
                recordHeal("shizuku_probe_unknown")
                return
            }
        }
        if (available == null) {
            recordHeal("shizuku_probe_unknown")
            return
        }
        val terminalKey = healPrefs.getString(PREF_TERMINAL_INSTALL_KEY, null)
        if (ShizukuHealPlan.startBlockedByTerminal(terminalKey, available.installKey)) {
            // No start happened: give the attempt back and space re-probes separately.
            shizukuAttempts.removeLastOrNull()
            lastTerminalCheckMs = SystemClock.elapsedRealtime()
            recordHeal("shizuku_start_terminal_skip")
            return
        }
        lastTerminalCheckMs = null
        if (automaticHealingStopped || pingShizukuBinder()) return
        val result = channel.execGuarded(
            ShizukuHealPlan.buildHealCommand(healAuthority),
            START_TIMEOUT_MS,
        ) {
            val sample = lastShizukuPing
            !automaticHealingStopped && ShizukuHealPlan.shouldDispatch(
                cachedBinderAlive = sample?.alive ?: true,
                pingAgeMs = sample?.let { SystemClock.elapsedRealtime() - it.atMs } ?: Long.MAX_VALUE,
                maxPingAgeMs = ShizukuHealPlan.MAX_PING_AGE_MS,
                vdSessionActive = vdBusy(),
            )
        }
        if (result == null) {
            recordHeal("shizuku_dispatch_aborted")
            return
        }
        val started = when (val outcome = ShizukuHealPlan.parseStartOutcome(result.stdout)) {
            ShizukuStartOutcome.IdentityAborted -> {
                recordHeal("shizuku_probe_aborted")
                return
            }
            ShizukuStartOutcome.RouteGone -> {
                recordHeal("shizuku_start_route_missing")
                return
            }
            is ShizukuStartOutcome.TerminalLinkError -> {
                outcome.installKey?.let { healPrefs.edit().putString(PREF_TERMINAL_INSTALL_KEY, it).apply() }
                recordHeal("shizuku_start_terminal_link_error")
                return
            }
            ShizukuStartOutcome.StartDenied -> {
                recordHeal("shizuku_start_denied")
                return
            }
            ShizukuStartOutcome.Died -> {
                recordHeal("shizuku_start_died")
                return
            }
            ShizukuStartOutcome.Unparsed -> {
                recordHeal("shizuku_start_failed_${result.exitCode}")
                return
            }
            is ShizukuStartOutcome.Started -> outcome
        }
        val serverEvidence = "server_pid=${started.pid}"
        recordHeal("shizuku_started_extracted_libs", serverEvidence)
        if (terminalKey != null) healPrefs.edit().remove(PREF_TERMINAL_INSTALL_KEY).apply()

        if (!awaitShizukuBinder(STARTUP_POLL_TIMEOUT_MS, pollMs = 250L)) {
            // The server only hands its binder to apps started after it, so a running ClosePaw
            // usually needs the restart sequence to receive it (R14 drill C).
            recordHeal("shizuku_started_binder_not_delivered", serverEvidence)
            trySelfRestart()
            return
        }
        if (!shizuku.hasPermission()) {
            recordHeal("shizuku_permission_missing")
            return
        }
        recordHeal("shizuku_recovered", serverEvidence)
        unreachableIdentity = null
        shizukuAttempts.clear()
    }

    /**
     * H-2: wait for the binder to be (re)delivered in-process. Escalate to H-3 only when the same
     * server instance is still unreachable on the next heal attempt, so a server that is starting
     * up is never raced.
     */
    private suspend fun onAliveButUnreachable(identity: ShizukuServerIdentity.Present) {
        recordHeal("shizuku_alive_but_unreachable", "server_pid=${identity.pid}")
        val previous = unreachableIdentity
        unreachableIdentity = identity
        if (previous == identity) trySelfRestart()
    }

    /** H-3: the detached force-stop + accessibility rebind sequence, under strict gates. */
    private suspend fun trySelfRestart() {
        // Same monitor as requestExternalSelfRestart: the shared history is read, judged and
        // written atomically, so H-3 and the layer-2 watchdog never both claim a restart.
        val claimed = synchronized(this) {
            if (automaticHealingStopped) return@synchronized false
            val now = System.currentTimeMillis()
            val history = SelfRestartPlan.parseHistory(healPrefs.getString(PREF_SELF_RESTART_HISTORY, null))
            val decision = SelfRestartPlan.decide(
                activeRuns = activeRuns(),
                vdBusy = vdBusy(),
                adbConnected = channel.isConnected(),
                nowWallMs = now,
                historyWallMs = history,
            )
            if (decision != SelfRestartDecision.DISPATCH) {
                recordHeal("self_restart_skipped_${decision.code}")
                return@synchronized false
            }
            // Atomically re-confirm idleness and refuse new session starts until this process dies.
            if (!engageRestartLatch(SELF_RESTART_HOLD_MS)) {
                recordHeal("self_restart_skipped_${SelfRestartDecision.SKIP_ACTIVE_RUNS.code}")
                return@synchronized false
            }
            // Persist before dispatch: this process will not survive a successful restart.
            healPrefs.edit()
                .putString(PREF_SELF_RESTART_HISTORY, SelfRestartPlan.appendHistory(history, now))
                .putLong(PREF_SELF_RESTART_PENDING_AT, now)
                .commit()
            true
        }
        if (!claimed) return
        recordHeal("self_restart_dispatching")
        val result = try {
            channel.execGuarded(
                SelfRestartPlan.buildCommand(
                    app.packageName,
                    AccessibilityServiceSetting.AGENT,
                    aliases = listOf(AccessibilityServiceSetting.AGENT_SHORT),
                ),
                SELF_RESTART_DISPATCH_TIMEOUT_MS,
            ) { !automaticHealingStopped && activeRuns() == 0 && !vdBusy() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Self restart dispatch failed: ${e.javaClass.simpleName}")
            null
        }
        if (result?.stdout?.contains(SelfRestartPlan.DISPATCHED_MARKER) == true) {
            recordHeal("self_restart_dispatched")
            // Keep holding the heal gate (VD starts are deferred) and the start latch until the
            // detached sequence stops this process. Reaching the end means it did not.
            delay(SELF_RESTART_HOLD_MS)
            healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).apply()
            recordHeal("self_restart_not_executed")
        } else {
            healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).apply()
            recordHeal(if (result == null) "self_restart_aborted" else "self_restart_dispatch_failed")
        }
        SelfRestartLatch.release()
    }

    internal val rpcAdbChannel: AdbShellChannel get() = channel

    internal fun rpcRecoverySafe(): Boolean? {
        if (active !== this) return null
        return activeRuns() == 0 && !vdBusy() &&
            AgentService.instance?.isSessionBusy() != true &&
            !SelfRestartLatch.isEngaged(SystemClock.elapsedRealtime())
    }

    internal fun rpcVirtualDisplayActive(): Boolean = isVirtualDisplaySessionActive()

    internal suspend fun <T> withRpcRecoveryWrite(block: suspend () -> T): T =
        recoveryCheck.withLock { block() }

    private fun vdBusy(): Boolean = isVirtualDisplaySessionActive() || ShizukuHealGate.vdActivationInFlight

    private fun isVirtualDisplaySessionActive(): Boolean =
        (AgentService.instance?.isVirtualDisplaySessionActive() ?: false) ||
            VirtualDisplayPlatform.anySessionActive()

    private fun pingShizukuBinder(): Boolean {
        val alive = shizuku.isAvailable()
        lastShizukuPing = ShizukuPingSample(alive, SystemClock.elapsedRealtime())
        return alive
    }

    private suspend fun awaitShizukuBinder(timeoutMs: Long, pollMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!pingShizukuBinder()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            delay(minOf(remaining, pollMs))
        }
        return true
    }

    private suspend fun checkAccessibility() {
        if (accessibilitySettingOn(app) && AgentService.instance != null) return
        if (!claimRecovery()) return
        val direct = app.canWriteSecureSettings()
        if (!direct && !channel.isConnected()) {
            if (channel.paired) ensureRecentScan()
            if (!channel.paired || !channel.connectKnownPorts()) {
                recordHeal("accessibility_skipped_no_permission_or_adb")
                return
            }
        }
        val route = if (direct) "content_resolver" else "adb"
        recordHeal("accessibility_attempt_$route")
        try {
            recoverAccessibility(direct)
            recordHeal(
                if (AgentService.instance != null && accessibilitySettingOn(app)) "accessibility_recovered_$route"
                else "accessibility_unbound_$route",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordHeal("accessibility_failed_$route")
            throw e
        }
    }

    private suspend fun recoverAccessibility(direct: Boolean) {
        val current = readServices(direct)
        when (AccessibilityRecoveryPlan.decide(
            AccessibilityServiceSetting.containsAgent(current),
            AgentService.instance != null,
        )) {
            AccessibilityRecoveryPlan.NO_OP -> return
            AccessibilityRecoveryPlan.APPEND -> if (!updateServices(direct, agentExpected = true)) return
            AccessibilityRecoveryPlan.TOGGLE_REBIND -> {
                // Finish the bounded re-add even if the listener stops after the removal write.
                val toggled = withContext(NonCancellable) {
                    val removed = updateServices(direct, agentExpected = false)
                    // Give the settings observer time to reconcile the disabled component.
                    if (removed) delay(500)
                    val restored = updateServices(direct, agentExpected = true)
                    if (!restored) {
                        val present = try {
                            AccessibilityServiceSetting.containsAgent(readServices(direct))
                        } catch (_: Exception) {
                            null
                        }
                        val state = when (present) {
                            false -> "component is currently REMOVED"
                            true -> "component is present but re-add was not verified"
                            null -> "component may still be REMOVED (setting unreadable)"
                        }
                        Log.e(TAG, "Accessibility recovery aborted: $state")
                    }
                    removed && restored
                }
                if (!toggled) return
            }
        }
        val enabled = if (direct) {
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
        } else {
            channel.exec("settings put secure accessibility_enabled 1", SETTINGS_TIMEOUT_MS).exitCode == 0
        }
        if (!enabled) throw IOException("Cannot enable accessibility")
        for (poll in 1..20) {
            if (AgentService.instance != null) break
            delay(500)
        }
        if (AgentService.instance != null) {
            Log.i(TAG, "Accessibility recovered/bound")
        } else {
            Log.w(TAG, "Accessibility settings written but still unbound")
        }
    }

    private suspend fun readServices(direct: Boolean): String? {
        if (direct) {
            return Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }
        val result = channel.exec(READ_SERVICES, SETTINGS_TIMEOUT_MS)
        if (result.exitCode != 0 || result.truncated || !result.stdout.endsWith('\n')) {
            throw IOException("Cannot read enabled services")
        }
        return result.stdout.removeSuffix("\n")
    }

    private suspend fun updateServices(direct: Boolean, agentExpected: Boolean): Boolean {
        val operation = if (agentExpected) "add" else "remove"
        repeat(3) { attempt ->
            try {
                val current = readServices(direct)
                val before = AccessibilityServiceSetting.entries(current)
                val merged = if (agentExpected) AccessibilityServiceSetting.withAgent(current)
                    else AccessibilityServiceSetting.withoutAgent(current.orEmpty())
                if (!AccessibilityServiceSetting.verifyUpdate(before, merged, merged, agentExpected)) {
                    Log.e(TAG, "Enabled-services $operation aborted: cannot preserve existing entries")
                    return false
                }
                if (writeServices(direct, current, merged) && AccessibilityServiceSetting.verifyUpdate(
                    before,
                    merged,
                    readServices(direct),
                    agentExpected,
                )) return true
                Log.w(TAG, "Enabled-services $operation attempt ${attempt + 1} failed guard or read-back")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Enabled-services $operation attempt ${attempt + 1} failed: ${e.javaClass.simpleName}")
            }
            if (attempt < 2) delay(200)
        }
        Log.e(TAG, "Enabled-services $operation aborted after three attempts")
        return false
    }

    private suspend fun writeServices(direct: Boolean, expected: String?, value: String): Boolean {
        // Android Settings has no compare-and-set. Re-read immediately before the put.
        if (direct) {
            return readServices(direct = true) == expected &&
                Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value)
        }
        // Preserve trailing newlines in the shell's comparison by adding a sentinel.
        val command = "current=\$($READ_SERVICES && printf .) || exit 1; " +
            "[ \"\$current\" = ${shellQuote(checkNotNull(expected) + "\n.")} ] || exit 2; " +
            "settings put secure enabled_accessibility_services ${shellQuote(value)}"
        return channel.exec(command, SETTINGS_TIMEOUT_MS).exitCode == 0
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun ensureRecentScan() {
        val (scan, claimed) = synchronized(this) {
            when (MaintenanceScanGate.decide(SystemClock.elapsedRealtime(), lastScan, activeScan != null)) {
                MaintenanceScanGate.SKIP -> return
                MaintenanceScanGate.JOIN -> checkNotNull(activeScan) to false
                MaintenanceScanGate.CLAIM -> CompletableDeferred<Unit>().also { activeScan = it } to true
            }
        }
        if (!claimed) {
            scan.await()
            return
        }
        try {
            if (!channel.rediscover()) Log.w(TAG, "ADB rediscovery found no usable port or promotion failed")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ADB rediscovery failed: ${e.javaClass.simpleName}")
        } finally {
            synchronized(this) {
                lastScan = SystemClock.elapsedRealtime()
                activeScan = null
                scan.complete(Unit)
            }
        }
    }

    @Synchronized
    private fun claimRecovery(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (lastRecovery?.let { now - it < RECOVERY_INTERVAL_MS } == true) return false
        lastRecovery = now
        return true
    }

    companion object {
        // Keep maintenance and direct RPC recovery mutually exclusive across worker replacement.
        private val recoveryCheck = Mutex()
        private const val TAG = "ClosePawMcpAudit"
        private const val READ_SERVICES = "settings get secure enabled_accessibility_services"
        private const val SETTINGS_TIMEOUT_MS = 5_000L
        private const val RECOVERY_INTERVAL_MS = 5 * 60_000L
        private const val CONFIRM_DOWN_MS = 2_000L
        private const val IDENTITY_TIMEOUT_MS = 5_000L
        private const val START_TIMEOUT_MS = 25_000L
        private const val STARTUP_POLL_TIMEOUT_MS = 10_000L
        private const val ROUTE_PROBE_TIMEOUT_MS = 10_000L
        private const val SELF_RESTART_DISPATCH_TIMEOUT_MS = 5_000L
        private const val SELF_RESTART_HOLD_MS = 30_000L
        private const val SELF_RESTART_VERIFY_WINDOW_MS = 10 * 60_000L
        private const val SELF_RESTART_BINDER_WAIT_MS = 60_000L
        private const val HEAL_PREFS = "mcp_shizuku_heal"
        private const val PREF_TERMINAL_INSTALL_KEY = "terminalInstallKey"
        private const val PREF_SELF_RESTART_HISTORY = "selfRestartHistory"
        private const val PREF_SELF_RESTART_PENDING_AT = "selfRestartPendingAt"
        private const val WATCHDOG_LAUNCH_TIMEOUT_MS = 10_000L
        private const val WATCHDOG_PROBE_TIMEOUT_MS = 5_000L
        private const val WITNESS_PROBE_TIMEOUT_MS = 5_000L
        private const val DEATH_HARVEST_TIMEOUT_MS = 20_000L
        private const val DEATH_STAGE_TIMEOUT_MS = 10_000L
        private const val DEATH_SNAPSHOT_DEDUPE_MS = 60_000L
        private const val SURFACE_SHIZUKU = 1
        private const val SURFACE_CHANNEL = 2

        /** The running instance, for the credential provider's layer-2 `selfRestart` call. */
        @Volatile internal var active: McpMaintenance? = null
    }
}

internal fun accessibilitySettingOn(app: Context): Boolean =
    AccessibilityServiceSetting.containsAgent(
        Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
    )
