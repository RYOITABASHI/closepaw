package ai.closepaw.app

import ai.closepaw.mcp.McpSettingsStore
import ai.closepaw.util.EventJournal
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun recordBootEvent(context: Context, action: String, event: String, error: String? = null): Job {
    val app = context.applicationContext
    return EventJournal { app.createDeviceProtectedStorageContext().filesDir.resolve("boot-events.jsonl") }
        .append(JSONObject().apply {
            put("event", event)
            put("action", action)
            put("uptime_ms", SystemClock.elapsedRealtime())
            put("timestamp_ms", System.currentTimeMillis())
            if (error != null) put("error", error)
        })
}

class McpRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_USER_UNLOCKED) return
        val app = context.applicationContext
        // Design F2: USER_UNLOCKED is never consumed by a successful
        // start issuance. ensureStarted returns true when the start was
        // merely issued, but the resident service's runtime unlock
        // receiver is registered in its onCreate and cannot observe the
        // very broadcast that started it (a delivered broadcast is not
        // redelivered) — returning here could skip the only residency
        // sync this unlock ever triggers, leaving a BFU-born process
        // without a connection manager indefinitely. For the unlock,
        // issue the start and always run the fallback below as well;
        // sync is idempotent, so the overlap is harmless.
        val receivedRecord = recordBootEvent(app, action, "received")
        var startRecord: Job? = null
        val consumed = McpRecoveryService.ensureStarted(app, action, refresh = true) { event, error ->
            startRecord = recordBootEvent(app, action, event, error)
        } && action != Intent.ACTION_USER_UNLOCKED

        // Keep the broadcast alive until its journal records have reached disk.
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (consumed) return@launch
                McpServerController.sync(app)
                McpServerController.checkRecovery()
                if (action == Intent.ACTION_USER_UNLOCKED) {
                    // The resident service's own unlock receiver covers
                    // the already-running case; this fallback covers a
                    // cold process woken by the broadcast itself.
                    runCatching { ai.closepaw.rpc.RpcResidency.requestReconnect("user_unlocked") }
                }
            } catch (e: Exception) {
                Log.w("ClosePawMcpAudit", "MCP broadcast recovery failed ($action)", e)
            } finally {
                try {
                    receivedRecord.join()
                    startRecord?.join()
                } finally {
                    pending.finish()
                }
            }
        }
    }
}

class McpRecoveryService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchdog: Job? = null

    /**
     * USER_UNLOCKED is the trigger that proves credential-encrypted
     * storage is reachable again. A process born before the first unlock
     * (BFU) can hold an RPC connection manager parked by a BFU-era auth
     * failure; on unlock, sync residency (creating the manager if the
     * endpoint was never started) and poke an explicit reconnect so the
     * channel recovers without a process restart.
     */
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_UNLOCKED) return
            scope.launch {
                try {
                    McpServerController.sync(applicationContext)
                    ai.closepaw.rpc.RpcResidency.requestReconnect("user_unlocked")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "MCP unlock recovery failed", e)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Design F1: start the RPC residency layer's own periodic
        // driver (idempotent; the application and the accessibility
        // service start it too).
        ai.closepaw.rpc.RpcResidency.ensureDriver(applicationContext)
        runCatching { registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED)) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val source = if (intent == null) "sticky_restart" else intent.action ?: "unspecified"
        if (!McpSettingsStore(this).isEnabled()) {
            recordBootEvent(this, source, "promotion_skipped_mcp_disabled")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val manager = checkNotNull(getSystemService(NotificationManager::class.java))
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "MCP service", NotificationManager.IMPORTANCE_LOW))
            startForeground(7414, Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("ClosePaw MCP")
                .setContentText("MCP listener and recovery are enabled")
                .setOngoing(true)
                .build())
            startFailure = null
        } catch (e: RuntimeException) {
            startFailure = e.javaClass.simpleName
            recordBootEvent(this, source, "promotion_failed", e.javaClass.simpleName)
            Log.w(TAG, "MCP foreground promotion failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        resident = true
        recordBootEvent(this, source, "promotion_succeeded")
        Log.i(TAG, "MCP resident start source=$source")
        if (watchdog?.isActive != true) {
            watchdog = scope.launch {
                while (true) {
                    try {
                        McpServerController.sync(applicationContext)
                        McpServerController.checkRecovery()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "MCP resident check failed", e)
                    }
                    delay(CHECK_INTERVAL_MS)
                }
            }
        } else {
            scope.launch { McpServerController.checkRecovery() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        resident = false
        runCatching { unregisterReceiver(unlockReceiver) }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ClosePawMcpAudit"
        private const val CHANNEL = "closepaw_mcp_residency"
        internal const val CHECK_INTERVAL_MS = 30_000L

        @Volatile internal var resident = false
            private set
        @Volatile internal var startFailure: String? = null
            private set

        internal fun ensureStarted(
            context: Context,
            reason: String,
            refresh: Boolean = false,
            record: ((event: String, error: String?) -> Unit)? = null,
        ): Boolean {
            if (resident && !refresh) return true
            if (!McpSettingsStore(context).isEnabled()) {
                record?.invoke("start_skipped_mcp_disabled", null)
                return true
            }
            val component = try {
                context.startForegroundService(Intent(context, McpRecoveryService::class.java).setAction(reason))
            } catch (e: RuntimeException) {
                startFailure = e.javaClass.simpleName
                Log.w(TAG, "MCP resident start failed ($reason)", e)
                record?.invoke("start_request_failed", e.javaClass.simpleName)
                return false
            }
            if (component == null) {
                record?.invoke("start_request_failed", "service_not_found")
            } else {
                record?.invoke("start_request_succeeded", null)
            }
            return true
        }
    }
}
