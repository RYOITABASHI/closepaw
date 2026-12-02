package ai.closepaw.rpc

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The residency layer's own periodic driver (design F1).
 *
 * Before this driver existed, [RpcResidency.sync] was re-evaluated only
 * by event-driven triggers owned by other components (the accessibility
 * service's bind, the resident foreground service's watchdog, manifest
 * receivers), and both periodic paths hung off another component's
 * residency. A process born before the first unlock (BFU) whose triggers
 * were then dropped — a foreground-service promotion failure, a missed
 * broadcast, a frozen process — had no path left that would ever create
 * the connection manager, and the unlock poke could not substitute:
 * [RpcResidency.requestReconnect] is a no-op while no manager exists.
 *
 * The driver makes re-evaluation the RPC layer's own responsibility: it
 * runs [pass] immediately on start and then every [intervalMs], for as
 * long as the process lives, regardless of whether a manager exists yet
 * or what any other subsystem's state is. Starting is idempotent —
 * every process entry point (application, accessibility service,
 * recovery service) may call [ensureStarted]; only the first call wins.
 * A failing pass never stops the drive: the next pass is the retry.
 */
internal class RpcResidencyDriver(
    private val intervalMs: Long = INTERVAL_MS,
    private val pass: () -> Unit,
) {
    private val started = AtomicBoolean(false)

    @Volatile
    private var job: Job? = null

    /** Starts the drive loop on [scope]; true only for the call that started it. */
    fun ensureStarted(scope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        job = scope.launch {
            while (isActive) {
                runCatching { pass() }
                delay(intervalMs)
            }
        }
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
        started.set(false)
    }

    companion object {
        const val INTERVAL_MS = 30_000L
    }
}
