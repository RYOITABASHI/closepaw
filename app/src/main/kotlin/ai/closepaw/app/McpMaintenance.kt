package ai.closepaw.app

import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.browser.cdp.shizuku.IChromeDevtoolsUserService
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
import android.content.IntentFilter
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.SharedPreferences
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Handler
import android.os.Build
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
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
        // Item 3: records carry this process's epoch; a dead owner's request is discarded, never jams.
        CoordinatorJournal.forProcess(
            File(app.filesDir, "shizuku-coordinator-operations"), PROCESS_EPOCH,
            onOwnerGone = { op ->
                recordHeal("coordinator_owner_gone",
                    "op=${op.id} owner=${op.owner ?: "legacy"} gen=${op.expectedGeneration} state=${op.wireState}")
            },
        ) { ownerAlive(it) }
    }

    /** Item 2: attempt id while an atomic recovery sequence may be running (in-flight marker). */
    @Volatile private var atomicInFlight: String? = null
    /** Item 2: last status-file read of the running sequence (read by its recreation permit). */
    @Volatile private var atomicStatus: String = ""

    /** Item 4: read-only binder state for the provider's `binderState` (polled by the sequence). */
    internal fun binderStateForShell(): String = BinderReacceptPlan.stateFor(pingShizukuBinder())

    /** Last inventory any probe returned; read by the coordinator's DUPLICATE revalidation only. */
    @Volatile private var lastInventory: ShizukuInventory? = null

    /** Item 3: whether a held DUPLICATE adjudication is still binding on the last probed inventory. */
    internal fun duplicateAdjudicationLive(): Boolean {
        val held = incidentStore.open()?.duplicate() ?: return false
        return lastInventory?.let(held::liveIn) ?: false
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
        // Item 1: pin the death time for the co-death classifier (CLOCK_BOOTTIME, like /proc ticks).
        healPrefs.edit().putLong(SelfRestartDiagnostics.BINDER_DEAD_UPTIME, SystemClock.elapsedRealtime()).apply()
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
    // Item 7: power / USB state for the death snapshot, kept current by deathPowerReceiver.
    @Volatile private var deathPower = DeathPowerState()
    @Volatile private var deathPowerReceiver: BroadcastReceiver? = null
    // Serialized with all spool calls by recoveryCheck.
    private val spoolBackoff = DeathWitnessPlan.SpoolBackoff()
    private var spoolGeneration = channel.connectionGeneration
    @Volatile private var lastAdbHostSpoolAtMs = 0L
    @Volatile private var lastDeathHarvestAtMs: Long? = null
    @Volatile private var lastDeathHarvestedDeathAtMs: Long? = null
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
     * Shared MCP logcat and trust-repair provider. Constructing it does not
     * bind anything, and the Shizuku user service is only obtained inside an
     * actual call to either operation.
     */
    private val userServiceProvider = ShizukuUserServiceProvider(app)

    suspend fun obtainLogcatService(): IChromeDevtoolsUserService? {
        if (!shizuku.isAvailable() || !shizuku.hasPermission()) return null
        return (userServiceProvider.obtain() as? UserServiceTransport)?.binder
    }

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
            userServiceProvider.close()
        }
    }

    fun start() {
        active = this
        scope.launch {
            ShizukuReadiness.advanceGeneration(coordinatorJournal.generation)
            checkStep("initialBinder") {
                boundedBinderCall { ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration) }
                "checked"
            }
            for (request in recoveryRequests) {
                checkStep("recovery") { recoveryCheck.withLock { runRecoveryPass() } }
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
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onDeathPowerIntent(intent, ring = true)
            }
            val filter = IntentFilter().apply {
                addAction(DeathPowerWitness.ACTION_BATTERY_CHANGED)
                addAction(DeathPowerWitness.ACTION_POWER_CONNECTED)
                addAction(DeathPowerWitness.ACTION_POWER_DISCONNECTED)
                addAction(DeathPowerWitness.ACTION_USB_STATE)
            }
            // System broadcasts reach a not-exported receiver; the returned sticky intent is the baseline.
            val sticky = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
            deathPowerReceiver = receiver
            sticky?.let { onDeathPowerIntent(it, ring = false) }
        } catch (e: Exception) {
            Log.w(TAG, "Death witness power receiver registration failed: ${e.javaClass.simpleName}")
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
            deathPowerReceiver?.let { app.unregisterReceiver(it) }
            deathPowerReceiver = null
        } catch (e: Exception) {
            Log.w(TAG, "Death witness power receiver removal failed: ${e.javaClass.simpleName}")
        }
        try {
            deathSettingsObserver?.let { app.contentResolver.unregisterContentObserver(it) }
            deathSettingsObserver = null
        } catch (e: Exception) {
            Log.w(TAG, "Death witness settings observer removal failed: ${e.javaClass.simpleName}")
        }
    }

    /** Item 7: folds a battery / power / USB_STATE intent into [deathPower]; ring events on change. */
    private fun onDeathPowerIntent(intent: Intent, ring: Boolean) {
        try {
            val now = System.currentTimeMillis()
            val prev = deathPower
            fun i(key: String) = intent.getIntExtra(key, -1).takeIf { it >= 0 }
            val (next, event) = when (intent.action) {
                DeathPowerWitness.ACTION_BATTERY_CHANGED -> {
                    val n = DeathPowerWitness.withBattery(prev, i("plugged"), i("status"), i("level"), i("scale"), now)
                    n to DeathPowerWitness.batteryTransition(prev, n, now, uptimeS())
                }
                DeathPowerWitness.ACTION_POWER_CONNECTED, DeathPowerWitness.ACTION_POWER_DISCONNECTED -> prev to
                    DeathPowerWitness.powerActionEvent(
                        intent.action == DeathPowerWitness.ACTION_POWER_CONNECTED, prev, now, uptimeS(),
                    )
                DeathPowerWitness.ACTION_USB_STATE -> {
                    val extras = intent.extras
                    @Suppress("DEPRECATION")
                    val booleans = extras?.keySet().orEmpty()
                        .filter { extras?.get(it) is Boolean }
                        .associateWith { extras!!.getBoolean(it) }
                    val n = DeathPowerWitness.withUsb(prev, booleans, now)
                    n to DeathPowerWitness.usbTransition(prev, n, now, uptimeS())
                }
                else -> return
            }
            deathPower = next
            if (ring && event != null) scope.launch { appendRingEvent(event.kind, event.detail) }
        } catch (e: Exception) {
            Log.w(TAG, "Death witness power intent failed: ${e.javaClass.simpleName}")
        }
    }

    /** Re-reads the sticky battery / USB intents so the snapshot holds the state at death. */
    private fun refreshDeathPowerFromSticky() {
        for (action in listOf(DeathPowerWitness.ACTION_BATTERY_CHANGED, DeathPowerWitness.ACTION_USB_STATE)) {
            try {
                app.registerReceiver(null, IntentFilter(action))?.let { onDeathPowerIntent(it, ring = false) }
            } catch (e: Exception) {
                Log.w(TAG, "Death witness sticky read failed: ${e.javaClass.simpleName}")
            }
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
            refreshDeathPowerFromSticky()
            val snapshot = DeathWitnessPlan.assemble(
                detectedAtMs = now,
                detectedUptimeS = uptimeS(),
                lastSeen = witnessStore.load(),
                settings = currentDeathSettings(),
                wifi = currentWifiState(),
                ring = deathWitnessStore.readEvents(),
                trigger = trigger,
                logcatSpool = deathWitnessStore.readLogcatSpool(),
                power = deathPower.takeIf { it != DeathPowerState() },
                adbHostHistory = deathWitnessStore.readAdbHostHistory(),
            )
            deathWitnessStore.saveSnapshot(snapshot)
            Log.i(TAG, "Death witness snapshot captured at_ms=$now trigger=${trigger.wire} ring_tail=${snapshot.ringTail.size}")
        } catch (e: Exception) {
            Log.w(TAG, "Death witness snapshot capture failed: ${e.javaClass.simpleName}")
        }
    }

    // A process launch or permission check can stall in Binder before the shell's own
    // timeout starts. Bound the caller independently and never queue more work behind a
    // stuck transaction. Only use for probes and idempotent witness/watchdog commands,
    // never to detach a recovery write from recoveryCheck.
    private val binderCall = Mutex()

    private suspend fun <T> boundedBinderCall(
        timeoutMs: Long = BINDER_PROBE_MS,
        block: () -> T,
    ): T? {
        currentCoroutineContext().ensureActive()
        if (!binderCall.tryLock()) return null
        val task = scope.async { block() }
        task.invokeOnCompletion { binderCall.unlock() }
        return try {
            withTimeoutOrNull(timeoutMs) { task.await() }
        } finally {
            task.cancel()
        }
    }

    private suspend fun shellAuthorized(): Boolean =
        boundedBinderCall { shizuku.isAvailable() && shizuku.hasPermission() } == true

    /** The surface the witness steps use: Shizuku shell preferred, adb channel fallback. */
    private suspend fun preferredShellSurface(): WatchdogSurface? {
        val (shizukuSurface, channelSurface) = try {
            shellAuthorized() to channel.isConnected()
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
            WatchdogSurface.SHIZUKU -> boundedBinderCall(timeoutMs + BINDER_PROBE_MS) {
                shizuku.executeShellCommandCapturing(arrayOf("sh", "-c", command), timeoutMs)
                    .takeIf { it.exitCode == 0 && !it.truncated }?.stdout
            }
            // AdbShellChannel's command timeout begins AFTER acquiring its channel mutex.
            WatchdogSurface.CHANNEL -> withTimeoutOrNull(timeoutMs) {
                channel.exec(command, timeoutMs).takeIf { it.exitCode == 0 && !it.truncated }?.stdout
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Maintenance surface exec failed: ${e.javaClass.simpleName}")
        null
    }

    private suspend fun refreshDeathLogcatSpool(): String {
        if (!DeathWitnessPlan.SPOOL_ENABLED) return "disabled"
        if (!spoolBackoff.due(SystemClock.elapsedRealtime())) return "backoff"
        var recorded = false
        try {
            val hostOk = spoolAdbHostHistory()
            val result = collectDeathLogcat()
            recorded = hostOk && result == "recorded"
            return result
        } finally {
            // Detect reconnects even between samples. Shizuku-only installs need no paired channel.
            val generation = channel.connectionGeneration
            val stable = generation == spoolGeneration &&
                channel.connectionActivity == AdbShellChannel.ConnectionActivity.IDLE &&
                (channel.isConnected() || !channel.paired)
            spoolGeneration = generation
            spoolBackoff.completed(SystemClock.elapsedRealtime(), recorded, stable)
        }
    }

    private suspend fun collectDeathLogcat(): String {
        val command = DeathWitnessPlan.buildLogcatSpoolCommand(
            System.currentTimeMillis(), deathWitnessStore.spoolSampledAtMs(),
        )
        return sampleDeathLogcatSpool(
            preferred = preferredShellSurface(),
            channelConnected = { channel.isConnected() },
            read = { execOnSurface(it, command, DEATH_LOGCAT_TIMEOUT_MS) },
            record = { output ->
                val spool = deathWitnessStore.appendLogcatSpool(output, System.currentTimeMillis())
                // A binder listener may have frozen the snapshot before this sample arrived.
                for (snapshot in deathWitnessStore.pendingSnapshots()) {
                    val refreshed = DeathWitnessPlan.refreshFromSpool(snapshot, spool)
                    if (refreshed != snapshot) deathWitnessStore.saveSnapshot(refreshed)
                }
            },
        )
    }

    /** Item 7: rolling, key-material-free adb host history (needs a shell; throttled to 60 s). */
    private suspend fun spoolAdbHostHistory(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAdbHostSpoolAtMs < ADB_HOST_SPOOL_INTERVAL_MS) return true
        try {
            val command = DeathPowerWitness.buildAdbHostHistoryCommand(now)
            val preferred = preferredShellSurface() ?: return false
            var output = execOnSurface(preferred, command, ADB_HOST_SPOOL_TIMEOUT_MS)
            if (output == null && preferred == WatchdogSurface.SHIZUKU && channel.isConnected()) {
                output = execOnSurface(WatchdogSurface.CHANNEL, command, ADB_HOST_SPOOL_TIMEOUT_MS)
            }
            if (output == null) return false
            deathWitnessStore.appendAdbHostHistory(DeathPowerWitness.parseAdbHostHistory(output))
            lastAdbHostSpoolAtMs = now
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Death witness adb host spool failed: ${e.javaClass.simpleName}")
            return false
        }
    }

    /**
     * Before recovery, capture any missed binder loss and preserve current supervisor
     * evidence. After recovery, complete pending snapshots with the shell harvest and
     * stage them where the VM can collect them.
     */
    private suspend fun harvestDeathSnapshots(preRecovery: Boolean = false): String {
        if (preRecovery && boundedBinderCall { pingShizukuBinder() } == false) {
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
        var deferred = 0
        for (snapshot in pending) {
            val due = DeathWitnessPlan.harvestDue(
                System.currentTimeMillis(), lastDeathHarvestAtMs,
                lastDeathHarvestedDeathAtMs, snapshot.detectedAtMs,
            )
            if (!due) {
                deferred++
                Log.i(TAG, "Death witness harvest deferred (cooldown) snapshot_at_ms=${snapshot.detectedAtMs}")
                continue
            }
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
            lastDeathHarvestAtMs = System.currentTimeMillis()
            lastDeathHarvestedDeathAtMs = maxOf(
                lastDeathHarvestedDeathAtMs ?: Long.MIN_VALUE, snapshot.detectedAtMs,
            )
            completed++
            Log.i(TAG, "Death witness harvest complete snapshot_at_ms=${snapshot.detectedAtMs}")
        }
        return "harvested=$completed/${pending.size} restaged=$restaged/${unstaged.size}" +
            if (deferred > 0) " deferred=$deferred" else ""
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
        // Item 2: the watchdog treats this as transient and retries after the sequence.
        if (atomicInFlight != null) return ExternalSelfRestartPlan.HEAL_IN_FLIGHT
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
            shellAuthorized() to channel.isConnected()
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
        return execOnSurface(surface, command, WATCHDOG_PROBE_TIMEOUT_MS)
            ?.let { HealWatchdogPlan.parseProbe(it) } ?: WatchdogResidency.Unknown
    }

    /** Runs the idempotent watchdog launch over [surface] and records the outcome. */
    private suspend fun deployWatchdog(surface: WatchdogSurface, now: Long) {
        lastWatchdogAttemptMs = now
        val script = HealWatchdogPlan.script(healAuthority)
        val command = HealWatchdogPlan.launchCommand(script)
        val output = execOnSurface(surface, command, WATCHDOG_LAUNCH_TIMEOUT_MS)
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
        val observation = preferredShellSurface()?.let { surface ->
            execOnSurface(surface, IdentityWitnessPlan.PROBE_COMMAND, WITNESS_PROBE_TIMEOUT_MS)
                ?.let { IdentityWitnessPlan.parseProbe(it) }
        } ?: WitnessObservation.UNOBSERVED
        val now = System.currentTimeMillis()
        val stored = witnessStore.load()
        val (merged, transitions) = IdentityWitnessPlan.merge(stored, observation, now)
        classifyServerDeath(stored, observation, transitions, now)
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

    /**
     * Item 1: classify a witnessed server death as co-death (simultaneous adbd restart) or not,
     * persist the evidence for trySelfRestart / heartbeat, and journal it. Pending (adbd not yet
     * observed) classifications are re-checked on later passes.
     */
    @Suppress("UNCHECKED_CAST")
    private fun classifyServerDeath(
        stored: WitnessRecord,
        observation: WitnessObservation,
        transitions: List<WitnessTransition>,
        now: Long,
    ) {
        val nowUp = SystemClock.elapsedRealtime()
        // Read before updating: a replacement server seen this pass must not move the old window.
        val aliveUp = healPrefs.getLong(SelfRestartDiagnostics.SERVER_ALIVE_UPTIME, 0L).takeIf { it in 1..nowUp }
        val death = transitions.firstOrNull { t ->
            val from = (t.from as? WitnessObs.Seen<WitnessProcess>)?.value
            val to = (t.to as? WitnessObs.Seen<*>)?.value as? WitnessProcess
            t.field == IdentityWitnessPlan.FIELD_SERVER && from != null &&
                (to == null || to.pid != from.pid || to.startTicks != from.startTicks)
        } // cgroup-only transitions of the same identity are not deaths
        var classified: CoDeathEvidence? = null
        var reclassified = false
        if (death != null) {
            val lastServer = (death.from as WitnessObs.Seen<WitnessProcess>).value
            val binderDeadUp = healPrefs.getLong(SelfRestartDiagnostics.BINDER_DEAD_UPTIME, 0L)
                .takeIf { it in (aliveUp ?: 1)..nowUp }
            val detectedUp = binderDeadUp ?: nowUp
            classified = CoDeathPolicy.classify(CoDeathInput(
                lastServer = lastServer,
                adbdBefore = (stored.adbdIdentity as? WitnessObs.Seen<WitnessProcess>)?.value,
                adbdAfter = observation.adbdIdentity,
                serverAliveUptimeMs = aliveUp,
                deathDetectedUptimeMs = detectedUp,
                deathDetectedAtWallMs = now - (nowUp - detectedUp),
                nowUptimeMs = nowUp,
            ))
        } else {
            SelfRestartDiagnostics.readDeathClassification(healPrefs)?.let { ev ->
                val next = CoDeathPolicy.reclassify(ev, observation.adbdIdentity, nowUp)
                if (next != ev) {
                    classified = next
                    reclassified = true
                }
            }
        }
        val editor = healPrefs.edit()
        if (observation.server is WitnessObs.Seen) editor.putLong(SelfRestartDiagnostics.SERVER_ALIVE_UPTIME, nowUp)
        classified?.let { SelfRestartDiagnostics.writeDeathClassification(editor, it) }
        synchronized(healPrefs) { editor.commit() }
        val ev = classified ?: return
        try {
            healEvents.append(JSONObject().put("at_ms", now).put("event", "death_classified")
                .put("decision", "DEATH_CLASSIFIED")
                .put("death_class", ev.deathClass.wire).put("reclassified", reclassified)
                .put("death_evidence", JSONObject(ev.encode())))
        } catch (_: Exception) {
            // Diagnostics must not prevent recovery.
        }
        recordHeal("shizuku_death_classified", "class=${ev.deathClass.wire} reason=${ev.reason}")
        // A co-death must not inherit an F2 SKIP_BUDGET deadline from an earlier incident
        // (restartDue() would otherwise still gate trySelfRestart — the 12-08 jam shape).
        if (ev.deathClass == ShizukuDeathClass.CO_DEATH && (incidentStore.open()?.nextRestartAtMs ?: 0) != 0L) {
            updateIncident { it.copy(nextRestartAtMs = 0) }
        }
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
        deathClass: ShizukuDeathClass = ShizukuDeathClass.UNKNOWN,
        death: CoDeathEvidence? = null,
        deathLinked: Boolean = false,
        coDeathEpoch: String? = null,
        coDeathEpochRestarts: Int = 0,
        coDeathRestarts24h: Int = 0,
    ): Job? = try {
        healEvents.append(JSONObject()
            .put("at_ms", now)
            .put("decision", decision.name)
            .put("reason_code", decision.code)
            .put("incident_restarts", attempts)
            .put("restarts_24h", restarts24h)
            // Item 1: the class APPLIED to this decision and the evidence it rests on.
            .put("death_class", deathClass.wire)
            .put("death_evidence", death?.let { JSONObject(it.encode()) } ?: JSONObject.NULL)
            .put("death_linked", deathLinked)
            .put("codeath_epoch", coDeathEpoch ?: JSONObject.NULL)
            .put("codeath_epoch_restarts", coDeathEpochRestarts)
            .put("codeath_restarts_24h", coDeathRestarts24h))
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
        checkStep("atomicRecovery") { reconcileAtomicRecovery(); "checked" }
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
        // Budget the entire step, including scan joins, reconnects and channel lock waits.
        // Leave room for trust repair (90 s) and the detached atomic sequence (120 s).
        val timeoutMs = when (name) {
            "recovery" -> 15 * 60_000L
            "shizuku", "deathHarvestAfter" -> 5 * 60_000L
            "adb" -> 180_000L
            else -> 60_000L
        }
        withTimeoutOrNull(timeoutMs) { block() } ?: "timeout".also {
            Log.w(TAG, "Recovery step timed out: $name")
        }
    } catch (e: CancellationException) {
        // A nested operation's cancellation must not permanently kill the sole consumer.
        currentCoroutineContext().ensureActive()
        Log.w(TAG, "Recovery step cancelled: $name")
        "cancelled"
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
                    shizukuReady = shellAuthorized(),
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

    private fun writeRefusal(ignoreAttempt: String? = null): CoordinatorRefusal? = when {
        automaticHealingStopped || ai.closepaw.rpc.RpcStopAllSignal.isRaised() -> CoordinatorRefusal.STOPPED
        !McpSettingsStore(app).isEnabled() -> CoordinatorRefusal.DISABLED
        // Item 2: nothing else may write while an atomic sequence runs (its own permits pass their id).
        atomicInFlight.let { it != null && it != ignoreAttempt } -> CoordinatorRefusal.BUSY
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
        val evidence = readInventoryOnce()
        val inventory = evidence?.inventory ?: ShizukuInventory.Unavailable
        lastInventory = inventory
        evidence?.let(::journalUnnamedServers)
        maybeProbeServerCgroup(inventory)
        return inventory
    }

    private suspend fun readInventoryOnce(): ShizukuInventory.Evidence? {
        val surface = preferredShellSurface() ?: return null
        val evidence = execOnSurface(surface, ShizukuInventory.PROBE_COMMAND, IDENTITY_TIMEOUT_MS)
            ?.let { ShizukuInventory.parseWithEvidence(it) }
        if ((evidence != null && evidence.inventory != ShizukuInventory.Unavailable) ||
            surface == WatchdogSurface.CHANNEL || !channel.isConnected()
        ) return evidence
        return execOnSurface(WatchdogSurface.CHANNEL, ShizukuInventory.PROBE_COMMAND, IDENTITY_TIMEOUT_MS)
            ?.let { ShizukuInventory.parseWithEvidence(it) }
    }

    @Volatile private var lastUnnamedPids: List<Int> = emptyList()

    /** Item 5: servers found only by class identity (no --nice-name) are counted AND journaled. */
    private fun journalUnnamedServers(evidence: ShizukuInventory.Evidence) {
        val pids = evidence.unnamedPids
        if (pids == lastUnnamedPids) return
        lastUnnamedPids = pids
        if (pids.isEmpty()) return
        val identities = when (val inventory = evidence.inventory) {
            is ShizukuInventory.One -> listOf(inventory.identity)
            is ShizukuInventory.Multiple -> inventory.identities
            else -> emptyList()
        }.joinToString(",") { "${it.pid}:${it.startTicks}" }
        try {
            healEvents.append(JSONObject().put("at_ms", System.currentTimeMillis()).put("event", "unnamed_server")
                .put("pids", evidence.unnamedText).put("inventory", identities))
        } catch (_: Exception) {
            // Diagnostics must not prevent recovery.
        }
        recordHeal("shizuku_unnamed_server", evidence.unnamedText)
    }

    @Volatile private var lastCgroupProbed: ShizukuServerIdentity.Present? = null
    private val cgroupMigrationTried = mutableSetOf<ShizukuServerIdentity.Present>()

    /**
     * Item 6: once per newly observed single server, record (read-only probe) whether it shares
     * adbd's cgroup and whether a route out is writable from our position. Migration runs only on a
     * MIGRATABLE verdict, outside an atomic sequence, once per identity, and only when explicitly
     * enabled (default off until the probe has been measured on the device).
     */
    private suspend fun maybeProbeServerCgroup(inventory: ShizukuInventory) {
        val identity = (inventory as? ShizukuInventory.One)?.identity ?: return
        if (identity == lastCgroupProbed) return
        try {
            val surface = preferredShellSurface() ?: return
            val out = execOnSurface(surface, ServerCgroupPlan.PROBE_COMMAND, IDENTITY_TIMEOUT_MS) ?: return
            lastCgroupProbed = identity
            val assessment = ServerCgroupPlan.assess(out?.let(ServerCgroupPlan::parseProbe))
            recordServerCgroup(assessment)
            val enabled = healPrefs.getBoolean(SelfRestartDiagnostics.CGROUP_MIGRATION_ENABLED, false)
            if (assessment.verdict != ServerCgroupVerdict.MIGRATABLE || !enabled || atomicInFlight != null ||
                writeRefusal() != null || !cgroupMigrationTried.add(identity) || !channel.isConnected()
            ) return
            val command = ServerCgroupPlan.buildMigrationCommand(assessment) ?: return
            val result = channel.exec(command, CGROUP_MIGRATION_TIMEOUT_MS)
            val outcome = ServerCgroupPlan.parseMigration(result.stdout)
            try {
                healEvents.append(JSONObject().put("at_ms", System.currentTimeMillis())
                    .put("event", "server_cgroup_migration").put("outcome", outcome.toString()))
            } catch (_: Exception) {
            }
            recordHeal("shizuku_server_cgroup_migration", outcome.toString())
            if (outcome is CgroupMigrationOutcome.Verified) {
                execOnSurface(surface, ServerCgroupPlan.PROBE_COMMAND, IDENTITY_TIMEOUT_MS)
                    ?.let(ServerCgroupPlan::parseProbe)
                    ?.let { recordServerCgroup(ServerCgroupPlan.assess(it)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Server cgroup probe failed: ${e.javaClass.simpleName}")
        }
    }

    private fun recordServerCgroup(assessment: ServerCgroupAssessment) {
        val verdict = assessment.verdict.name.lowercase()
        healPrefs.edit().putString(SelfRestartDiagnostics.SERVER_CGROUP, verdict).apply()
        try {
            healEvents.append(JSONObject().put("at_ms", System.currentTimeMillis()).put("event", "server_cgroup")
                .put("verdict", verdict).put("summary", assessment.summary()))
        } catch (_: Exception) {
        }
        recordHeal("shizuku_server_cgroup", "verdict=$verdict")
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
            // Item 3: one adjudication per probe; Absent/One discard a stale DUPLICATE with evidence.
            adjudicateDuplicate(inventory)
            when (inventory) {
                ShizukuInventory.Unavailable -> {
                    refuse(operation, CoordinatorRefusal.UNAVAILABLE)
                    if (operation == null) reconcileProbeBlindRebind()
                }
                is ShizukuInventory.Multiple -> {
                    refuse(operation, CoordinatorRefusal.DUPLICATE)
                }
                is ShizukuInventory.One -> {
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

    /**
     * Item 3: the single DUPLICATE adjudication point. A held adjudication binds only while ≥2 of its
     * identities are alive in [inventory]; otherwise it is discarded (or re-adjudicated) with evidence.
     */
    private fun adjudicateDuplicate(inventory: ShizukuInventory): DuplicateDecision {
        val decision = DuplicateAdjudication.decide(
            incidentStore.open(), inventory, PROCESS_EPOCH, System.currentTimeMillis(),
        )
        when (decision.verdict) {
            DuplicateVerdict.NONE, DuplicateVerdict.KEEP -> Unit
            DuplicateVerdict.DISCARD -> updateIncident { decision.applyTo(it).copy(observedIdentity = null) }
            else -> updateIncident { decision.applyTo(it) }
        }
        decision.healDetail?.let { recordHeal(it, decision.evidence) }
        return decision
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
        // Item 4: re-accept the live server's binder without regenerating this process first.
        if (tryBinderReaccept(identity)) return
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
            trySelfRestart(replacement = replacement, expectedIdentity = identity)
        } finally {
            confirmedReplacement = null
        }
    }

    /**
     * Item 4: when exactly one identified server is alive and our binder is not attached, provoke the
     * server's delivery to this live process (no-display trampoline activity, started over our own
     * channel) and verify by reception. Budgeted per server identity; a miss falls back to the
     * unchanged deferral / regeneration path.
     */
    private suspend fun tryBinderReaccept(identity: ShizukuServerIdentity.Present): Boolean {
        if (!channel.isConnected() || atomicInFlight != null) return false
        val now = System.currentTimeMillis()
        val stored = BinderReacceptPlan.decode(healPrefs.getString(PREF_REACCEPT_LEDGER, null))
        val decision = BinderReacceptPlan.decide(
            ShizukuInventory.One(identity), ShizukuReadiness.assess().binderState,
            writeRefusal() != null, stored, now,
        )
        if (decision != BinderReacceptPlan.Decision.ATTEMPT) return false
        val ledger = BinderReacceptPlan.ledgerFor(stored, identity).attempted(now)
        healPrefs.edit().putString(PREF_REACCEPT_LEDGER, BinderReacceptPlan.encode(ledger)).commit()
        try {
            channel.exec(BinderReacceptPlan.launchCommand(app.packageName), REACCEPT_LAUNCH_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Binder re-accept launch failed: ${e.javaClass.simpleName}")
        }
        val received = awaitShizukuBinder(BinderReacceptPlan.VERIFY_TIMEOUT_MS, BinderReacceptPlan.VERIFY_POLL_MS)
        recordHeal(if (received) "shizuku_binder_reaccepted" else "shizuku_binder_reaccept_timeout",
            "server_pid=${identity.pid} attempt=${ledger.attempts}")
        if (BinderReacceptPlan.afterVerification(received) != BinderReacceptPlan.ReacceptNextStep.ACCEPTED) return false
        if (incidentStore.open() != null) updateIncident { it.copy(rebind = RecoveryStage.VERIFIED) }
        confirmedReplacement = null
        return true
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
        // Item 3: refuse only while a FRESH inventory still shows the adjudicated duplicates (the
        // gen-147 jam refused with zero live servers because this check was sticky).
        if (existing?.duplicate() != null && adjudicateDuplicate(probeInventory()).refuses) {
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
        // Item 2: start -> pid stability -> (item 4 re-accept) -> regeneration run as ONE detached shell
        // sequence that holds the start flock for its whole life. This process only authorizes each
        // half through one-shot permits; no other recovery actor can act between them.
        // D8: never overwrite an unreconciled attempt that may still be running.
        val pendingAge = System.currentTimeMillis() - healPrefs.getLong(PREF_ATOMIC_AT, 0L)
        if (healPrefs.contains(PREF_ATOMIC_ATTEMPT) && pendingAge in 0 until AtomicRecoveryPlan.SEQUENCE_DEADLINE_MS) {
            return refuse(operation, CoordinatorRefusal.BUSY)
        }
        val attempt = AtomicRecoveryPlan.newAttemptId()
        check(healPrefs.edit().putString(PREF_ATOMIC_ATTEMPT, attempt).putString(PREF_ATOMIC_PROCESS, PROCESS_ID)
            .putLong(PREF_ATOMIC_AT, now).commit()) { "Unable to persist atomic recovery attempt" }
        atomicInFlight = attempt
        atomicStatus = ""
        val permit = newPermit {
            observeAdbGeneration()
            ShizukuReadiness.observeBinder(::advanceCoordinatorGeneration)
            val blocked = writeRefusal(ignoreAttempt = attempt)
            when {
                blocked != null -> false.also { refuse(operation, blocked) }
                pingShizukuBinder() -> false.also { refuse(operation, CoordinatorRefusal.NOT_NEEDED) }
                operation != null -> coordinatorJournal.beginWrite(operation.id, persistDispatch)
                else -> coordinatorJournal.withinGeneration(expectedGeneration, persistDispatch)
            }
        }
        val restart = newPermit {
            // The only point where this sequence can consume the F2 budget: the shell has confirmed a
            // stable single server, the re-accept did not attach, and recreation is now authorized.
            writeRefusal(ignoreAttempt = attempt) == null && !pingShizukuBinder() &&
                AtomicRecoveryPlan.stableIdentity(atomicStatus, attempt) != null &&
                synchronized(this) { claimSelfRestartLocked(System.currentTimeMillis()).claimed }
                    .also { if (it) recordHeal("self_restart_dispatching", "atomic=$attempt") }
        }
        startPermit.set(permit)
        restartPermit.set(restart)
        var outcome: AtomicRecoveryOutcome = AtomicRecoveryOutcome.NotFound
        var verifiedStable = false
        try {
            val result = channel.execGuarded(
                AtomicRecoveryPlan.buildCommand(
                    attempt, app.packageName, AccessibilityServiceSetting.AGENT,
                    listOf(AccessibilityServiceSetting.AGENT_SHORT), healAuthority, permit.token, restart.token,
                ),
                SELF_RESTART_DISPATCH_TIMEOUT_MS,
            ) { !automaticHealingStopped && activeRuns() == 0 && !vdBusy() }
            if (result?.stdout?.contains(AtomicRecoveryPlan.DISPATCHED_MARKER) != true) {
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                recordHeal("shizuku_atomic_dispatch_failed", "attempt=$attempt")
                if (operation != null) {
                    refuse(operation, CoordinatorRefusal.UNAVAILABLE)
                    coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Unknown)
                }
                outcome = AtomicRecoveryOutcome.Aborted("dispatch_failed")
                return
            }
            recordHeal("shizuku_atomic_dispatched", "attempt=$attempt")
            val deadline = SystemClock.elapsedRealtime() + AtomicRecoveryPlan.SEQUENCE_DEADLINE_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                delay(ATOMIC_POLL_MS)
                val status = execOnSurface(WatchdogSurface.CHANNEL, AtomicRecoveryPlan.STATUS_READ_COMMAND,
                    ATOMIC_STATUS_TIMEOUT_MS) ?: continue
                atomicStatus = status
                outcome = AtomicRecoveryPlan.parseStatus(status, attempt)
                if (!verifiedStable) {
                    AtomicRecoveryPlan.stableIdentity(status, attempt)?.let {
                        verifiedStable = onAtomicStable(operation, it)
                    }
                }
                if (outcome.terminal || outcome is AtomicRecoveryOutcome.Regenerating) break
            }
            finishAtomic(operation, outcome, verifiedStable)
        } finally {
            startPermit.compareAndSet(permit, null)
            restartPermit.compareAndSet(restart, null)
            atomicInFlight = null
            // A still-running (deadline passed) sequence is left to reconcileAtomicRecovery.
            if (outcome !is AtomicRecoveryOutcome.InProgress && outcome !is AtomicRecoveryOutcome.NotFound) {
                clearAtomicAttempt()
            }
        }
    }

    /** Item 2, STABLE phase: the coordinator write is verified here (server started, single, stable). */
    private suspend fun onAtomicStable(
        operation: CoordinatorOperation?,
        stable: ShizukuServerIdentity.Present,
    ): Boolean {
        if (probeInventory() != ShizukuInventory.One(stable)) {
            recordHeal("shizuku_atomic_stable_unconfirmed", "server_pid=${stable.pid}")
            return false
        }
        if (operation != null) {
            coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Verified)
            ShizukuReadiness.advanceGeneration(coordinatorJournal.generation)
        } else {
            advanceCoordinatorGeneration()
        }
        healPrefs.edit().remove(PREF_TERMINAL_INSTALL_KEY).remove(PREF_TERMINAL_PROBE_DEADLINE).apply()
        updateIncident {
            it.copy(spawn = RecoveryStage.VERIFIED, observedIdentity = "${stable.pid}:${stable.startTicks}")
        }
        // The sequence spends one re-accept attempt on this identity (item 4 ledger).
        val ledger = BinderReacceptPlan.ledgerFor(
            BinderReacceptPlan.decode(healPrefs.getString(PREF_REACCEPT_LEDGER, null)), stable,
        ).attempted(System.currentTimeMillis())
        healPrefs.edit().putString(PREF_REACCEPT_LEDGER, BinderReacceptPlan.encode(ledger)).apply()
        recordHeal("shizuku_started_atomic", "server_pid=${stable.pid}")
        return true
    }

    private suspend fun finishAtomic(
        operation: CoordinatorOperation?,
        outcome: AtomicRecoveryOutcome,
        verifiedStable: Boolean,
    ) {
        fun fail(reason: CoordinatorRefusal) {
            if (operation != null) {
                // Refusal finalizes only ACCEPTED; an EXECUTING write without verification is UNKNOWN.
                refuse(operation, reason)
                coordinatorJournal.finish(operation.id, CoordinatorWriteResult.Unknown)
            }
        }
        recordHeal("shizuku_atomic_outcome", outcome.toString())
        when (outcome) {
            is AtomicRecoveryOutcome.Accepted -> {
                updateIncident { it.copy(rebind = RecoveryStage.VERIFIED) }
                recordHeal("shizuku_binder_reaccepted_atomic", "server_pid=${outcome.identity.pid}")
                if (!verifiedStable) fail(CoordinatorRefusal.UNAVAILABLE)
            }
            is AtomicRecoveryOutcome.RecreationDenied -> if (!verifiedStable) fail(CoordinatorRefusal.UNAVAILABLE)
            is AtomicRecoveryOutcome.Regenerating, is AtomicRecoveryOutcome.Regenerated -> {
                if (!verifiedStable) fail(CoordinatorRefusal.UNAVAILABLE)
                recordHeal("self_restart_dispatched", "atomic")
                // This process should be stopped by the sequence; surviving the hold means it was not.
                delay(SELF_RESTART_HOLD_MS)
                healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).apply()
                updateIncident { it.copy(recreation = RecoveryStage.UNRESOLVED) }
                SelfRestartLatch.release()
                recordHeal("self_restart_not_executed", "atomic")
            }
            is AtomicRecoveryOutcome.ServerPresent -> {
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                fail(CoordinatorRefusal.NOT_NEEDED)
            }
            AtomicRecoveryOutcome.LockBusy -> {
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                fail(CoordinatorRefusal.BUSY)
            }
            AtomicRecoveryOutcome.StartGuarded -> {
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                fail(CoordinatorRefusal.COOLDOWN)
            }
            AtomicRecoveryOutcome.StartDenied -> {
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                fail(CoordinatorRefusal.UNAUTHORIZED)
            }
            AtomicRecoveryOutcome.RouteGone -> {
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                fail(CoordinatorRefusal.UNAVAILABLE)
            }
            is AtomicRecoveryOutcome.Died -> {
                if (outcome.terminal) {
                    outcome.terminalInstallKey?.let { healPrefs.edit().putString(PREF_TERMINAL_INSTALL_KEY, it).apply() }
                }
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                fail(CoordinatorRefusal.UNAVAILABLE)
            }
            is AtomicRecoveryOutcome.Duplicate -> {
                adjudicateDuplicate(probeInventory())
                fail(CoordinatorRefusal.DUPLICATE)
            }
            else -> {
                // Unstable / Foreign / Aborted / Malformed / NotFound / InProgress past the deadline.
                updateIncident { it.copy(spawn = RecoveryStage.UNRESOLVED) }
                fail(CoordinatorRefusal.UNAVAILABLE)
            }
        }
    }

    private fun clearAtomicAttempt() {
        healPrefs.edit().remove(PREF_ATOMIC_ATTEMPT).remove(PREF_ATOMIC_PROCESS).remove(PREF_ATOMIC_AT).apply()
    }

    /**
     * Item 2, next pass / next process: resolve an attempt whose poll loop did not see a terminal
     * phase (this process was regenerated, or the deadline passed). A sequence that may still be
     * running keeps the in-flight marker so no other actor interleaves with it.
     */
    private suspend fun reconcileAtomicRecovery() {
        val attempt = healPrefs.getString(PREF_ATOMIC_ATTEMPT, null) ?: return
        val age = System.currentTimeMillis() - healPrefs.getLong(PREF_ATOMIC_AT, 0L)
        val young = age in 0 until AtomicRecoveryPlan.SEQUENCE_DEADLINE_MS
        // Past the deadline the marker never outlives an unreadable status (it would refuse every write).
        if (!young) atomicInFlight = null
        val preferred = preferredShellSurface()
        var status = preferred?.let {
            execOnSurface(it, AtomicRecoveryPlan.STATUS_READ_COMMAND, ATOMIC_STATUS_TIMEOUT_MS)
        }
        if (status == null && preferred != WatchdogSurface.CHANNEL && channel.isConnected()) {
            status = execOnSurface(WatchdogSurface.CHANNEL, AtomicRecoveryPlan.STATUS_READ_COMMAND, ATOMIC_STATUS_TIMEOUT_MS)
        }
        if (status == null) {
            // Unreadable: keep the attempt for a later pass, but only hold writes while it may still run.
            atomicInFlight = attempt.takeIf { young }
            return
        }
        val outcome = AtomicRecoveryPlan.parseStatus(status, attempt)
        if (!outcome.terminal && young) {
            atomicInFlight = attempt
            return
        }
        val processChanged = healPrefs.getString(PREF_ATOMIC_PROCESS, null) != PROCESS_ID
        val verdict = AtomicRecoveryPlan.reconcile(outcome, processChanged)
        if (incidentStore.open() != null) {
            updateIncident {
                when (verdict) {
                    AtomicRecoveryReconciliation.RECREATION_VERIFIED,
                    AtomicRecoveryReconciliation.SERVER_ONLY -> it.copy(spawn = RecoveryStage.VERIFIED)
                    AtomicRecoveryReconciliation.RECREATION_UNRESOLVED -> it.copy(recreation = RecoveryStage.UNRESOLVED)
                    AtomicRecoveryReconciliation.REACCEPTED ->
                        it.copy(spawn = RecoveryStage.VERIFIED, rebind = RecoveryStage.VERIFIED)
                    AtomicRecoveryReconciliation.NOTHING_STARTED,
                    AtomicRecoveryReconciliation.START_UNRESOLVED -> it.copy(spawn = RecoveryStage.UNRESOLVED)
                }
            }
        }
        clearAtomicAttempt()
        atomicInFlight = null
        recordHeal("atomic_recovery_reconciled", "$attempt ${verdict.name.lowercase()}")
    }

    private class SelfRestartClaim(val claimed: Boolean, val journal: Job?)

    /**
     * The F2 claim shared by [trySelfRestart] and the atomic sequence's recreation permit (item 2):
     * decide() (incl. the item-1 death class), engage the start latch, persist the dispatch. The
     * budget is consumed only on DISPATCH. Caller holds `synchronized(this)`.
     */
    private fun claimSelfRestartLocked(now: Long): SelfRestartClaim {
        var dispatchJournal: Job? = null
        val history = SelfRestartPlan.parseHistory(healPrefs.getString(SelfRestartDiagnostics.HISTORY, null))
        val incident = selfRestartIncident() ?: SelfRestartIncident(now)
        // Item 1: co-deaths (server died with an adbd restart) are charged to their own per-adbd-epoch
        // cap, never to the F2 incident count or the 24h backstop.
        val death = SelfRestartDiagnostics.readDeathClassification(healPrefs)
        // A co-death without an adbd epoch cannot be charged to its own cap: fail safe to F2 budget.
        val deathClass = CoDeathPolicy.applicableClass(death, incident.startedAtWallMs)
            .takeUnless { it == ShizukuDeathClass.CO_DEATH && death?.adbdEpoch == null }
            ?: ShizukuDeathClass.UNKNOWN
        val coDeath = deathClass == ShizukuDeathClass.CO_DEATH
        val coHistory = CoDeathHistory.parse(healPrefs.getString(SelfRestartDiagnostics.CODEATH_HISTORY, null))
        val epoch = death?.adbdEpoch.takeIf { coDeath }
        val epochCount = CoDeathHistory.countForEpoch(coHistory, epoch)
        val coRecent = CoDeathHistory.recent(coHistory, now).size
        val deathLinked = death != null &&
            death.deathDetectedAtWallMs >= incident.startedAtWallMs - CoDeathPolicy.INCIDENT_LINK_SLACK_MS
        var decision = SelfRestartPlan.decide(
            activeRuns = activeRuns(),
            vdBusy = vdBusy(),
            adbConnected = channel.isConnected(),
            nowWallMs = now,
            historyWallMs = history,
            incident = incident,
            deathClass = deathClass,
            coDeathEpochDispatches = epochCount,
            coDeathRecent24h = coRecent,
        )
        if (decision == SelfRestartDecision.SKIP_ADB &&
            channel.confirmedTrustLoss()?.isReusable(now, channel.trustProbePort()) == true
        ) {
            decision = SelfRestartDecision.SKIP_ADB_TRUST_LOSS_STRANDED
        }
        // Atomically re-confirm idleness and refuse new session starts until this process dies.
        if (decision == SelfRestartDecision.DISPATCH && !engageRestartLatch(SELF_RESTART_HOLD_MS)) {
            decision = SelfRestartDecision.SKIP_ACTIVE_RUNS
        }
        val recent = SelfRestartPlan.recentHistory(history, now)
        if (decision != SelfRestartDecision.DISPATCH) {
            try {
                val editor = healPrefs.edit()
                SelfRestartDiagnostics.writeDecision(editor, decision, now)
                if (!synchronized(healPrefs) { editor.commit() }) {
                    Log.w(TAG, "Failed to persist restart decision: ${decision.name}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stamp restart decision: ${e.javaClass.simpleName}")
            }
            appendSelfRestartDecision(decision, now, incident.attempts, recent.size,
                deathClass, death, deathLinked, epoch, epochCount, coRecent)
            if (decision == SelfRestartDecision.SKIP_INTERVAL || decision == SelfRestartDecision.SKIP_BUDGET ||
                decision == SelfRestartDecision.SKIP_CODEATH_BUDGET
            ) {
                val deadline = when (decision) {
                    SelfRestartDecision.SKIP_INTERVAL ->
                        checkNotNull(incident.lastDispatchWallMs) + SelfRestartPlan.MIN_INTERVAL_MS
                    SelfRestartDecision.SKIP_CODEATH_BUDGET ->
                        recoveryDeadline(coHistory.map { it.atWallMs }, now, 0,
                            CoDeathPolicy.MAX_CODEATH_PER_DAY, SelfRestartPlan.DAY_MS)
                    else -> recoveryDeadline(history, now, 0, SelfRestartPlan.MAX_PER_DAY, SelfRestartPlan.DAY_MS)
                }
                updateIncident { it.copy(rebind = RecoveryStage.UNRESOLVED, recreation = RecoveryStage.DEFERRED,
                    nextRebindAtMs = 0, nextRestartAtMs = deadline) }
            }
            recordHeal("self_restart_skipped_${decision.code}")
            return SelfRestartClaim(false, null)
        }
        // Persist before dispatch: this process will not survive a successful restart.
        val attempted = if (coDeath) incident.coDeathDispatched(now) else incident.dispatched(now)
        try {
            val editor = healPrefs.edit()
                .putSelfRestartIncident(attempted)
                .putLong(PREF_SELF_RESTART_PENDING_AT, now)
            if (coDeath) {
                editor.putString(SelfRestartDiagnostics.CODEATH_HISTORY,
                    CoDeathHistory.append(coHistory, now, checkNotNull(epoch)))
            } else {
                editor.putString(SelfRestartDiagnostics.HISTORY, SelfRestartPlan.appendHistory(history, now))
            }
            editor
                .putString(PREF_SELF_RESTART_PROCESS, PROCESS_ID)
            SelfRestartDiagnostics.writeDecision(editor, decision, now)
            if (!synchronized(healPrefs) { editor.commit() }) {
                SelfRestartLatch.release()
                return SelfRestartClaim(false, null)
            }
            dispatchJournal = appendSelfRestartDecision(decision, now, attempted.attempts,
                recent.size + if (coDeath) 0 else 1, deathClass, death, deathLinked, epoch,
                epochCount + if (coDeath) 1 else 0, coRecent + if (coDeath) 1 else 0)
            updateIncident { it.copy(rebind = RecoveryStage.UNRESOLVED, recreation = RecoveryStage.DISPATCHED,
                nextRebindAtMs = 0, nextRestartAtMs = 0) }
        } catch (e: Exception) {
            SelfRestartLatch.release()
            healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).commit()
            throw e
        }
        probeBlindRebind.reset()
        return SelfRestartClaim(true, dispatchJournal)
    }

    /** H-3: the detached force-stop + accessibility rebind sequence, under strict gates. */
    private suspend fun trySelfRestart(
        probeBlind: Boolean = false,
        replacement: LiveServerRebindTiming.Replacement? = null,
        // D2: the live-server path names the server it saw; the locked script regenerates only
        // while exactly that server is the single one under the start lock.
        expectedIdentity: ShizukuServerIdentity.Present? = null,
    ) {
        // The coordinator owns both automatic and watchdog-requested restart decisions.
        var dispatchJournal: Job? = null
        val claimed = synchronized(this) {
            if (writeRefusal() != null || atomicInFlight != null ||
                ShizukuReadiness.assess().binderState == ShizukuBinderState.ATTACHED ||
                (replacement != null && (confirmedReplacement !== replacement || !binderUnavailable()))
            ) return@synchronized false
            val now = System.currentTimeMillis()
            if (incidentStore.open()?.restartDue(now) == false ||
                (probeBlind && !probeBlindRebind.observe(SystemClock.elapsedRealtime(), binderUnavailable()))
            ) return@synchronized false
            val claim = claimSelfRestartLocked(now)
            dispatchJournal = claim.journal
            claim.claimed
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
            dispatchSelfRestart(permit.token, expectedIdentity)
        } finally {
            restartPermit.compareAndSet(permit, null)
            SelfRestartLatch.release()
        }
    }

    private suspend fun dispatchSelfRestart(permitToken: String, expectedIdentity: ShizukuServerIdentity.Present?) {
        val attemptId = AtomicRecoveryPlan.newAttemptId()
        val result = try {
            // Item 2: the plain regeneration also runs under the start flock, so it can never
            // interleave with a server start by any actor.
            channel.execGuarded(
                AtomicRecoveryPlan.buildLockedSelfRestartCommand(
                    attemptId,
                    app.packageName,
                    AccessibilityServiceSetting.AGENT,
                    listOf(AccessibilityServiceSetting.AGENT_SHORT),
                    healAuthority,
                    permitToken,
                    expectedIdentity,
                ),
                SELF_RESTART_DISPATCH_TIMEOUT_MS,
            ) { !automaticHealingStopped && activeRuns() == 0 && !vdBusy() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Self restart dispatch failed: ${e.javaClass.simpleName}")
            null
        }
        if (result?.stdout?.contains(AtomicRecoveryPlan.DISPATCHED_MARKER) == true) {
            recordHeal("self_restart_dispatched")
            // Keep holding the heal gate (VD starts are deferred) and the start latch until the
            // detached sequence stops this process. Reaching the end means it did not.
            delay(SELF_RESTART_HOLD_MS)
            healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).apply()
            updateIncident { it.copy(recreation = RecoveryStage.UNRESOLVED) }
            journalLockedRestartRefusal(attemptId)
        } else {
            healPrefs.edit().remove(PREF_SELF_RESTART_PENDING_AT).apply()
            updateIncident { it.copy(recreation = RecoveryStage.UNRESOLVED) }
            recordHeal(if (result == null) "self_restart_aborted" else "self_restart_dispatch_failed")
        }
    }

    /**
     * D2: the locked regeneration did not stop this process. Read its status file to tell a
     * deliberate refusal under the lock (no server / several servers / identity changed) from a
     * plain non-execution, and journal which.
     */
    private suspend fun journalLockedRestartRefusal(attemptId: String) {
        val status = execOnSurface(WatchdogSurface.CHANNEL, AtomicRecoveryPlan.STATUS_READ_COMMAND,
            ATOMIC_STATUS_TIMEOUT_MS)
        when (val outcome = status?.let { AtomicRecoveryPlan.parseStatus(it, attemptId) }) {
            is AtomicRecoveryOutcome.ServerAbsent ->
                recordHeal("self_restart_refused_server_absent", "attempt=$attemptId")
            is AtomicRecoveryOutcome.ServerMultiple -> {
                recordHeal("self_restart_refused_server_multiple",
                    "attempt=$attemptId pids=${outcome.pids.joinToString(",")}")
                adjudicateDuplicate(probeInventory())
            }
            is AtomicRecoveryOutcome.IdentityChanged -> recordHeal("self_restart_refused_identity_changed",
                "attempt=$attemptId expected=${outcome.expected?.let { "${it.pid}:${it.startTicks}" }} " +
                    "observed=${outcome.observed?.let { "${it.pid}:${it.startTicks}" }}")
            else -> recordHeal("self_restart_not_executed", "attempt=$attemptId")
        }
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
        val result = withTimeoutOrNull(SETTINGS_TIMEOUT_MS) { channel.exec(READ_SERVICES, SETTINGS_TIMEOUT_MS) }
            ?: throw IOException("Timed out reading enabled services")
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
        return withTimeoutOrNull(SETTINGS_TIMEOUT_MS) { channel.exec(command, SETTINGS_TIMEOUT_MS).exitCode == 0 } == true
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
            if (!automaticHealingStopped && channel.paired && !channel.isConnected() &&
                boundedBinderCall { pingShizukuBinder() } == false
            ) {
                channel.diagnoseStrandedTrustLoss()?.let {
                    val decision = SelfRestartDecision.SKIP_ADB_TRUST_LOSS_STRANDED
                    val editor = healPrefs.edit()
                    SelfRestartDiagnostics.writeDecision(editor, decision, System.currentTimeMillis())
                    synchronized(healPrefs) { editor.apply() }
                    recordHeal(decision.code, it.evidence)
                    runCatching {
                        healEvents.append(JSONObject()
                            .put("at_ms", it.confirmedAtMs)
                            .put("decision", decision.name)
                            .put("reason_code", decision.code)
                            .put("evidence", it.evidence))
                    }
                }
            }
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
        private const val BINDER_PROBE_MS = 3_000L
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
        /** Item 3: "<pid>:<startTicks>" of this process; null when /proc/self/stat is unreadable. */
        internal val PROCESS_EPOCH: String? by lazy { ProcessEpoch.current() }
        private fun ownerAlive(epoch: String): Boolean = ProcessEpoch.isAlive(epoch, ProcessEpoch::procStat)
        private const val WATCHDOG_LAUNCH_TIMEOUT_MS = 30_000L
        private const val WATCHDOG_PROBE_TIMEOUT_MS = 5_000L
        private const val WITNESS_PROBE_TIMEOUT_MS = 5_000L
        private const val DEATH_LOGCAT_TIMEOUT_MS = 7_000L
        private const val DEATH_HARVEST_TIMEOUT_MS = 45_000L
        private const val ADB_HOST_SPOOL_INTERVAL_MS = 60_000L
        private const val CGROUP_MIGRATION_TIMEOUT_MS = 15_000L
        private const val PREF_ATOMIC_ATTEMPT = "atomicRecoveryAttempt"
        private const val PREF_ATOMIC_PROCESS = "atomicRecoveryProcess"
        private const val PREF_ATOMIC_AT = "atomicRecoveryAt"
        private const val PREF_REACCEPT_LEDGER = "binderReacceptLedger"
        private const val ATOMIC_POLL_MS = 1_000L
        private const val ATOMIC_STATUS_TIMEOUT_MS = 5_000L
        private const val REACCEPT_LAUNCH_TIMEOUT_MS = 5_000L
        private const val ADB_HOST_SPOOL_TIMEOUT_MS = 14_000L
        private const val DEATH_STAGE_TIMEOUT_MS = 10_000L
        private const val DEATH_SNAPSHOT_DEDUPE_MS = 180_000L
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

internal suspend fun sampleDeathLogcatSpool(
    preferred: WatchdogSurface?,
    channelConnected: () -> Boolean,
    read: suspend (WatchdogSurface) -> String?,
    record: (String) -> Unit,
): String {
    val surface = preferred ?: return "unavailable"
    val output = read(surface)
        ?: if (surface == WatchdogSurface.SHIZUKU && channelConnected()) {
            read(WatchdogSurface.CHANNEL)
        } else {
            null
        }
    if (output == null) return "unavailable"
    record(output)
    return "recorded"
}
