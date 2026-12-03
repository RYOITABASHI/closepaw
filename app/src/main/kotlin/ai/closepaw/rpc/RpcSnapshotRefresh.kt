package ai.closepaw.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Periodic re-read of the device snapshot that heartbeats report
 * (`local_adb_state`, `executor_state`, `wireless_debugging_state`) and the
 * write gate consults (`safetyKnown`).
 *
 * Before this, the runtime refreshed the snapshot only at start, on a new
 * epoch's welcome and around requests, so an idle channel kept reporting
 * whatever it saw at welcome. Field case 2026-12-03: epoch 35 was welcomed
 * at 17:14:51, seconds after a reboot and before accessibility and the
 * maintenance worker were up; heartbeats carried DEGRADED / UNAVAILABLE for
 * ~27 minutes while the local ADB channel was in fact connected, until a
 * read request at 17:41:18 refreshed it to AUTHENTICATED / IDLE.
 */
internal object RpcSnapshotRefresh {
    /**
     * Heartbeats go out every 40.5–49.5 s ([RpcTiming.heartbeat]); at this
     * period every heartbeat carries state at most this old, and a state
     * transition reaches the receiver within one heartbeat of the refresh
     * that observes it.
     */
    const val INTERVAL_MS = 15_000L

    /**
     * Calls [refresh] every [intervalMs] until cancelled. A failing refresh
     * never ends the loop: the next period simply tries again.
     */
    suspend fun loop(intervalMs: Long = INTERVAL_MS, refresh: suspend () -> Unit): Nothing {
        while (true) {
            delay(intervalMs)
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep the previous snapshot; retry next period.
            }
        }
    }
}
