package ai.closepaw.platform.virtualdisplay

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Display
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What [LockedScreenHold] needs from the phone. */
internal interface LockedScreenDevice {
    /** The phone is locked with its credential. Unknown must be false: nothing is held then. */
    fun isLocked(): Boolean
    fun isInteractive(): Boolean
    fun isPanelOn(): Boolean
    /** A call or an alarm wants the user, who must be able to see the screen. */
    fun isCallingUser(): Boolean
    /** Keeps an awake phone awake; must not wake it. Ends by itself after a fixed time. */
    fun holdAwake(): Boolean
    fun releaseHold()
    fun wake(): Boolean
    fun sleep(): Boolean
    /** Powers only the main panel down; the phone stays awake. */
    fun panelOff(): Boolean
    /** Gives the main panel back to the system. */
    fun panelReset(): Boolean
    /** Calls [onChange] when the screen, the lock or the main panel may have changed. */
    fun watch(onChange: () -> Unit): () -> Unit
}

/**
 * Keeps a VD that shares the main screen's power group usable while the phone is locked and dark.
 *
 * Such a VD sleeps whenever the phone sleeps, so the phone is kept awake with its panel powered
 * off. This happens only while the phone is already locked: an unlocked phone is never held awake
 * (its screen timeout and auto-lock stay as they are), and the keyguard is never touched.
 *
 * - The user unlocks: the panel is given back and the hold ends at once.
 * - The phone goes to sleep during a hold (power button, or the hold's own time limit): the hold
 *   ends and does not start again until the screen has been on, so the button always wins.
 * - A call comes in or an alarm goes off: the panel is given back, with the phone left awake.
 * - The panel cannot be kept dark: the phone is put back to sleep and the VD sleeps as before.
 */
internal class LockedScreenHold(
        private val device: LockedScreenDevice,
        private val scope: CoroutineScope,
        private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    private class Run {
        val pokes = Channel<Unit>(Channel.CONFLATED)
        val settled = CompletableDeferred<Unit>()
        @Volatile var closing = false
    }

    private var run: Run? = null

    // Confined to the active run's loop.
    private var holding = false
    private var standDown = false
    private var relights = 0
    private var darkSteps = 0

    /** Starts watching; returns once a phone that is already locked and dark is ready for the VD. */
    suspend fun start() {
        val current = synchronized(this) {
            run?.close()
            Run().also { next ->
                run = next
                synchronized(lastJob) {
                    val previous = lastJob.get()
                    lastJob.set(scope.launch {
                        // The clean-up of an earlier hold ends with the phone asleep.
                        withTimeoutOrNull(CLEAN_UP_WAIT_MS) { previous?.join() }
                        loop(next)
                    })
                }
            }
        }
        withTimeoutOrNull(START_WAIT_MS) { current.settled.await() }
    }

    /** Ends the hold. Returns immediately; a following [start] waits for the clean-up. */
    fun stop() = synchronized(this) { run?.close() ?: Unit }

    private fun Run.close() {
        closing = true
        pokes.trySend(Unit)
    }

    private suspend fun loop(run: Run) {
        holding = false
        standDown = false
        var unwatch: () -> Unit = {}
        try {
            unwatch = device.watch { run.pokes.trySend(Unit) }
            while (!run.closing) {
                step(run)
                run.settled.complete(Unit)
                withTimeoutOrNull(TICK_MS) { run.pokes.receive() }
            }
        } catch (e: Exception) {
            log("Locked-screen hold failed: ${e.javaClass.simpleName}")
        } finally {
            run.settled.complete(Unit)
            unwatch()
            if (holding) end()
        }
    }

    private suspend fun step(run: Run) {
        val locked = device.isLocked()
        val interactive = device.isInteractive()
        if (!holding) {
            if (interactive) standDown = false
            else if (locked && !standDown && !device.isCallingUser()) begin(run)
            return
        }
        when {
            !locked -> end()
            device.isCallingUser() -> {
                standDown = true
                end(giveBack = true)
            }
            !interactive -> {
                standDown = true
                end()
            }
            !device.isPanelOn() -> if (++darkSteps >= DARK_STEPS_TO_FORGET) relights = 0
            else -> {
                darkSteps = 0
                // A brightness update of the system powers the panel up again.
                if (++relights > MAX_RELIGHTS) giveUp("main panel does not stay off") else darken()
            }
        }
    }

    private suspend fun begin(run: Run) {
        relights = 0
        darkSteps = 0
        holding = device.holdAwake()
        if (!holding) return
        if (!device.wake()) return giveUp("the phone could not be woken")
        // Powering the panel off before the system has finished powering it up would be undone.
        var waited = 0L
        while (!device.isPanelOn() && waited < PANEL_WAIT_MS) {
            delay(PANEL_POLL_MS)
            waited += PANEL_POLL_MS
        }
        delay(PANEL_SETTLE_MS)
        if (run.closing) return
        darken()
        if (holding) log("Phone is locked: kept awake with the main panel off")
    }

    private fun darken() {
        // Never blank the screen of a phone the user has just unlocked.
        if (!device.isLocked() || device.isCallingUser()) return end(giveBack = true)
        if (!device.panelOff()) giveUp("the main panel could not be powered off")
    }

    private fun giveUp(reason: String) {
        log("Locked-screen hold given up: $reason")
        standDown = true
        end()
    }

    private fun end(giveBack: Boolean = false) {
        holding = false
        try {
            when {
                giveBack || !device.isLocked() || device.isCallingUser() -> device.panelReset()
                // Straight back to sleep: waiting for the timeout would light the lock screen.
                device.isInteractive() -> device.sleep()
            }
        } finally {
            device.releaseHold()
        }
        log("Locked-screen hold ended")
    }

    internal companion object {
        private const val TAG = "LockedScreenHold"
        const val TICK_MS = 2_000L
        const val START_WAIT_MS = 8_000L
        const val PANEL_WAIT_MS = 1_500L
        const val PANEL_POLL_MS = 50L
        const val PANEL_SETTLE_MS = 300L
        const val CLEAN_UP_WAIT_MS = 4_000L
        const val MAX_RELIGHTS = 20
        /** After about this many dark ticks in a row, earlier relights no longer count. */
        const val DARK_STEPS_TO_FORGET = 15

        /** Newest loop of any session: a new session's display is held only after the old clean-up. */
        private val lastJob = AtomicReference<Job?>()
    }
}

