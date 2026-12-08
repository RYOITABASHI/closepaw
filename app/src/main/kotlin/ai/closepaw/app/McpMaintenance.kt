package ai.closepaw.app

import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.adb.LOCAL_ADB_DRILL_ENABLED
import ai.closepaw.browser.cdp.shizuku.ShizukuUserServiceProvider
import ai.closepaw.browser.cdp.shizuku.UserServiceTransport
import ai.closepaw.browser.cdp.wireless.AdbWirelessManager
import ai.closepaw.mcp.ADB_WIFI_ENABLED
import ai.closepaw.mcp.McpSettingsStore
import ai.closepaw.platform.virtualdisplay.ShizukuClient
import ai.closepaw.platform.virtualdisplay.ShizukuHealGate
import ai.closepaw.platform.virtualdisplay.VirtualDisplayPlatform
import ai.closepaw.util.EventJournal
import android.content.Context
import android.content.SharedPreferences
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
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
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
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import android.content.pm.PackageManager
import android.os.PowerManager
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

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
    private val recoveryRequests = Channel<Unit>(Channel.CONFLATED)
    private class WritePermit(val token: String, val allow: () -> Boolean)
    private val startPermit = AtomicReference<WritePermit?>(null)
    private val restartPermit = AtomicReference<WritePermit?>(null)
    private var recoveryDeadlineJob: Job? = null
    private val probeBlindRebind = ProbeBlindRebindWindow()
    @Volatile private var confirmedReplacement: LiveServerRebindTiming.Replacement? = null
    private var lastReadyServer: ShizukuServerIdentity.Present? = null
    private val selfRestartAttachment = SelfRestartAttachmentWindow()
    private val healEvents = EventJournal { File(app.filesDir, "heal-events.jsonl") }
    private val incidentStore by lazy { ShizukuIncidentStore(healPrefs) }
    internal val coordinatorJournal by lazy {
        CoordinatorJournal.forProcess(File(app.filesDir, "shizuku-coordinator-operations"))
    }

    private fun advanceCoordinatorGeneration() {
        ShizukuReadiness.advanceGeneration(coordinatorJournal.advanceGeneration())
    }

    @Synchronized
    private fun observeAdbGeneration() {
        val observed = channel.connectionGeneration
        if (observed != lastAdbGeneration) {
            advanceCoordinatorGeneration()
            lastAdbGeneration = observed
        }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        confirmedReplacement = null
        selfRestartAttachment.binderDied(SystemClock.elapsedRealtime())
        scope.launch {
            ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration)
            onBinderDeadWitness()
            checkRecovery()
        }
    }
    private var lastAdbGeneration = channel.connectionGeneration
    private var lastWatchdogAttemptMs: Long? = null
    private var lastWatchdogDegradedMs: Long? = null
    private var lastWatchdogSurfaceMask = 0
    private var lastWatchdogResidentPid: Int? = null

    /** Latest probed layer-2 watchdog residency, surfaced in status(). */
    @Volatile private var watchdogResidency: WatchdogResidency = WatchdogResidency.Unknown
    private val healAuthority = "${app.packageName}.mcpcredential"
    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        probeBlindRebind.reset()
        confirmedReplacement = null
        scope.launch {
            if (!ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration)) return@launch
            recordHeal("shizuku_binder_reacquired")
            appendRingEvent(DeathWitnessPlan.KIND_BINDER_ALIVE, "binder reacquired")
            checkRecovery()
        }
    }
    private val healPrefs by lazy { app.getSharedPreferences(SelfRestartDiagnostics.PREFS, Context.MODE_PRIVATE) }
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
            onPaired = ::advanceCoordinatorGeneration,
        )
    }
    // The shell watchdog consults this same lifetime latch through the local provider.
    @Volatile internal var automaticHealingStopped = false
        private set

    fun stopAutomaticHealing(source: ai.closepaw.rpc.RpcStopAllSource? = null) {
        automaticHealingStopped = true
        startPermit.set(null)
        restartPermit.set(null)
        // A real STOP-ALL firing (not the teardown in stop()) leaves its
        // provenance in the heal record, so the disarm can be traced to the
        // path that raised it from inside the device as well.
        if (source != null) recordHeal("stop_all_raised", "source=${source.wire}")
    }

    private data class Check(
        val atMs: Long,
        val accessibility: String,
        val adb: String,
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
        val readiness = ShizukuReadiness.assess()
        put("shizuku", when {
            readiness.ready -> "ready"
            readiness.authorized == false -> "permission_missing"
            check == null -> "pending"
            else -> "unavailable"
        })
        put("shizukuGeneration", readiness.generation)
        put("shizukuBinder", readiness.binderState.name)
        put("shizukuInventory", readiness.inventory.javaClass.simpleName)
        put("shizukuDisplayVerified", readiness.displayVerified)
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
        put("shizukuPermissionGranted", readiness.authorized?.let(::JsonPrimitive) ?: JsonNull)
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
        scope.launch {
            ShizukuReadiness.advanceGeneration(coordinatorJournal.generation)
            ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration)
            for (request in recoveryRequests) {
                recoveryCheck.withLock { checkStep("recovery") { runRecoveryPass() } }
            }
        }
        shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
        registerDeathWitnessObservers()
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
    @Synchronized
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
                logcatSpool = deathWitnessStore.readLogcatSpool(),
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

    /** Sample available buffers on each maintenance tick, retaining the window across process recreation. */
    private suspend fun refreshDeathLogcatSpool(): String {
        val command = DeathWitnessPlan.buildLogcatSpoolCommand(System.currentTimeMillis())
        val preferred = preferredShellSurface()
        val preferredOutput = preferred?.let { execOnSurface(it, command, DEATH_LOGCAT_TIMEOUT_MS) }
        val output = preferredOutput
            ?: if (preferred == WatchdogSurface.SHIZUKU && channel.isConnected()) {
                execOnSurface(WatchdogSurface.CHANNEL, command, DEATH_LOGCAT_TIMEOUT_MS)
                    ?: readLogcatWithAppGrant(command)
            } else {
                readLogcatWithAppGrant(command)
            }
        if (output == null) return "unavailable"
        val spool = deathWitnessStore.appendLogcatSpool(output, System.currentTimeMillis())
        // A binder listener may have frozen the W-3 snapshot before this sample arrived.
        // Backfill its pre-death interval before the more expensive post-death harvest.
        for (snapshot in deathWitnessStore.pendingSnapshots()) {
            val window = DeathWitnessPlan.mergeLogcatSpool(
                snapshot.preRecoveryLogcat, spool, snapshot.detectedAtMs,
            )
            if (window != snapshot.preRecoveryLogcat) {
                deathWitnessStore.saveSnapshot(snapshot.copy(preRecoveryLogcat = window))
            }
        }
        return "recorded"
    }

    private fun readLogcatWithAppGrant(command: String): String? {
        if (app.checkSelfPermission(android.Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val process = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
        return try {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            output.takeIf { process.waitFor() == 0 }
        } finally {
            process.destroy()
        }
    }

    /**
     * Before recovery, capture any missed binder loss and preserve current supervisor
     * evidence. After recovery, complete pending snapshots with the shell harvest and
     * stage them where the VM can collect them.
     */
    private suspend fun harvestDeathSnapshots(preRecovery: Boolean = false): String {
        if (preRecovery && !pingShizukuBinder()) {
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
        if (preRecovery) {
            val uncaptured = pending.filter { it.preRecoveryCapturedAtMs == null }
            if (uncaptured.isEmpty()) return "none"
            val output = execOnSurface(
                surface, DeathWitnessPlan.buildLaunchEvidenceCommand(), DEATH_LOGCAT_TIMEOUT_MS,
            ) ?: return "unavailable"
            val capturedAtMs = System.currentTimeMillis()
            val launch = DeathWitnessPlan.parseLaunchEvidence(output) ?: return "no_launch_evidence"
            for (snapshot in uncaptured) {
                deathWitnessStore.saveSnapshot(snapshot.copy(
                    preRecoveryCapturedAtMs = capturedAtMs,
                    preRecoveryLaunch = launch,
                ))
            }
            return "captured=${uncaptured.size}"
        }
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
     * travels inside the command, base64-encoded (see [DeathWitnessPlan.buildStageCommands]).
     */
    private suspend fun stageDeathSnapshot(surface: WatchdogSurface, snapshot: DeathSnapshot): Boolean = try {
        val base64 = java.util.Base64.getEncoder().encodeToString(
            DeathWitnessPlan.encodeSnapshot(snapshot).toByteArray(Charsets.UTF_8),
        )
        val staged = DeathWitnessPlan.buildStageCommands(base64, snapshot.detectedAtMs).all { command ->
            execOnSurface(surface, command, DEATH_STAGE_TIMEOUT_MS) != null
        }
        // Recorded only on success: an unstaged death stays protected and is retried.
        if (staged) deathWitnessStore.saveSnapshot(snapshot.copy(stagedAtMs = System.currentTimeMillis()))
        staged
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Death witness stage-out failed: ${e.javaClass.simpleName}")
        false
    }

    /** The watchdog is an observer. Legacy scripts never receive a restart permit. */
    fun requestExternalSelfRestart(): String {
        if (automaticHealingStopped) return "stopped"
        if (!McpSettingsStore(app).isEnabled()) return "disabled"
        checkRecovery()
        return "queued"
    }

    /** Consumed from the trusted provider while the dispatch shell holds the start flock. */
    internal fun authorizeCoordinatorWrite(method: String, token: String?): String {
        val source = if (method == HealWatchdogPlan.START_METHOD) startPermit else restartPermit
        val permit = source.get() ?: return "coordinator_required"
        if (permit.token != token || !source.compareAndSet(permit, null)) return "coordinator_required"
        return if (permit.allow()) ExternalSelfRestartPlan.GO else "denied"
    }

    private fun newPermit(allow: () -> Boolean) = WritePermit(
        java.util.UUID.randomUUID().toString().replace("-", ""), allow,
    )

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
        val script = HealWatchdogPlan.script(healAuthority)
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
     * server / watchdog / adbd / system_server identities over the same surfaces the pass already uses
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
                        IdentityWitnessPlan.FIELD_SYSTEM_SERVER -> DeathWitnessPlan.KIND_SYSTEM_SERVER_IDENTITY
                        else -> DeathWitnessPlan.KIND_ADBD_IDENTITY
                    },
                    detail = "w2_transition field=${transition.field} atMs=$now",
                )
            })
        }
        if (transitions.any { it.from is WitnessObs.Seen }) {
            // Preserve the current logcat window alongside the previous identities.
            captureDeathSnapshot(DeathTrigger.IDENTITY_TRANSITION)
        }
        if (merged != stored) witnessStore.save(merged)
        return if (observation.anyObserved) "recorded" else "unobserved"
    }

    private fun reconcilePendingSelfRestart() {
        val pendingAt = healPrefs.getLong(PREF_SELF_RESTART_PENDING_AT, 0L)
        if (pendingAt == 0L) return
        val previousProcess = healPrefs.getString(PREF_SELF_RESTART_PROCESS, null)
        val recreated = previousProcess != null && previousProcess != PROCESS_ID &&
            System.currentTimeMillis() - pendingAt in 0..SELF_RESTART_VERIFY_WINDOW_MS
        updateIncident { it.copy(recreation = if (recreated) RecoveryStage.VERIFIED else RecoveryStage.UNRESOLVED) }
        check(healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).remove(PREF_SELF_RESTART_PROCESS).commit())
    }

    private fun selfRestartIncident(): SelfRestartIncident? {
        val prefs = healPrefs
        if (!prefs.contains(PREF_SELF_RESTART_INCIDENT_AT)) return null
        return SelfRestartIncident(
            startedAtWallMs = prefs.getLong(PREF_SELF_RESTART_INCIDENT_AT, 0),
            attempts = prefs.getInt(PREF_SELF_RESTART_INCIDENT_ATTEMPTS, 0),
            lastDispatchWallMs = prefs.getLong(PREF_SELF_RESTART_INCIDENT_LAST, 0).takeIf { it != 0L },
        )
    }

    private fun SharedPreferences.Editor.putSelfRestartIncident(incident: SelfRestartIncident) =
        putLong(PREF_SELF_RESTART_INCIDENT_AT, incident.startedAtWallMs)
            .putInt(PREF_SELF_RESTART_INCIDENT_ATTEMPTS, incident.attempts)
            .putLong(PREF_SELF_RESTART_INCIDENT_LAST, incident.lastDispatchWallMs ?: 0)

    private fun migrateSelfRestartBudget() {
        if (healPrefs.getBoolean(PREF_SELF_RESTART_MIGRATED, false)) return
        // A deferred coordinator deadline can still encode the old 24-hour cap.
        if ((incidentStore.open()?.nextRestartAtMs ?: 0) != 0L) {
            updateIncident { it.copy(nextRestartAtMs = 0) }
        }
        check(healPrefs.edit().putBoolean(PREF_SELF_RESTART_MIGRATED, true).commit())
    }

    private fun observeSelfRestartAttachment(assessment: ShizukuReadinessAssessment) {
        val attached = assessment.binderState == ShizukuBinderState.ATTACHED
        val incident = selfRestartIncident()
        val observed = selfRestartAttachment.updateIncident(
            incident, attached, SystemClock.elapsedRealtime(), System.currentTimeMillis(),
        )
        if (observed != incident) {
            if (incident != null && (incidentStore.open()?.nextRestartAtMs ?: 0) != 0L) {
                updateIncident { it.copy(nextRestartAtMs = 0) }
            }
            val editor = healPrefs.edit()
            if (observed == null) {
                editor.remove(PREF_SELF_RESTART_INCIDENT_AT)
                    .remove(PREF_SELF_RESTART_INCIDENT_ATTEMPTS)
                    .remove(PREF_SELF_RESTART_INCIDENT_LAST)
            } else {
                editor.putSelfRestartIncident(observed)
            }
            check(editor.commit())
        }
        // A verified recreation proves the process changed. A still-detached binder can
        // consume the remaining attempt once the existing trigger conditions are met.
        if (!attached && incidentStore.open()?.recreation == RecoveryStage.VERIFIED) {
            updateIncident { it.copy(recreation = RecoveryStage.UNRESOLVED) }
        }
    }

    private fun appendSelfRestartDecision(
        decision: SelfRestartDecision,
        now: Long,
        attempts: Int,
        restarts24h: Int,
    ): Job? = try {
        healEvents.append(JSONObject()
            .put("at_ms", now)
            .put("decision", decision.name)
            .put("reason_code", decision.code)
            .put("incident_restarts", attempts)
            .put("restarts_24h", restarts24h))
    } catch (_: Exception) {
        // Diagnostics must not prevent recovery.
        null
    }

    fun checkRecovery() {
        recoveryRequests.trySend(Unit)
    }

    private suspend fun runRecoveryPass(): String {
        val passStartedAt = System.currentTimeMillis()
        val passStartedElapsed = SystemClock.elapsedRealtime()
        val adbWasConnected = channel.isConnected()
        reconcilePendingSelfRestart()
        // Capture and attempt to stage the existing evidence before any recovery writes.
        checkStep("deathLogcat") { refreshDeathLogcatSpool() }
        checkStep("witness") { witnessIdentities() }
        checkStep("deathHarvest") { harvestDeathSnapshots(preRecovery = true) }
        val accessibility = checkStep("accessibility") {
            if (!automaticHealingStopped) checkAccessibility()
            if (AgentService.instance != null && accessibilitySettingOn(app)) "ready" else "unavailable"
        }
        val adb = checkStep("adb") {
            when {
                channel.isConnected() -> "connected"
                LOCAL_ADB_DRILL_ENABLED && channel.isDrillHeld() -> "unavailable"
                !channel.paired -> "unpaired"
                automaticHealingStopped -> "unavailable"
                else -> {
                    val enabling = healAdbWifi()
                    ensureRecentScan()
                    when {
                        channel.connectKnownPorts() -> {
                            recordHeal("adb_reconnected")
                            "connected"
                        }
                        maybeRepairAdbTrust() -> "connected"
                        enabling -> "wireless_debugging_enabling"
                        else -> "unavailable"
                    }
                }
            }
        }
        observeAdbGeneration()
        // A reconnect can expose evidence that was inaccessible at the start of the pass.
        if (!adbWasConnected && adb == "connected") {
            checkStep("deathLogcat") { refreshDeathLogcatSpool() }
            checkStep("witness") { witnessIdentities() }
            checkStep("deathHarvest") { harvestDeathSnapshots(preRecovery = true) }
        }
        val watchdog = checkStep("watchdog") {
            if (automaticHealingStopped) watchdogResidency.wireName else ensureWatchdog()
        }
        val shizukuState = checkStep("shizuku") {
            ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration)
            val previous = refreshShizukuReadiness()
            migrateSelfRestartBudget()
            observeSelfRestartAttachment(previous)
            if (!previous.ready && incidentStore.open() == null) updateIncident { it }
            drainCoordinatorOperations()
            reconcileShizuku()
            // Re-sample after any changes to the process or binder generation.
            val assessment = if (previous.generation != coordinatorJournal.generation || !previous.ready) {
                ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration)
                refreshShizukuReadiness()
            } else {
                ShizukuReadiness.assess()
            }
            observeSelfRestartAttachment(assessment)
            if (assessment.ready) {
                lastReadyServer = (assessment.inventory as ShizukuInventory.One).identity
                confirmedReplacement = null
            }
            if (assessment.ready && incidentStore.open() != null) {
                updateIncident {
                    it.copy(rebind = RecoveryStage.VERIFIED, readiness = RecoveryStage.VERIFIED)
                }
            }
            if (assessment.ready) "ready" else "unavailable"
        }
        checkStep("deathHarvestAfter") { harvestDeathSnapshots() }
        lastCheck = Check(System.currentTimeMillis(), accessibility, adb, watchdog)
        scheduleIncidentRetry(passStartedAt, passStartedElapsed)
        return shizukuState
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

    private fun writeRefusal(): CoordinatorRefusal? = when {
        automaticHealingStopped || ai.closepaw.rpc.RpcStopAllSignal.isRaised() -> CoordinatorRefusal.STOPPED
        !McpSettingsStore(app).isEnabled() -> CoordinatorRefusal.DISABLED
        activeRuns() != 0 || vdBusy() || AgentService.instance?.isSessionBusy() == true ->
            CoordinatorRefusal.BUSY
        else -> null
    }

    private fun binderUnavailable(): Boolean =
        ShizukuReadiness.assess().binderState == ShizukuBinderState.UNAVAILABLE

    private suspend fun probeInventory(): ShizukuInventory =
        readInventory().also {
            if (it != ShizukuInventory.Unavailable) {
                probeBlindRebind.observe(SystemClock.elapsedRealtime(), binderUnavailable(), probeSucceeded = true)
            }
        }

    private suspend fun readInventory(): ShizukuInventory {
        val surface = preferredShellSurface() ?: return ShizukuInventory.Unavailable
        val inventory = execOnSurface(surface, ShizukuInventory.PROBE_COMMAND, IDENTITY_TIMEOUT_MS)
            ?.let { ShizukuInventory.parse(it) } ?: ShizukuInventory.Unavailable
        if (inventory != ShizukuInventory.Unavailable || surface == WatchdogSurface.CHANNEL ||
            !channel.isConnected()
        ) return inventory
        return execOnSurface(WatchdogSurface.CHANNEL, ShizukuInventory.PROBE_COMMAND, IDENTITY_TIMEOUT_MS)
            ?.let { ShizukuInventory.parse(it) } ?: ShizukuInventory.Unavailable
    }

    private suspend fun refreshShizukuReadiness(): ShizukuReadinessAssessment {
        val claimed = writeRefusal() == null && ShizukuHealGate.tryClaimHeal()
        try {
            return ShizukuReadiness.refresh(
                app,
                generation = { coordinatorJournal.generation },
                allowDisplayProbe = { claimed && writeRefusal() == null },
                inspect = ::probeInventory,
            )
        } finally {
            if (claimed) ShizukuHealGate.releaseHeal()
        }
    }

    private suspend fun drainCoordinatorOperations() {
        while (true) {
            val operation = coordinatorJournal.nextAccepted() ?: return
            if (operation.expectedGeneration != coordinatorJournal.generation) {
                refuse(operation, CoordinatorRefusal.STALE_GENERATION)
                continue
            }
            try {
                reconcileShizuku(operation)
            } catch (e: CancellationException) {
                coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Unknown)
                throw e
            } catch (e: Exception) {
                refuse(operation, CoordinatorRefusal.UNAVAILABLE)
                coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Unknown)
                Log.w(TAG, "Coordinator write unresolved", e)
            }
        }
    }

    private fun refuse(operation: CoordinatorOperation?, reason: CoordinatorRefusal) {
        if (operation != null) {
            coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Refused(reason))
        }
    }

    private suspend fun reconcileShizuku(operation: CoordinatorOperation? = null) {
        val refusal = writeRefusal()
        val detached = binderUnavailable()
        if (operation == null && (refusal != null || !detached)) probeBlindRebind.reset()
        if (refusal != null || !detached) confirmedReplacement = null
        val inspectOnly = mayInspectBusyServer(refusal, operation == null, detached)
        if (inspectOnly) {
            val inventory = readInventory()
            if (inventory is ShizukuInventory.One && binderUnavailable() &&
                writeRefusal().let { it == null || it == CoordinatorRefusal.BUSY }
            ) {
                reconcileLiveServer(inventory.identity, inspectOnly = true)
            }
            return
        }
        if (refusal != null) return refuse(operation, refusal)
        if (!ShizukuHealGate.tryClaimHeal()) {
            confirmedReplacement = null
            return refuse(operation, CoordinatorRefusal.BUSY)
        }
        try {
            val inventory = probeInventory()
            if (confirmedReplacement?.identity != (inventory as? ShizukuInventory.One)?.identity) {
                confirmedReplacement = null
            }
            when (inventory) {
                ShizukuInventory.Unavailable -> {
                    refuse(operation, CoordinatorRefusal.UNAVAILABLE)
                    if (operation == null) reconcileProbeBlindRebind()
                }
                is ShizukuInventory.Multiple -> {
                    recordDuplicate(inventory)
                    refuse(operation, CoordinatorRefusal.DUPLICATE)
                }
                is ShizukuInventory.One -> {
                    if (incidentStore.open()?.spawn == RecoveryStage.DUPLICATE) {
                        updateIncident { it.copy(spawn = RecoveryStage.PENDING, observedIdentity = null) }
                    }
                    refuse(operation, CoordinatorRefusal.NOT_NEEDED)
                    if (operation == null && ShizukuReadiness.assess().binderState != ShizukuBinderState.ATTACHED) {
                        reconcileLiveServer(inventory.identity)
                    }
                }
                ShizukuInventory.Absent -> {
                    if (awaitShizukuBinder(CONFIRM_DOWN_MS, pollMs = 100L)) {
                        return refuse(operation, CoordinatorRefusal.UNAVAILABLE)
                    }
                    startShizuku(operation)
                }
            }
        } finally {
            ShizukuHealGate.releaseHeal()
        }
    }

    private fun updateIncident(change: (ShizukuIncident) -> ShizukuIncident): ShizukuIncident =
        incidentStore.update(System.currentTimeMillis(), change)

    private fun recordDuplicate(inventory: ShizukuInventory.Multiple) {
        val identities = inventory.identities.joinToString(",") { "${it.pid}:${it.startTicks}" }
        updateIncident { it.copy(spawn = RecoveryStage.DUPLICATE, duplicateIdentities = identities) }
        recordHeal("shizuku_duplicate", identities)
    }

    private suspend fun reconcileProbeBlindRebind() {
        if (!probeBlindRebind.observe(SystemClock.elapsedRealtime(), binderUnavailable(), refusal = writeRefusal())) return
        if (incidentStore.open()?.restartDue(System.currentTimeMillis()) == false) return
        captureBeforeShizukuWrite()
        trySelfRestart(probeBlind = true)
    }

    private suspend fun reconcileLiveServer(identity: ShizukuServerIdentity.Present, inspectOnly: Boolean = false) {
        // Binder delivery is asynchronous. Check each monitoring pass, independently of F2's cooldown.
        if (binderUnavailable() && awaitShizukuBinder(CONFIRM_DOWN_MS, pollMs = 100L)) {
            confirmedReplacement = null
            return
        }
        // Busy checks only observe delivery. Leave the incident and restart schedule alone.
        if (inspectOnly) return
        val evidence = "${identity.pid}:${identity.startTicks}"
        val now = System.currentTimeMillis()
        val incident = incidentStore.open()
        if (incident?.restartDue(now) == false) return
        if (incident?.observedIdentity != evidence || incident.rebind == RecoveryStage.PENDING) {
            val replacedReadyServer = lastReadyServer?.let { it != identity } == true
            deferLiveServerRebind(identity, now, confirmedReplacementFor(identity, replacedReadyServer))
            return
        }
        val replacement = if (now < incident.nextRebindAtMs) {
            confirmedReplacement?.takeIf { it.due(identity, SystemClock.elapsedRealtime(), binderUnavailable()) }
                ?: return
        } else {
            null
        }
        if (writeRefusal() != null) {
            confirmedReplacement = null
            return
        }
        if (replacement == null) {
            updateIncident { it.copy(rebind = RecoveryStage.UNRESOLVED, nextRebindAtMs = 0) }
        }
        captureBeforeShizukuWrite()
        try {
            if (replacement != null && readInventory() != ShizukuInventory.One(identity)) return
            trySelfRestart(replacement = replacement)
        } finally {
            confirmedReplacement = null
        }
    }

    private fun deferLiveServerRebind(
        identity: ShizukuServerIdentity.Present,
        now: Long,
        replacement: LiveServerRebindTiming.Replacement?,
    ) {
        updateIncident {
            it.copy(observedIdentity = "${identity.pid}:${identity.startTicks}", rebind = RecoveryStage.DEFERRED,
                nextRebindAtMs = now + LiveServerRebindTiming.REBIND_SPACING_MS)
        }
        confirmedReplacement = replacement?.takeIf { binderUnavailable() }
        recordHeal("shizuku_alive_but_unreachable", "server_pid=${identity.pid}")
    }

    private fun confirmedReplacementFor(
        identity: ShizukuServerIdentity.Present,
        replacementVerified: Boolean,
    ): LiveServerRebindTiming.Replacement? {
        if (writeRefusal() != null) return null
        val attempts = selfRestartIncident()?.attempts ?: 0
        if (!LiveServerRebindTiming.canAccelerate(replacementVerified, binderUnavailable(), attempts)) return null
        return LiveServerRebindTiming.Replacement(identity, SystemClock.elapsedRealtime())
    }

    private suspend fun captureBeforeShizukuWrite() {
        checkStep("deathLogcat") { refreshDeathLogcatSpool() }
        checkStep("witness") { witnessIdentities() }
        checkStep("deathHarvest") { harvestDeathSnapshots(preRecovery = true) }
    }

    private fun scheduleIncidentRetry(passStartedAt: Long, passStartedElapsed: Long) {
        recoveryDeadlineJob?.cancel()
        if (automaticHealingStopped) return
        val incident = incidentStore.open()
        val durableDelay = incident?.nextDeadline(passStartedAt)?.minus(System.currentTimeMillis())
        val replacementDelay = confirmedReplacement?.deadlineElapsedMs
            ?.takeIf { it > passStartedElapsed }
            ?.minus(SystemClock.elapsedRealtime())
        recoveryDeadlineJob = listOfNotNull(durableDelay, replacementDelay).minOrNull()?.let {
            scope.launch {
                delay(it.coerceAtLeast(0))
                checkRecovery()
            }
        }
    }

    private suspend fun startShizuku(operation: CoordinatorOperation?) {
        if (!channel.isConnected()) return refuse(operation, CoordinatorRefusal.UNAVAILABLE)
        val existing = incidentStore.open()
        // Duplicates require a positively observed single generation or verified readiness to
        // resolve before another automated launch may be considered.
        if (existing?.spawn == RecoveryStage.DUPLICATE) {
            return refuse(operation, CoordinatorRefusal.DUPLICATE)
        }
        val now = System.currentTimeMillis()
        val history = SelfRestartPlan.parseHistory(healPrefs.getString(PREF_START_HISTORY, null))
        val next = recoveryDeadline(history, now, ShizukuHealPlan.MIN_ATTEMPT_INTERVAL_MS,
            ShizukuHealPlan.MAX_ATTEMPTS_PER_HOUR, START_BUDGET_WINDOW_MS)
        if (now < next) {
            updateIncident { it.copy(spawn = RecoveryStage.DEFERRED, nextStartAtMs = next) }
            return refuse(operation, CoordinatorRefusal.COOLDOWN)
        }
        val terminalDeadline = healPrefs.getLong(PREF_TERMINAL_PROBE_DEADLINE, 0L)
        if (healPrefs.contains(PREF_TERMINAL_INSTALL_KEY) && now < terminalDeadline) {
            updateIncident { it.copy(spawn = RecoveryStage.DEFERRED, nextStartAtMs = terminalDeadline) }
            return refuse(operation, CoordinatorRefusal.COOLDOWN)
        }

        val route = channel.exec(ShizukuHealPlan.START_ROUTE_PROBE_COMMAND, ROUTE_PROBE_TIMEOUT_MS)
        val install = route.takeIf { it.exitCode == 0 && !it.truncated }
            ?.let { ShizukuHealPlan.parseStartRoute(it.stdout) } as? ShizukuRouteProbe.Available
            ?: return refuse(operation, CoordinatorRefusal.UNAVAILABLE)
        val terminalKey = healPrefs.getString(PREF_TERMINAL_INSTALL_KEY, null)
        if (ShizukuHealPlan.startBlockedByTerminal(terminalKey, install.installKey)) {
            val deadline = System.currentTimeMillis() + ShizukuHealPlan.TERMINAL_RECHECK_INTERVAL_MS
            check(healPrefs.edit().putLong(PREF_TERMINAL_PROBE_DEADLINE, deadline).commit())
            updateIncident { it.copy(spawn = RecoveryStage.DEFERRED, nextStartAtMs = deadline) }
            return refuse(operation, CoordinatorRefusal.UNAVAILABLE)
        }
        captureBeforeShizukuWrite()
        val persistDispatch = {
            val dispatchedAt = System.currentTimeMillis()
            val attempts = (history.filter { dispatchedAt - it < START_BUDGET_WINDOW_MS } + dispatchedAt)
                .joinToString(",")
            check(healPrefs.edit().putString(PREF_START_HISTORY, attempts).commit()) {
                "Unable to persist Shizuku start budget"
            }
            updateIncident {
                it.copy(spawn = RecoveryStage.DISPATCHED,
                    nextStartAtMs = dispatchedAt + ShizukuHealPlan.MIN_ATTEMPT_INTERVAL_MS)
            }
            Unit
        }
        val expectedGeneration = coordinatorJournal.generation
        val permit = newPermit {
            observeAdbGeneration()
            ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration)
            val blocked = writeRefusal()
            when {
                blocked != null -> false.also { refuse(operation, blocked) }
                pingShizukuBinder() -> false.also { refuse(operation, CoordinatorRefusal.NOT_NEEDED) }
                operation != null -> coordinatorJournal.beginWrite(operation.id, persistDispatch)
                else -> coordinatorJournal.withinGeneration(expectedGeneration, persistDispatch)
            }
        }
        startPermit.set(permit)
        val result = try {
            channel.execGuarded(ShizukuHealPlan.buildHealCommand(healAuthority, permit.token), START_TIMEOUT_MS) {
                !automaticHealingStopped && activeRuns() == 0 && !vdBusy()
            }
        } finally {
            startPermit.compareAndSet(permit, null)
        }
        val output = result?.takeIf { it.exitCode == 0 && !it.truncated }?.stdout.orEmpty()
        val outcome = ShizukuHealPlan.parseStartOutcome(output)
        val observed = if (outcome is ShizukuStartOutcome.Started) probeInventory() else {
            ShizukuInventory.parse(output.lineSequence().drop(1).joinToString("\n"))
        }
        if (observed is ShizukuInventory.Multiple) recordDuplicate(observed)
        val verified = outcome is ShizukuStartOutcome.Started &&
            observed is ShizukuInventory.One && observed.identity == outcome.identity
        if (verified) {
            if (operation != null) {
                coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Verified)
                ShizukuReadiness.advanceGeneration(coordinatorJournal.generation)
            } else {
                advanceCoordinatorGeneration()
            }
            healPrefs.edit().remove(PREF_TERMINAL_INSTALL_KEY).remove(PREF_TERMINAL_PROBE_DEADLINE).apply()
            updateIncident { it.copy(spawn = RecoveryStage.VERIFIED) }
            recordHeal("shizuku_started_extracted_libs", "server_pid=${(outcome as ShizukuStartOutcome.Started).identity.pid}")
            if (operation == null && observed is ShizukuInventory.One) {
                val replacement = confirmedReplacementFor(observed.identity, replacementVerified = true)
                if (replacement != null) deferLiveServerRebind(observed.identity, now, replacement)
            }
        } else {
            if (outcome is ShizukuStartOutcome.TerminalLinkError) {
                outcome.installKey?.let { healPrefs.edit().putString(PREF_TERMINAL_INSTALL_KEY, it).apply() }
            }
            if (observed !is ShizukuInventory.Multiple) updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
            if (operation != null) {
                val reason = when {
                    observed is ShizukuInventory.Multiple -> CoordinatorRefusal.DUPLICATE
                    outcome == ShizukuStartOutcome.StartDenied -> CoordinatorRefusal.UNAUTHORIZED
                    else -> CoordinatorRefusal.UNAVAILABLE
                }
                // Refusal finalizes only ACCEPTED. An EXECUTING operation is uncertain
                // unless read-back verified a single server instance.
                refuse(operation, reason)
                coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Unknown)
            }
        }
    }

    /** H-3: the detached force-stop + accessibility rebind sequence, under strict gates. */
    private suspend fun trySelfRestart(
        probeBlind: Boolean = false,
        replacement: LiveServerRebindTiming.Replacement? = null,
    ) {
        // The coordinator owns both automatic and watchdog-requested restart decisions.
        var dispatchJournal: Job? = null
        val claimed = synchronized(this) {
            if (writeRefusal() != null ||
                ShizukuReadiness.assess().binderState == ShizukuBinderState.ATTACHED ||
                (replacement != null && (confirmedReplacement !== replacement || !binderUnavailable()))
            ) return@synchronized false
            val now = System.currentTimeMillis()
            if (incidentStore.open()?.restartDue(now) == false ||
                (probeBlind && !probeBlindRebind.observe(SystemClock.elapsedRealtime(), binderUnavailable()))
            ) return@synchronized false
            val history = SelfRestartPlan.parseHistory(healPrefs.getString(SelfRestartDiagnostics.HISTORY, null))
            val incident = selfRestartIncident() ?: SelfRestartIncident(now)
            var decision = SelfRestartPlan.decide(
                activeRuns = activeRuns(),
                vdBusy = vdBusy(),
                adbConnected = channel.isConnected(),
                nowWallMs = now,
                historyWallMs = history,
                incident = incident,
            )
            // Atomically re-confirm idleness and refuse new session starts until this process dies.
            if (decision == SelfRestartDecision.DISPATCH && !engageRestartLatch(SELF_RESTART_HOLD_MS)) {
                decision = SelfRestartDecision.SKIP_ACTIVE_RUNS
            }
            val recent = SelfRestartPlan.recentHistory(history, now)
            if (decision != SelfRestartDecision.DISPATCH) {
                try {
                    val editor = healPrefs.edit()
                    SelfRestartDiagnostics.writeDecision(editor, decision, now)
                    synchronized(healPrefs) { editor.commit() }
                } catch (_: Exception) {
                    // Still record the journal and honor the policy decision.
                }
                appendSelfRestartDecision(decision, now, incident.attempts, recent.size)
                if (decision == SelfRestartDecision.SKIP_INTERVAL || decision == SelfRestartDecision.SKIP_BUDGET) {
                    val deadline = if (decision == SelfRestartDecision.SKIP_INTERVAL) {
                        checkNotNull(incident.lastDispatchWallMs) + SelfRestartPlan.MIN_INTERVAL_MS
                    } else {
                        recoveryDeadline(history, now, 0, SelfRestartPlan.MAX_PER_DAY, SelfRestartPlan.DAY_MS)
                    }
                    updateIncident { it.copy(rebind = RecoveryStage.UNRESOLVED, recreation = RecoveryStage.DEFERRED,
                        nextRebindAtMs = 0, nextRestartAtMs = deadline) }
                }
                recordHeal("self_restart_skipped_${decision.code}")
                return@synchronized false
            }
            // Persist before dispatch: this process will not survive a successful restart.
            val attempted = incident.dispatched(now)
            try {
                val editor = healPrefs.edit()
                    .putSelfRestartIncident(attempted)
                    .putString(SelfRestartDiagnostics.HISTORY, SelfRestartPlan.appendHistory(history, now))
                    .putLong(PREF_SELF_RESTART_PENDING_AT, now)
                    .putString(PREF_SELF_RESTART_PROCESS, PROCESS_ID)
                SelfRestartDiagnostics.writeDecision(editor, decision, now)
                if (!synchronized(healPrefs) { editor.commit() }) {
                    SelfRestartLatch.release()
                    return@synchronized false
                }
                dispatchJournal = appendSelfRestartDecision(decision, now, attempted.attempts, recent.size + 1)
                updateIncident { it.copy(rebind = RecoveryStage.UNRESOLVED, recreation = RecoveryStage.DISPATCHED,
                    nextRebindAtMs = 0, nextRestartAtMs = 0) }
            } catch (e: Exception) {
                SelfRestartLatch.release()
                healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).commit()
                throw e
            }
            probeBlindRebind.reset()
            true
        }
        if (!claimed) return
        recordHeal("self_restart_dispatching")
        val permit = newPermit {
            val binder = ShizukuReadiness.assess().binderState
            writeRefusal() == null && binder != ShizukuBinderState.ATTACHED &&
                (!probeBlind || binder == ShizukuBinderState.UNAVAILABLE) &&
                (replacement == null || (confirmedReplacement === replacement && binder == ShizukuBinderState.UNAVAILABLE))
        }
        restartPermit.set(permit)
        try {
            // Give the pre-restart event a chance to reach disk without blocking recovery on it.
            withTimeoutOrNull(SELF_RESTART_JOURNAL_WAIT_MS) { dispatchJournal?.join() }
            dispatchSelfRestart(permit.token)
        } finally {
            restartPermit.compareAndSet(permit, null)
            SelfRestartLatch.release()
        }
    }

    private suspend fun dispatchSelfRestart(permitToken: String) {
        val result = try {
            channel.execGuarded(
                SelfRestartPlan.buildCommand(
                    app.packageName,
                    AccessibilityServiceSetting.AGENT,
                    aliases = listOf(AccessibilityServiceSetting.AGENT_SHORT),
                    authority = healAuthority,
                    permitToken = permitToken,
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
            updateIncident { it.copy(recreation = RecoveryStage.UNRESOLVED) }
            recordHeal("self_restart_not_executed")
        } else {
            healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).apply()
            updateIncident { it.copy(recreation = RecoveryStage.UNRESOLVED) }
            recordHeal(if (result == null) "self_restart_aborted" else "self_restart_dispatch_failed")
        }
    }

    internal val rpcAdbChannel: AdbShellChannel get() = channel

    internal fun rpcRecoverySafe(): Boolean? {
        if (active !== this) return null
        return activeRuns() == 0 && !vdBusy() &&
            AgentService.instance?.isSessionBusy() != true &&
            !SelfRestartLatch.isEngaged(SystemClock.elapsedRealtime())
    }

    internal val rpcDrillScope: CoroutineScope get() = scope

    internal fun rpcDrillCanArm(): Boolean =
        LOCAL_ADB_DRILL_ENABLED && rpcRecoverySafe() == true && writeRefusal() == null

    internal fun rpcVirtualDisplayActive(): Boolean = isVirtualDisplaySessionActive()

    internal suspend fun <T> withRpcRecoveryWrite(block: suspend () -> T): T =
        recoveryCheck.withLock { block() }

    private fun vdBusy(): Boolean = isVirtualDisplaySessionActive() || ShizukuHealGate.vdActivationInFlight

    private fun isVirtualDisplaySessionActive(): Boolean =
        (AgentService.instance?.isVirtualDisplaySessionActive() ?: false) ||
            VirtualDisplayPlatform.anySessionActive()

    private fun pingShizukuBinder(): Boolean = shizuku.isAvailable()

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
        if (LOCAL_ADB_DRILL_ENABLED && channel.isDrillHeld()) return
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
        private const val START_BUDGET_WINDOW_MS = 60 * 60_000L
        private const val PREF_START_HISTORY = "coordinatorStartHistory"
        private const val ROUTE_PROBE_TIMEOUT_MS = 10_000L
        private const val SELF_RESTART_DISPATCH_TIMEOUT_MS = 5_000L
        private const val SELF_RESTART_JOURNAL_WAIT_MS = 1_000L
        private const val SELF_RESTART_HOLD_MS = 30_000L
        private const val SELF_RESTART_VERIFY_WINDOW_MS = 10 * 60_000L
        private const val PREF_TERMINAL_INSTALL_KEY = "terminalInstallKey"
        private const val PREF_TERMINAL_PROBE_DEADLINE = "terminalProbeDeadline"
        private const val PREF_SELF_RESTART_MIGRATED = "selfRestartIncidentBudget"
        private const val PREF_SELF_RESTART_INCIDENT_AT = "selfRestartIncidentAt"
        private const val PREF_SELF_RESTART_INCIDENT_ATTEMPTS = "selfRestartIncidentAttempts"
        private const val PREF_SELF_RESTART_INCIDENT_LAST = "selfRestartIncidentLast"
        private const val PREF_SELF_RESTART_PENDING_AT = "selfRestartPendingAt"
        private const val PREF_SELF_RESTART_PROCESS = "selfRestartProcess"
        private val PROCESS_ID = java.util.UUID.randomUUID().toString()
        private const val WATCHDOG_LAUNCH_TIMEOUT_MS = 30_000L
        private const val WATCHDOG_PROBE_TIMEOUT_MS = 5_000L
        private const val WITNESS_PROBE_TIMEOUT_MS = 5_000L
        private const val DEATH_LOGCAT_TIMEOUT_MS = 7_000L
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