/** [LockedScreenDevice] over the public managers and the Shizuku shell. */
internal class AndroidLockedScreenDevice(
        private val context: Context,
        private val shell: (String) -> Boolean,
) : LockedScreenDevice {
    private val keyguard by lazy { context.getSystemService(KeyguardManager::class.java) }
    private val power by lazy { context.getSystemService(PowerManager::class.java) }
    private val displays by lazy { context.getSystemService(DisplayManager::class.java) }
    private val audio by lazy { context.getSystemService(AudioManager::class.java) }
    private var lock: PowerManager.WakeLock? = null

    override fun isLocked(): Boolean = keyguard?.let { it.isDeviceLocked && it.isKeyguardLocked } ?: false

    override fun isInteractive(): Boolean = power?.isInteractive ?: true

    override fun isPanelOn(): Boolean = displays?.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON

    override fun isCallingUser(): Boolean {
        val manager = audio ?: return false
        return manager.mode != AudioManager.MODE_NORMAL ||
                manager.activePlaybackConfigurations.any { it.audioAttributes.usage in CALLING_USAGES }
    }

    override fun holdAwake(): Boolean {
        val manager = power ?: return false
        // Bright, not dim: the step to dim is a brightness update, which lights the panel again.
        @Suppress("DEPRECATION")
        lock = manager.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "closepaw:locked-vd").apply {
            setReferenceCounted(false)
            acquire(MAX_HOLD_MS)
        }
        return true
    }

    override fun releaseHold() {
        lock?.release()
        lock = null
    }

    override fun wake(): Boolean = shell("input keyevent KEYCODE_WAKEUP")
    override fun sleep(): Boolean = shell("input keyevent KEYCODE_SLEEP")
    override fun panelOff(): Boolean = shell("cmd display power-off ${Display.DEFAULT_DISPLAY}")
    override fun panelReset(): Boolean = shell("cmd display power-reset ${Display.DEFAULT_DISPLAY}")

    override fun watch(onChange: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onChange()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) onChange()
            }
        }
        displays?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        return {
            displays?.unregisterDisplayListener(listener)
            context.unregisterReceiver(receiver)
        }
    }

    private companion object {
        /** Bounds the battery cost of a session that is never closed. */
        const val MAX_HOLD_MS = 60 * 60 * 1_000L

        val CALLING_USAGES = setOf(AudioAttributes.USAGE_ALARM, AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
    }
}
