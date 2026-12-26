package ai.closepaw.platform.virtualdisplay

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.SurfaceView
import android.view.accessibility.AccessibilityWindowInfo
import ai.closepaw.adb.AdbShellChannel
import ai.closepaw.app.ShizukuAdmission
import ai.closepaw.app.ShizukuReadiness
import ai.closepaw.model.ScreenSnapshot
import ai.closepaw.model.ScreenSnapshotDebug
import ai.closepaw.platform.ActionResult
import ai.closepaw.platform.AndroidPlatform
import ai.closepaw.platform.AppInfo
import ai.closepaw.platform.DisplayInfo
import ai.closepaw.platform.NodeActionPerformer
import ai.closepaw.platform.UIAction
import ai.closepaw.protocol.SessionConfig
import ai.closepaw.trace.TraceRecorder
import ai.closepaw.ui.overlay.visualizer.ActionVisualizerManager
import ai.closepaw.util.recycleCompat
import java.io.IOException
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * The Shizuku heal claims this gate before diagnosing and holds it until the heal completes.
 * VD activation waits for the heal and marks itself in flight while it creates a display.
 * This keeps heal dispatch and VD creation from overlapping. The heal dispatch guard treats
 * an in-flight activation like a live session.
 */
internal object ShizukuHealGate {
    @Volatile var healInFlight = false
        private set
    @Volatile var vdActivationInFlight = false
        private set

    private val lock = Any()
    private var vdActivations = 0

    fun tryClaimHeal(): Boolean = synchronized(lock) {
        if (healInFlight || vdActivationInFlight) return false
        healInFlight = true
        true
    }

    fun releaseHeal() {
        synchronized(lock) { healInFlight = false }
    }

    fun beginVdActivation() {
        synchronized(lock) {
            vdActivations++
            vdActivationInFlight = true
        }
    }

    fun endVdActivation() {
        synchronized(lock) {
            vdActivations--
            vdActivationInFlight = vdActivations > 0
        }
    }

    suspend fun awaitHealIdle(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (healInFlight) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            delay(minOf(remaining, 50L))
        }
        return true
    }
}

/**
 * VIRTUAL_DISPLAY_FLAG_OWN_FOCUS (1 shl 14) | VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED
 * (1 shl 16): hidden, API 34+, both require VIRTUAL_DISPLAY_FLAG_TRUSTED (and STEAL_TOP_FOCUS_
 * DISABLED requires OWN_FOCUS). Without them only the top-focused display has a focused window
 * (per-display focus is off on phones): every launch / injected tap on the VD moves it to the
 * top, display 0 loses window focus, and the user's own display-0 app loses its IME connection
 * (build 61, defect 1). With them the VD keeps its own focused window (agent key events still
 * reach it) and never becomes the top-focused display, so the IME stays with display 0.
 */
internal const val VD_FOCUS_ISOLATION_FLAGS = (1 shl 14) or (1 shl 16)

/**
 * Optional creation flags for the VD (requested fail-open, see [createWithOptionalFlags]):
 * the focus-isolation flags on API 34+ for background runs that must leave the user's display-0
 * keyboard alone ([backgroundRun] = Shelly runs, SessionConfig.preserveMainDisplayTasks, and the
 * save-draft routine, SessionConfig.isolateFocus); 0
 * otherwise, so API 31-33 and foreground (MainActivity) sessions create the VD exactly as before.
 * Foreground sessions are excluded because a VD that can never take top focus cannot get an IME
 * for viewer takeover typing, their main takeover path.
 */
internal fun vdOptionalDisplayFlags(sdkInt: Int, backgroundRun: Boolean): Int =
        if (backgroundRun && sdkInt >= 34) VD_FOCUS_ISOLATION_FLAGS else 0

/**
 * VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED (1 shl 12): hidden, API 33+, needs OWN_DISPLAY_GROUP and the
 * ADD_ALWAYS_UNLOCKED_DISPLAY permission (held by the shell). The keyguard is not applied to the
 * VD, so its apps stay resumed and readable while the phone is locked. The phone's own lock is not
 * dismissed or weakened. The main screen still needs the owner's unlock.
 */
internal const val VD_ALWAYS_UNLOCKED_FLAG = 1 shl 12

internal fun vdAlwaysUnlockedFlag(sdkInt: Int): Int = if (sdkInt >= 33) VD_ALWAYS_UNLOCKED_FLAG else 0

/** Main-screen states in which nobody can see it (off, or the always-on clock). */
internal fun isMainScreenDark(state: Int?): Boolean =
        state == Display.STATE_OFF || state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND

/**
 * AndroidPlatform running on a session-owned virtual display.
 *
 * Lifecycle is serialized through [VdLifecycleArbiter]: start/stop take exclusive access,
 * captureScreen/performAction run under a shared Running lease. Binder death transitions
 * the platform to Broken and clears cached proxies.
 */
class VirtualDisplayPlatform(
        private val service: AccessibilityService,
        private val shizuku: ShizukuClient,
        private val config: VirtualDisplayConfig,
        private val sessionConfig: SessionConfig,
        private val traceRecorder: TraceRecorder,
        private val visualizer: ActionVisualizerManager? = null,
        private val isPackageBlocked: (String?) -> Boolean = { false },
        private val externalDriver: Boolean = false,
        private val isDispatchCancelled: (() -> Boolean)? = null,
) : AndroidPlatform {

    override val mode: ai.closepaw.protocol.PlatformMode = ai.closepaw.protocol.PlatformMode.VIRTUAL_DISPLAY

    companion object {
        private const val TAG = "VirtualDisplayPlatform"

        private val registryLock = Any()
        private val instances = WeakHashMap<VirtualDisplayPlatform, Unit>()

        private fun platforms() = synchronized(registryLock) { instances.keys.toList() }

        internal fun registeredTaskCount() = platforms().sumOf { it.taskTracker.count }

        internal suspend fun trimRunningTasks() {
            for (platform in platforms()) {
                if (platform.taskTracker.count == 0 || platform.keepTasksOnStop) continue
                try {
                    platform.arbiter.withRunningLease { running ->
                        platform.withTaskLock {
                            if (!platform.keepTasksOnStop) platform.taskCleanup.close(running.displayId)
                        }
                    }
                } catch (_: PlatformNotRunningException) {
                    // Exclusive teardown owns cleanup now.
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "VD memory cleanup failed", e)
                }
            }
        }

        fun anySessionActive(): Boolean = synchronized(registryLock) {
            instances.keys.any { it.isSessionActive }
        }

        /**
         * Virtual display flags bitmask:
         *   0x001 = VIRTUAL_DISPLAY_FLAG_PUBLIC
         *   0x008 = VIRTUAL_DISPLAY_FLAG_SECURE
         *   0x040 = VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
         *   0x200 = VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS
         *   0x400 = VIRTUAL_DISPLAY_FLAG_TRUSTED (hidden)
         *   0x800 = VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP (hidden)
         */
        internal const val DISPLAY_FLAGS = 0x1 or 0x8 or 0x40 or 0x200 or 0x400 or 0x800

        /**
         * WindowManager.DISPLAY_IME_POLICY_* (hidden). HIDE: an IME request from the VD shows no
         * keyboard anywhere (without a policy the IME falls back to display 0, bound to the VD
         * app). FALLBACK: show it on display 0 — needed while the viewer is open so takeover
         * typing works. The per-action SHOW_MODE_HIDDEN suppression stays as a second layer.
         */
        private const val DISPLAY_IME_POLICY_FALLBACK_DISPLAY = 1
        private const val DISPLAY_IME_POLICY_HIDE = 2

        private const val SURFACE_READY_DELAY_MS = 200L
        private const val SCREEN_COMMAND_TIMEOUT_MS = 5_000L
        private const val VD_START_HEAL_WAIT_MS = 30_000L
        private const val IMAGE_READER_MAX_IMAGES = 2
    }

    // ── Lifecycle State ──────────────────────────────────────────

    private val arbiter = VdLifecycleArbiter()
    /** Shared generation-ownership bookkeeping for the task helper: the
     * platform mints a token per fresh start and captures one at post time
     * for every deferred helper close, so stale work can never publish or
     * kill another generation's helper (see TaskHelperOwnership). */
    private val taskHelperOwnership = TaskHelperOwnership()
    private val helperShell = AdbShellChannel(service)
    private val taskHelper = TaskHelperSession(service, helperShell, taskHelperOwnership).also {
        shizuku.attachTaskHelper(it)
        shizuku.attachTaskHelperWriter(it::write) { it.isAlive }
    }
    @Volatile private var helperDisplay: HelperVirtualDisplayPlatform? = null
    private val keepAwake = VdKeepAwake(service)
    private var helperDeathWatch: Job? = null
    private var unsettledDisplay: TaskHelperSession.Connection? = null
    @Volatile private var hasRunDisplay = false
    @Volatile private var startFailure: String? = null
    @Volatile private var lastCaptureFailure: String? = null
    private var binderDeadListener: Shizuku.OnBinderDeadListener? = null
    @Volatile private var displayAdmission: ShizukuAdmission? = null

    /** The VD viewer is open (takeover typing needs the IME on display 0). */
    @Volatile private var viewerOpen = false

    /**
     * IME policy last applied to the current VD (null = none / unknown). Guarded by
     * [imePolicyLock] together with the apply, so the last writer always applies the latest
     * [viewerOpen] (viewer callbacks race with [start] publishing Running).
     */
    private var appliedImePolicy: Int? = null
    private val imePolicyLock = Any()

    /**
     * Build 59 deferred task return: ACTION_SCREEN_OFF receiver, registered only while the
     * restorer holds a deferred restore (and unregistered when it clears or the VD stops).
     * The broadcast follows the device-wide wakefulness, which [keepAwake] or [lockedScreenHold] can
     * hold awake after the main screen goes off, so the main screen's own state is watched as well.
     * Guarded by [deferralLock].
     */
    private var screenOffReceiver: BroadcastReceiver? = null
    private var mainScreenListener: DisplayManager.DisplayListener? = null
    private val deferralLock = Any()

    /** Runs deferred-restore triggers off the caller's thread; never cancelled (jobs are short). */
    private val deferralScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** For a VD in the main screen's power group, where [keepAwake] must not be used. */
    private val lockedScreenHold = LockedScreenHold(
            AndroidLockedScreenDevice(service) { command ->
                shizuku.executeShellCommandCapturing(arrayOf("sh", "-c", command), SCREEN_COMMAND_TIMEOUT_MS)
                        .exitCode == 0
            },
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    /** Deferral work launched and not yet ended (see [launchDeferralWork]). */
    private val deferralWorkRunning = java.util.concurrent.atomic.AtomicInteger(0)

    /** Records / orders the run-end display-0 return ([onTaskEnded]); a follow-up [start] waits for it. */
    private val runEnd = RunEndRestoreSequencer(deferralScope)

    /** Save-draft routine: set by [stopKeepingTasks]; read during the stop it starts. */
    @Volatile private var keepTasksOnStop = false

    // ── Component Wiring ─────────────────────────────────────────

    private val displayIdProvider: () -> Int = {
        when (val s = arbiter.state) {
            is VdState.Running -> s.displayId
            is VdState.Draining -> s.displayId
            else -> Display.INVALID_DISPLAY
        }
    }

    internal fun currentDisplayId(): Int? =
            displayIdProvider().takeIf { it > Display.DEFAULT_DISPLAY }

    private val imageReaderProvider: () -> ImageReader? = {
        when (val s = arbiter.state) {
            is VdState.Running -> s.imageReader
            is VdState.Draining -> s.imageReader
            else -> null
        }
    }

    private val windowAccessor =
            VirtualDisplayWindowAccessor(service, displayIdProvider, contentFreeLogs = externalDriver)

    private val nodeActionPerformer =
            NodeActionPerformer(
                    rootProvider = { windowAccessor.getRootOnDisplay() },
                    contentFreeLogs = externalDriver,
                    isDispatchCancelled = isDispatchCancelled,
            )

    private val shellInput = VirtualDisplayShellInput(helperShell, displayIdProvider) {
        isDispatchCancelled?.invoke() == true
    }
    private val helperInputEnabled = TaskHelperInputPolicy.useHelper(Build.VERSION.SDK_INT)
    /** Judgment item 2: facts for the Shizuku second input channel (policy flag on by default). */
    private val secondChannelProbe = object : SecondChannelProbe {
        override fun binderAlive(): Boolean = shizuku.isAvailable()
        override fun serverUid(): Int? = shizuku.serverUidOrNull()
        override fun displayExists(displayId: Int): Boolean =
            displayId == displayIdProvider() &&
                service.getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.getDisplay(displayId) != null
        // Before/after verification is possible only with the VD's hierarchy or its own capture.
        override fun canObserve(): Boolean =
            imageReaderProvider() != null || windowAccessor.getRootOnDisplay() != null
    }
    private val inputInjector = VirtualDisplayInputInjector(
        shizuku, displayIdProvider, shellInput::execute,
        confirmChannel = shellInput::confirmChannel,
        helper = if (helperInputEnabled) ::injectWithTaskHelper else null,
        secondChannel = secondChannelProbe,
    )
    private val textInjector =
            VirtualDisplayTextInjector(
                    context = service,
                    displayIdProvider = displayIdProvider,
                    nodeActionPerformer = nodeActionPerformer,
                    inputInjector = inputInjector,
                    unattended = sessionConfig.unattended,
                    isDispatchCancelled = isDispatchCancelled,
                    executeShellInput = shellInput::execute,
            )
    private val screenshotProcessor =
            VirtualDisplayScreenshotProcessor(
                    service = service,
                    sessionConfig = sessionConfig,
                    traceRecorder = traceRecorder
            )
    // Also serialize platforms without a restorer. aroundLaunch takes the inner lock itself.
    private val taskMutex = Mutex()
    private val taskTracker = VdTaskTracker(
            sessionConfig.traceRunId ?: java.util.UUID.randomUUID().toString(),
            displays = { platforms().mapNotNull { it.currentDisplayId() }.toSet() },
            read = shizuku::rootTasksOnDisplay,
    )

    /** Shelly background runs only (see [MainDisplayTaskGuard]); null keeps the old behavior. */
    private val mainDisplayTasks: MainDisplayTaskRestorer? =
            if (sessionConfig.preserveMainDisplayTasks) {
                MainDisplayTaskRestorer(
                        shizuku = shizuku,
                        homePackages = ai.closepaw.session.SystemSurfaces.resolve(service) -
                                ai.closepaw.session.SystemSurfaces.SYSTEM_UI,
                        context = service,
                        strictIsolation = externalDriver,
                        shadowScope = deferralScope,
                        onRoots = taskTracker::observe,
                )
            } else null

    private suspend fun <T> withTaskLock(block: suspend () -> T): T = taskMutex.withLock {
        val restorer = mainDisplayTasks
        if (restorer == null) block() else restorer.withTaskMovesLocked(block)
    }

    private val appController =
            VirtualDisplayAppController(
                    service = service,
                    shizuku = shizuku,
                    displayIdProvider = displayIdProvider,
                    mainDisplayTasks = mainDisplayTasks,
                    tracker = taskTracker,
                    strictIsolation = externalDriver,
                    isDispatchCancelled = isDispatchCancelled,
            )
    private val taskCleanup = VdTaskCleanup(
            taskTracker,
            protectedIds = { taskIdsProtectedFromRemoval(it, requireConfirmedHome = true) },
            // Teardown already owns exclusive access and cannot acquire a running lease.
            remove = appController::removeTask,
    )
    private val surfaceController =
            VirtualDisplaySurfaceController(
                    setSurface = ::setDisplaySurface,
                    displayIdProvider = displayIdProvider,
                    imageReaderProvider = imageReaderProvider
            )
    private val captureCoordinator =
            VirtualDisplayCaptureCoordinator(
                    config = config,
                    windowAccessor = windowAccessor,
                    imageReaderProvider = imageReaderProvider,
                    surfaceController = surfaceController,
                    switchToImageReader = { switchToImageReader() },
                    screenshotProcessor = screenshotProcessor,
                    traceRecorder = traceRecorder
            )
    private val viewerTouchHandler =
            VirtualDisplayViewerTouchHandler(
                    config = config,
                    displayIdProvider = displayIdProvider,
                    inputInjector = inputInjector,
                    executeShellInput = shellInput::execute,
                    retireDisplay = { displayId, outcome ->
                        synchronized(taskHelperOwnership) {
                            if ((arbiter.state as? VdState.Running)?.displayId == displayId) {
                                arbiter.markBroken("Viewer input failed [$outcome]")
                            }
                        }
                    },
            )

    // ── Lifecycle ────────────────────────────────────────────────

    override suspend fun start() {
        val healWaitDeadline = SystemClock.elapsedRealtime() + VD_START_HEAL_WAIT_MS
        if (!ShizukuHealGate.awaitHealIdle(VD_START_HEAL_WAIT_MS)) {
            val reason = "Shizuku heal in flight; virtual display start deferred"
            if (isStopped) startFailure = reason
            throw IllegalStateException(reason)
        }
        arbiter.withLifecycleTransition { previous ->
            val admission = if (sessionConfig.unattended) {
                withContext(Dispatchers.IO) { ShizukuReadiness.verifyForAdmission() }
                    ?: run {
                        val reason = "Shizuku generation is not ready for virtual display"
                        if (isStopped) startFailure = reason
                        throw IllegalStateException(reason)
                    }
            } else null
            if (previous is VdState.Running && canReuseDisplay(previous)) {
                // A new run (Hot Idle follow-up) needs the VD: a deferred display-0 restore is
                // executed and CONFIRMED first (bounded retry), so the run never starts with the
                // user's tasks still on the VD. If that cannot be confirmed, the start fails (the
                // session reports "Platform start failed" and runs nothing); the deferral degrades
                // to a pending retry so it does not hold Hot Idle teardown (which restores / hands
                // the tasks over), and the tasks stay owed, so the next start reconciles again.
                // Even without a restorer, finish the previous run's removals before reuse.
                runEnd.awaitRunEnd()
                mainDisplayTasks?.let { restorer ->
                    if (!canReuseDisplay(previous)) return@let
                    val outcome = restorer.reconcileBeforeRun(previous.displayId)
                    if (outcome == MainDisplayReconcileOutcome.FAILED) restorer.dropDeferral()
                    syncScreenOffReceiver()
                    if (outcome == MainDisplayReconcileOutcome.FAILED && canReuseDisplay(previous)) {
                        throw IllegalStateException(
                                "Display-0 tasks ${restorer.unreconciledTaskIds()} are still on the " +
                                        "virtual display; not starting a run on it"
                        )
                    }
                }
                if (canReuseDisplay(previous)) {
                    check(!sessionConfig.unattended || ShizukuReadiness.canAdmit(admission)) {
                        "Shizuku generation changed before virtual display reuse"
                    }
                    displayAdmission = admission
                    return@withLifecycleTransition
                }
            }

            startFailure = null
            ShizukuHealGate.beginVdActivation()
            try {
                // A heal may have claimed the gate while we were entering the transition.
                val remaining = healWaitDeadline - SystemClock.elapsedRealtime()
                if (!ShizukuHealGate.awaitHealIdle(remaining)) {
                    throw IllegalStateException("Shizuku heal in flight; virtual display start deferred")
                }

                check(!sessionConfig.unattended || ShizukuReadiness.canAdmit(admission)) {
                    "Shizuku generation changed before virtual display activation"
                }

                // Clean up leaked resources from a Broken state before allocating new ones
                val broken = arbiter.state as? VdState.Broken
                if (broken != null) {
                    Log.w(TAG, "start() from Broken state — cleaning up old resources first")
                    // The broken session's helper retires asynchronously (its close is
                    // generation-checked and reaper-backed). Detach reads immediately
                    // and settle display ownership before allocating another VD.
                    val brokenHelperClose = taskHelperOwnership.capture()
                    taskHelper.detachActive()
                    binderDeadListener?.let { shizuku.removeBinderDeadListener(it) }
                    binderDeadListener = null
                    surfaceController.reset()
                    releaseDisplay(broken.displayId)
                    deferralScope.launch { taskHelper.close(brokenHelperClose) }
                    broken.imageReader.close()
                    shizuku.clearCachedProxies()
                    arbiter.transitionTo(VdState.Stopped)
                }

                check(unsettledDisplay?.isDeathObserved() != false) {
                    "Previous helper VD teardown is still unconfirmed"
                }
                unsettledDisplay = null
                shizuku.bypassHiddenApis()

                val reader =
                        ImageReader.newInstance(
                                config.width,
                                config.height,
                                PixelFormat.RGBA_8888,
                                IMAGE_READER_MAX_IMAGES
                        )

                val helperToken = taskHelperOwnership.mint()
                val displayBinder = Shizuku.getBinder()
                var id = Display.INVALID_DISPLAY
                try {
                    val optionalFlags = vdOptionalDisplayFlags(
                            Build.VERSION.SDK_INT,
                            backgroundRun = sessionConfig.preserveMainDisplayTasks || sessionConfig.isolateFocus,
                    ) or vdAlwaysUnlockedFlag(Build.VERSION.SDK_INT)
                    if (VirtualDisplayLifecyclePolicy.useHelper(
                                    Build.VERSION.SDK_INT, VirtualDisplayLifecyclePolicy.HELPER_ENABLED,
                            )) {
                        val connection = openDisplayHelper(helperToken)
                        if (connection != null) {
                            unsettledDisplay = connection
                            helperDisplay = withContext(Dispatchers.IO) {
                                HelperVirtualDisplayPlatform.create(
                                        connection, config.width, config.height, config.densityDpi,
                                        reader.surface, DISPLAY_FLAGS, optionalFlags, DISPLAY_IME_POLICY_HIDE,
                                )
                            }
                            unsettledDisplay = null
                            if (helperDisplay == null) Log.w(TAG, "Helper VD create rejected; trying Shizuku")
                        }
                    }
                    val owner = helperDisplay
                    id = owner?.displayId ?: shizuku.createVirtualDisplay(
                            name = "closepaw_agent_display",
                            width = config.width,
                            height = config.height,
                            densityDpi = config.densityDpi,
                            surface = reader.surface,
                            flags = DISPLAY_FLAGS,
                            imePolicy = DISPLAY_IME_POLICY_HIDE,
                            optionalFlags = optionalFlags,
                    )
                    check(id > 0) { "Failed to create virtual display (returned $id)" }
                    Log.i(TAG, "VD lifecycle source=${if (owner == null) "SHIZUKU" else "HELPER"} displayId=$id")
                    if (!keepAwake.acquire(id)) lockedScreenHold.start()

                    // Apply initial HIDE before anything can launch on the VD.
                    synchronized(imePolicyLock) {
                        val atCreation = owner?.imeAtCreation ?: shizuku.imePolicyAppliedAtCreation(id)
                        appliedImePolicy = if (atCreation) DISPLAY_IME_POLICY_HIDE else null
                    }
                    reconcileImePolicy(id, starting = true)

                    val listener =
                            Shizuku.OnBinderDeadListener {
                                if (displayBinder?.isBinderAlive != false) return@OnBinderDeadListener
                                val closeToken = synchronized(taskHelperOwnership) {
                                    // A queued SDK callback must belong to this display's binder
                                    // and lifecycle generation before it can break the display.
                                    if (taskHelperOwnership.capture().generation != helperToken.generation) {
                                        return@OnBinderDeadListener
                                    }
                                    Log.e(TAG, "Shizuku binder died! displayId=$id")
                                    arbiter.markBroken("Shizuku binder died")
                                    stopKeepingAwake()
                                    taskHelperOwnership.capture()
                                }
                                val broken = arbiter.state as? VdState.Broken
                                if (broken != null) {
                                    postTaskHelperCloseIfCurrent(closeToken) { arbiter.state === broken }
                                }
                                shizuku.clearCachedProxies()
                            }
                    binderDeadListener = listener
                    shizuku.addBinderDeadListener(listener)

                    arbiter.transitionTo(VdState.Running(id, reader))
                    if (owner != null) {
                        helperDeathWatch = deferralScope.launch {
                            owner.connection.awaitDeath()
                            breakHelperDisplay(owner, "Task helper Binder died")
                        }
                    }
                    // A viewer open/close that arrived before Running was published saw no running
                    // display and only recorded its state: apply the latest one now.
                    reconcileImePolicy(id)
                    delay(SURFACE_READY_DELAY_MS)
                    check(arbiter.state is VdState.Running && owner?.connection?.isAlive != false &&
                        displayBinder?.isBinderAlive != false &&
                        (!sessionConfig.unattended || ShizukuReadiness.canAdmit(admission))
                    ) { "Virtual display lost during startup" }
                    displayAdmission = admission
                    hasRunDisplay = true
                    startFailure = null
                    startTaskObservation(helperToken)

                    Log.i(
                            TAG,
                            "Started: displayId=$id, " +
                                    "${config.width}x${config.height}@${config.densityDpi}dpi"
                    )
                } catch (e: Exception) {
                    startFailure = "virtual display startup failed: ${e.javaClass.simpleName}"
                    binderDeadListener?.let { shizuku.removeBinderDeadListener(it) }
                    binderDeadListener = null
                    try {
                        releaseDisplay(id)
                    } finally {
                        postTaskHelperClose()
                        reader.close()
                    }
                    shizuku.clearCachedProxies()
                    arbiter.transitionTo(VdState.Stopped)
                    throw e
                }
            } catch (e: Exception) {
                if (e !is CancellationException && startFailure == null) {
                    startFailure = "virtual display startup failed: ${e.javaClass.simpleName}"
                }
                throw e
            } finally {
                ShizukuHealGate.endVdActivation()
            }
        }
    }

    private fun canReuseDisplay(running: VdState.Running): Boolean {
        if (helperDisplay?.connection?.isAlive == false) {
            arbiter.markBroken("Task helper Binder lost before run")
            return false
        }
        return arbiter.state === running
    }

    private suspend fun openDisplayHelper(token: TaskHelperOwnership.Token): TaskHelperSession.Connection? {
        try {
            taskHelper.open(token)
            return checkNotNull(taskHelper.displayConnection(token)) { "Helper disconnected after attach" }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // A launch/attach failure may fall back only while the shell channel still responds.
            // A cached connected bit can survive a channel cut, so verify it with a round trip.
            val reachable = shellInput.confirmChannel(reconnect = false)
            currentCoroutineContext().ensureActive()
            check(reachable) { "Shell channel unavailable during helper VD startup" }
            Log.w(TAG, "Helper startup failed; trying Shizuku", e)
            return null
        }
    }

    private fun startTaskObservation(token: TaskHelperOwnership.Token) {
        if (taskHelper.displayConnection(token) != null) return
        deferralScope.launch {
            runCatching { taskHelper.sweepStaleStaging() }
                    .onFailure {
                        Log.w(TAG, "Task helper staging sweep failed (${it.javaClass.simpleName})")
                    }
            if (helperInputEnabled || TaskObservationPolicy.useHelperRoute(
                            Build.VERSION.SDK_INT, TaskObservationPolicy.HELPER_ROUTE_ENABLED, true,
                    )) {
                runCatching { taskHelper.open(token) { arbiter.state is VdState.Running } }
                        .onFailure {
                            Log.w(TAG, "Task helper startup failed (${it.javaClass.simpleName}); using incumbent observation")
                        }
            }
        }
    }

    private suspend fun injectWithTaskHelper(request: TaskHelperInputRequest): InputOutcome {
        val running = arbiter.state as? VdState.Running ?: return InputOutcome.INVALID_TARGET_OR_REQUEST
        if (running.displayId != request.displayId) return InputOutcome.INVALID_TARGET_OR_REQUEST

        val token = taskHelperOwnership.capture()
        val currentTarget = {
            arbiter.state === running && taskHelperOwnership.isCurrent(token) &&
                isDispatchCancelled?.invoke() != true
        }
        if (!currentTarget()) return InputOutcome.INVALID_TARGET_OR_REQUEST

        val owner = helperDisplay
        if (owner != null && !owner.connection.isAlive) return InputOutcome.HELPER_DIED
        // Keep the owner connection even if it dies after the check above. Unlike
        // displayConnection(), injectInput() can distinguish a dead Binder from no helper.
        var connection = owner?.connection ?: taskHelper.displayConnection(token)
        if (connection == null) {
            // Observation helpers can reattach to the current Shizuku VD. A dead VD
            // owner instead goes through the existing Broken -> start lifecycle.
            try {
                taskHelper.open(token, currentTarget)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return InputOutcome.TIMEOUT
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Input helper open failed (${failure.javaClass.simpleName})")
                return InputOutcome.UNAVAILABLE
            }
            connection = taskHelper.displayConnection(token)
            // Opening a helper can take several seconds. Refresh the pre-dispatch evidence.
            if (connection != null && !shellInput.confirmChannel(reconnect = false)) return InputOutcome.CHANNEL_UNAVAILABLE
        }
        val target = connection ?: return InputOutcome.UNAVAILABLE
        val outcome = withContext(Dispatchers.IO) {
            target.injectInput(request) { currentTarget() && taskHelperOwnership.isPublished(token) }
        }
        if (outcome == InputOutcome.HELPER_DIED && owner == null) {
            // The dispatcher may have seen DOWN before the binder died. Retire this
            // VD at run cleanup instead of admitting another write on it.
            synchronized(taskHelperOwnership) {
                if (currentTarget()) arbiter.markBroken("Input helper died during dispatch")
            }
        }
        return if (owner != null && !target.isAlive) InputOutcome.HELPER_DIED else outcome
    }

    private fun breakHelperDisplay(owner: HelperVirtualDisplayPlatform, reason: String) {
        val token = synchronized(taskHelperOwnership) {
            val running = arbiter.state as? VdState.Running ?: return
            if (helperDisplay !== owner || running.displayId != owner.displayId) return
            arbiter.markBroken(reason)
            stopKeepingAwake()
            taskHelperOwnership.capture()
        }
        Log.w(TAG, reason)
        val broken = arbiter.state as? VdState.Broken ?: return
        postTaskHelperCloseIfCurrent(token) { arbiter.state === broken }
    }

    private fun setDisplaySurface(displayId: Int, surface: Surface): Boolean {
        if (displayId <= 0 || (arbiter.state as? VdState.Running)?.displayId != displayId) return false
        val owner = helperDisplay?.takeIf { it.displayId == displayId }
                ?: return shizuku.setVirtualDisplaySurface(displayId, surface)
        return try {
            owner.setSurface(surface, shizuku)
        } catch (e: IOException) {
            // Reapply the previous surface over the ordered helper queue first.
            val previousSurface = surfaceController.currentSurface()
            val restored = previousSurface?.isValid == true &&
                    (owner.restoreSurface(previousSurface) ||
                            (helperDisplay === owner &&
                                    (arbiter.state as? VdState.Running)?.displayId == displayId &&
                                    owner.reassertSurface(previousSurface, shizuku)))
            throw VirtualDisplaySurfaceSwitchFailure(displayId, restored, e)
        }
    }

    private fun stopKeepingAwake() {
        keepAwake.release()
        lockedScreenHold.stop()
    }

    private fun releaseDisplay(displayId: Int) {
        stopKeepingAwake()
        taskTracker.clear()
        synchronized(imePolicyLock) {
            helperDeathWatch?.cancel()
            helperDeathWatch = null
            val owner = helperDisplay
            helperDisplay = null
            if (owner == null) {
                shizuku.releaseVirtualDisplay(displayId)
            } else if (!owner.connection.isDeathObserved() && !owner.release(shizuku)) {
                unsettledDisplay = owner.connection
            }
        }
    }

    /**
     * Posts the current helper generation's teardown. The close token is
     * captured BEFORE the ownership is invalidated: invalidation guarantees
     * an in-flight helper open can no longer publish into the ending session
     * (its tryPublish fails and it retires the helper it launched), while the
     * generation-checked close still claims the pair this generation
     * installed. The helper itself stays alive until the posted close runs,
     * so teardown timing is unchanged.
     *
     * Only the two posts in [stop] use this unconditional form. Both run
     * inside the arbiter-serialized lifecycle transition. The only mint is
     * inside [start]'s transition, which is mutually exclusive with
     * [stop]'s. A mint cannot interleave between capture and invalidation,
     * so the captured token belongs to the ending session. The Shizuku
     * binder-death listener takes its Broken transition and captures its token
     * atomically (see [TaskHelperOwnership.captureAfterTransition]) and passes
     * the token to [postTaskHelperCloseIfCurrent].
     */
    private fun postTaskHelperClose(shouldClose: () -> Boolean = { true }) {
        val closeToken = taskHelperOwnership.capture()
        taskHelper.invalidateOwnership()
        deferralScope.launch { taskHelper.close(closeToken, shouldClose) }
    }

    /**
     * The caller captures [closeToken] atomically with the ending
     * session's Broken transition: [TaskHelperOwnership.captureAfterTransition]
     * runs `markBroken` and the capture under the ownership monitor, so
     * the token names exactly the generation that transition broke and no
     * mint or publish can interleave between the mark and the capture.
     * This function uses that token throughout posting and execution
     * without recapturing ownership. If a restart has minted a
     * replacement since the transition, `invalidateIfCurrent` is a
     * no-op. The generation-checked close can claim only the broken
     * session's installed pair.
     */
    private fun postTaskHelperCloseIfCurrent(
        closeToken: TaskHelperOwnership.Token,
        shouldClose: () -> Boolean,
    ) {
        taskHelper.invalidateOwnershipIfCurrent(closeToken)
        deferralScope.launch { taskHelper.close(closeToken, shouldClose) }
    }

    /**
     * Release platform resources. Must be idempotent.
     * Serialized through the lifecycle arbiter — waits for in-flight ops to complete.
     */
    override suspend fun stop() {
        arbiter.withLifecycleTransition(
            preDrainTransform = { current ->
                // Move to Draining so new withRunningLease calls fail fast, but providers
                // can still resolve displayId/imageReader for in-flight ops.
                when (current) {
                    is VdState.Running -> VdState.Draining(current.displayId, current.imageReader)
                    else -> current
                }
            }
        ) { previous ->
            if (previous == VdState.Stopped) {
                postTaskHelperClose()
                return@withLifecycleTransition
            }

            var handover: MainDisplayHandover? = null
            try {
                // Restore keyboard first — prevent permanently disabled IME on crash
                setKeyboardAuto()

                binderDeadListener?.let { shizuku.removeBinderDeadListener(it) }
                binderDeadListener = null

                surfaceController.reset()

                // A pending deferred restore needs no trigger any more: the restore below executes it
                // (frozen order, refront from display 0 now); what it cannot move is handed over.
                unregisterScreenOffReceiver()

                // Before the VD task cleanup below removes them: tasks this run moved off display 0
                // go back there (no-op unless a Shelly run displaced something).
                mainDisplayTasks?.let { restorer ->
                    when (previous) {
                        is VdState.Running -> restorer.restore(previous.displayId)
                        is VdState.Draining -> restorer.restore(previous.displayId)
                        is VdState.Broken -> restorer.restore(previous.displayId)
                        VdState.Stopped -> {}
                    }
                }

                // Protected tasks still on the VD are kept by the cleanup below, so the release hands
                // them to display 0, where they land on top. Decide the refront that undoes that now
                // (from display 0 as the user has it), execute it once the release has handed them over.
                val preparedHandover = mainDisplayTasks?.let { restorer ->
                    when (previous) {
                        is VdState.Running -> restorer.prepareHandover(previous.displayId)
                        is VdState.Draining -> restorer.prepareHandover(previous.displayId)
                        is VdState.Broken -> restorer.prepareHandover(previous.displayId)
                        VdState.Stopped -> null
                    }
                }
                when (previous) {
                    is VdState.Running -> removeRootTasksBeforeRelease(previous.displayId)
                    is VdState.Draining -> removeRootTasksBeforeRelease(previous.displayId)
                    is VdState.Broken -> removeRootTasksBeforeRelease(previous.displayId)
                    VdState.Stopped -> Unit
                }
                handover = preparedHandover
            } finally {
                try {
                    // Keep the helper alive through display release and task refronting.
                    when (previous) {
                        is VdState.Running -> releaseDisplayResources(previous.displayId, previous.imageReader)
                        is VdState.Draining -> releaseDisplayResources(previous.displayId, previous.imageReader)
                        is VdState.Broken -> releaseDisplayResources(previous.displayId, previous.imageReader)
                        VdState.Stopped -> Unit
                    }
                    handover?.let { plan -> mainDisplayTasks?.refrontAfterHandover(plan) }
                } finally {
                    postTaskHelperClose()
                    shizuku.clearCachedProxies()
                    arbiter.transitionTo(VdState.Stopped)
                }
            }


            Log.i(TAG, "Stopped")
        }
    }

    private fun releaseDisplayResources(displayId: Int, imageReader: ImageReader) {
        try {
            releaseDisplay(displayId)
        } finally {
            imageReader.close()
        }
    }

    /**
     * [stop] for a run that may have pulled the user's own task onto this display: the tasks are
     * left alone, and releasing the display moves them to the main display.
     */
    suspend fun stopKeepingTasks() {
        keepTasksOnStop = true
        stop()
    }

    private suspend fun removeRootTasksBeforeRelease(displayId: Int) {
        if (keepTasksOnStop) return
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                withTaskLock { taskCleanup.close(displayId) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Owned task cleanup failed; continuing display cleanup", e)
        }
        try {
            val protectedTaskIds = mainDisplayTasks?.protectedTaskIds().orEmpty()
            withContext(NonCancellable + Dispatchers.IO) {
                val keepIds = taskIdsProtectedFromRemoval(displayId, protectedTaskIds = protectedTaskIds)
                shizuku.removeRootTasksOnDisplay(displayId, keepIds.orEmpty())
            }
        } catch (e: Exception) {
            Log.w(TAG, "VD task cleanup before release failed; continuing teardown", e)
        }
    }

    private fun taskIdsProtectedFromRemoval(
            displayId: Int,
            requireConfirmedHome: Boolean = false,
            protectedTaskIds: Set<Int> = mainDisplayTasks?.protectedTaskIds().orEmpty(),
    ): Set<Int>? {
        // Releasing the display hands displaced user tasks back to display 0. Keep Home until
        // release so removing the last task cannot restart Home on display 0.
        val homeTaskIds = shizuku.homeRootTaskIdsOnDisplay(displayId, requireConfirmedHome)
        if (requireConfirmedHome && homeTaskIds == null) return null
        return protectedTaskIds + homeTaskIds.orEmpty()
    }

    /**
     * Return app tasks this run moved off the main display (Shelly background runs). Called at
     * run end so the user's display-0 context comes back immediately rather than at the Hot Idle
     * teardown; [stop] repeats it as a safety net. No-op for other sessions.
     *
     * Build 59: when the user has moved on (a refront would be owed) the return is DEFERRED
     * ([MainDisplayTaskRestorer.restoreAtRunEnd]) to avoid the move-then-refront flash: the tasks
     * stay on the VD (kept alive, see [hasDeferredWork]) until the screen turns off, a new run
     * starts ([start]) or the VD is torn down ([stop]). With the screen already off, nobody can
     * see the flash: the restore runs immediately.
     */
    suspend fun restoreMainDisplayTasks() {
        val restorer = mainDisplayTasks ?: return
        val displayId = when (val s = arbiter.state) {
            is VdState.Running -> s.displayId
            else -> return
        }
        if (isScreenInteractive()) restorer.restoreAtRunEnd(displayId) else restorer.restore(displayId)
        syncScreenOffReceiver()
    }

    /**
     * The session's task ended (TaskCompleted emitted, before it goes Idle): record the run-end
     * display-0 return ([restoreMainDisplayTasks]) so a follow-up [start] and a replacing session
     * (AgentService) can order themselves after it. When the run owes a result report
     * ([expectRunResultReport]) it runs only after [onRunResultReported] (result callback first,
     * as before). External sessions still return display-0 tasks at teardown only.
     */
    override fun onTaskEnded() {
        val target = arbiter.state as? VdState.Running ?: return
        val restorer = mainDisplayTasks.takeUnless { externalDriver }
        runEnd.onTaskEnded(
                // The result report never arrived in time: no move now (it may still arrive). Every
                // displaced task stays owed: the next start's reconcile (start) or teardown (stop)
                // places it; Hot Idle is not held, so the idle-timeout teardown bounds the wait.
                onAbandoned = { restorer?.oweAbandonedRunEndReturn() },
                cleanup = {
                    try {
                        withContext(Dispatchers.IO) {
                            arbiter.withRunningLease { running ->
                                if (running === target) withTaskLock {
                                    taskCleanup.closeRun(running.displayId, keepTasksOnStop)
                                }
                            }
                        }
                    } catch (_: PlatformNotRunningException) {
                        // Exclusive teardown owns cleanup now.
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Run-end task cleanup failed", e)
                    }
                },
        ) {
            if (restorer == null) return@onTaskEnded
            try {
                restoreMainDisplayTasks()
            } catch (e: Exception) {
                Log.w(TAG, "run-end main display restore failed", e)
            }
        }
    }

    /** The current run's result will be reported by the service (Shelly run tracker attached). */
    fun expectRunResultReport() = runEnd.expectResultReport()

    /** The service reported the run's result: the run-end return may run now. */
    fun onRunResultReported() = runEnd.resultReported()

    /** The run-end restore recorded by [onTaskEnded] while it has not completed (incl. still gated). */
    fun runEndRestoreInFlight(): kotlinx.coroutines.Job? = runEnd.inFlight()

    /**
     * A deferred display-0 restore is pending on a running VD: Hot Idle teardown waits (see
     * [ai.closepaw.platform.AndroidPlatform.hasDeferredWork]). False once the VD is not Running
     * (e.g. Broken), so a dead VD never keeps the session alive.
     */
    override fun hasDeferredWork(): Boolean =
            arbiter.state is VdState.Running && mainDisplayTasks?.hasDeferredRestore() == true

    /**
     * Teardown ([stop]) of this platform may move tasks to / refront on display 0 (Shelly runs:
     * restore + release handover). A session replacing this one must not start before that
     * teardown has completed (see AgentService.shutdownReplacedSession).
     */
    val returnsMainDisplayTasks: Boolean get() = mainDisplayTasks != null

    /**
     * [stop] has completed (or the VD never ran). From here on this platform cannot move tasks:
     * the screen-off receiver is unregistered, and every deferral trigger / run-end restore still
     * launched on [deferralScope] needs a Running lease or Running state and does nothing.
     */
    val isStopped: Boolean get() = arbiter.state == VdState.Stopped

    internal fun canAdmitStartedDisplay(): Boolean =
        arbiter.state is VdState.Running && ShizukuReadiness.canAdmit(displayAdmission)

    internal fun vdFailure(): String? {
        val state = arbiter.state
        if (state is VdState.Broken) return state.reason
        return startFailure ?: if (state == VdState.Stopped && hasRunDisplay) "virtual display stopped" else null
    }

    internal fun lastCaptureFailure(): String? = lastCaptureFailure

    /** A VD session is live (Running or Draining): privileged-backend restarts must not disturb it. */
    val isSessionActive: Boolean
        get() {
            val state = arbiter.state
            return state is VdState.Running || state is VdState.Draining
        }

    /**
     * The VD viewer closed: re-evaluate a pending deferral. Screen on -> stay deferred (or clear
     * if the user already pulled every deferred task back); screen off -> execute it. Opening the
     * viewer never triggers a restore.
     */
    fun onViewerClosedRecheckDeferral() {
        if (mainDisplayTasks?.hasDeferredRestore() != true) return
        launchDeferralWork {
            runDeferredTrigger("viewer closed") { restorer, displayId ->
                if (isScreenInteractive()) restorer.recheckDeferred(displayId) else restorer.restoreDeferred(displayId)
            }
        }
    }

    /** Screen turned off: execute the deferred restore (nobody sees the moves now). */
    private fun onScreenOff() {
        launchDeferralWork {
            runDeferredTrigger("screen off") { restorer, displayId -> restorer.restoreDeferred(displayId) }
        }
    }

    /**
     * Launches deferral work (a trigger, or the no-deferral fallback restore) counted in
     * [deferralWorkRunning] from BEFORE the launch (and before [before]) to the job's completion,
     * whether it ran, failed or was cancelled: there is no gap in which the deferral flag is
     * already clear but its moves have not ended ([displayZeroRestorePending]).
     */
    private fun launchDeferralWork(before: () -> Unit = {}, block: suspend () -> Unit) {
        deferralWorkRunning.incrementAndGet()
        try {
            before()
            deferralScope.launch { block() }.invokeOnCompletion { deferralWorkRunning.decrementAndGet() }
        } catch (e: Exception) {
            deferralWorkRunning.decrementAndGet()
            throw e
        }
    }

    /**
     * This platform may still move display-0 tasks outside any process barrier: a deferred
     * restore is pending (it can fire on screen off / viewer close), or deferral work is running.
     * A save-draft run taking Chrome's tasks refuses to start while this is true (gate fix round
     * 3, finding 2). The run-end restore itself is [runEndRestoreInFlight]; check that first, since
     * its completion can create a deferral.
     */
    fun displayZeroRestorePending(): Boolean = hasDeferredWork() || deferralWorkRunning.get() > 0

    /**
     * Run a deferral trigger under a Running lease ([stop] drains it before releasing the VD),
     * then register / unregister the screen-off receiver to match what is left.
     */
    private suspend fun runDeferredTrigger(
            reason: String,
            action: suspend (MainDisplayTaskRestorer, Int) -> Unit,
    ) {
        val restorer = mainDisplayTasks ?: return
        try {
            arbiter.withRunningLease { running -> action(restorer, running.displayId) }
        } catch (e: PlatformNotRunningException) {
            Log.d(TAG, "deferred restore ($reason): VD not running; teardown handles it")
        } catch (e: Exception) {
            Log.w(TAG, "deferred restore ($reason) failed", e)
        } finally {
            syncScreenOffReceiver()
        }
    }

    /**
     * Keep the screen-off receiver registered exactly while a deferral is pending on a running
     * VD. The eligibility check and the registration happen under [deferralLock], the lock
     * [stop]'s unregister takes AFTER it has left Running: a late call either registers before
     * that unregister (which then removes it) or sees a non-running VD and registers nothing.
     * Registering re-checks the screen afterwards: a screen-off that happened before the receiver
     * existed would otherwise be missed. If registration fails, no trigger can fire: the deferral
     * is dropped and the restore runs now (build-58 behavior), so Hot Idle teardown is not held.
     */
    private fun syncScreenOffReceiver() {
        val registered = synchronized(deferralLock) {
            if (!hasDeferredWork()) {
                unregisterScreenOffReceiverLocked()
                return
            }
            if (screenOffReceiver != null) return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_SCREEN_OFF) onScreenOff()
                }
            }
            try {
                val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    // A protected system broadcast is still delivered to a non-exported receiver.
                    service.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    service.registerReceiver(receiver, filter)
                }
                screenOffReceiver = receiver
                registerMainScreenListenerLocked()
                true
            } catch (e: Exception) {
                Log.w(TAG, "screen-off receiver registration failed; restoring now instead of deferring", e)
                false
            }
        }
        if (!registered) {
            restoreNowWithoutDeferral()
        } else if (!isScreenInteractive()) {
            onScreenOff()
        }
    }

    /** No deferral trigger is available: degrade to a build-58 restore right away (one attempt). */
    private fun restoreNowWithoutDeferral() {
        val restorer = mainDisplayTasks ?: return
        // The deferral flag clears only once the work is counted: no gap for displayZeroRestorePending.
        launchDeferralWork(before = { restorer.dropDeferral() }) {
            try {
                arbiter.withRunningLease { running -> restorer.restore(running.displayId) }
            } catch (e: PlatformNotRunningException) {
                Log.d(TAG, "fallback restore: VD not running; teardown handles it")
            } catch (e: Exception) {
                Log.w(TAG, "fallback restore failed", e)
            }
        }
    }

    private fun unregisterScreenOffReceiver() {
        synchronized(deferralLock) { unregisterScreenOffReceiverLocked() }
    }

    /** Call with [deferralLock] held. Best effort: [screenOffReceiver] is already registered. */
    private fun registerMainScreenListenerLocked() {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY || isScreenInteractive()) return
                // One trigger per registration, as for the broadcast: a display changes often.
                val first = synchronized(deferralLock) {
                    (mainScreenListener === this).also { if (it) unregisterMainScreenListenerLocked() }
                }
                if (first) onScreenOff()
            }
        }
        try {
            val displays = service.getSystemService(DisplayManager::class.java) ?: return
            displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
            mainScreenListener = listener
        } catch (e: Exception) {
            Log.w(TAG, "main screen listener registration failed", e)
        }
    }

    /** Call with [deferralLock] held. */
    private fun unregisterMainScreenListenerLocked() {
        val listener = mainScreenListener ?: return
        mainScreenListener = null
        try {
            service.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener)
        } catch (e: Exception) {
            Log.w(TAG, "main screen listener was not registered", e)
        }
    }

    /** Call with [deferralLock] held. */
    private fun unregisterScreenOffReceiverLocked() {
        unregisterMainScreenListenerLocked()
        val receiver = screenOffReceiver ?: return
        screenOffReceiver = null
        try {
            service.unregisterReceiver(receiver)
        } catch (e: Exception) {
            Log.w(TAG, "screen-off receiver was not registered", e)
        }
    }

    /**
     * Whether the main screen is on; unknown counts as on (the safe side). The device-wide flag
     * alone is not enough: it stays true while [keepAwake] or [lockedScreenHold] is active.
     */
    private fun isScreenInteractive(): Boolean = try {
        !isMainScreenDark(
                service.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.state
        ) && (service.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive ?: true
    } catch (e: Exception) {
        true
    }

    /**
     * An activity window of [packageName] came to the foreground on the main display. Lets the
     * restore tell "user untouched display 0" from "user acted there" (no-op for other sessions).
     */
    fun onMainDisplayForeground(packageName: String?) {
        mainDisplayTasks?.onMainDisplayForeground(packageName)
    }

    // ── Per-display IME policy ───────────────────────────────────

    /**
     * The VD viewer opened or closed: the VD's IME policy follows (FALLBACK while open so the
     * user can type during takeover, HIDE otherwise). The policy state lives here, with the
     * display id; the service layer only signals open/close.
     */
    fun onViewerVisibilityChanged(open: Boolean) {
        viewerOpen = open
        val displayId = (arbiter.state as? VdState.Running)?.displayId ?: return
        reconcileImePolicy(displayId)
    }

    /** Apply the policy [viewerOpen] calls for, unless it is already in effect. Fail-open. */
    private fun reconcileImePolicy(displayId: Int, starting: Boolean = false) {
        synchronized(imePolicyLock) {
            if (!starting && (arbiter.state as? VdState.Running)?.displayId != displayId) return
            val policy = if (viewerOpen) DISPLAY_IME_POLICY_FALLBACK_DISPLAY else DISPLAY_IME_POLICY_HIDE
            if (appliedImePolicy == policy) return
            try {
                val owner = helperDisplay?.takeIf { it.displayId == displayId }
                val applied = if (owner == null) shizuku.setDisplayImePolicy(displayId, policy)
                else try {
                    owner.setImePolicy(policy, shizuku)
                } catch (e: IOException) {
                    if (starting) throw e
                    breakHelperDisplay(owner, e.message.orEmpty())
                    false
                }
                if (applied) {
                    appliedImePolicy = policy
                } else {
                    Log.w(TAG, "VD IME policy $policy not applied (display $displayId); per-action suppression only")
                }
            } catch (e: Exception) {
                if (starting && e is IOException) throw e
                Log.w(TAG, "VD IME policy $policy failed (display $displayId); continuing", e)
            }
        }
    }

    // ── Hybrid Surface Switching ──────────────────────────────────

    /**
     * Switch VirtualDisplay output to the Viewer's SurfaceView for 60fps live preview. Called when
     * the Viewer Activity becomes visible.
     * @throws VirtualDisplaySurfaceSwitchFailure if the switch cannot be confirmed.
     */
    fun switchToLivePreview(surfaceView: SurfaceView) {
        if (arbiter.state !is VdState.Running) return

        surfaceController.switchToLivePreview(surfaceView)
        // Always reset fail counter after a successful surface switch — not just on
        // mode change. Surface replacement (already LIVE_PREVIEW) also provides a fresh
        // surface that should get a clean slate for PixelCopy attempts.
        if (surfaceController.mode() == VirtualDisplaySurfaceMode.LIVE_PREVIEW) {
            captureCoordinator.onLivePreviewActivated()
        }
    }

    /**
     * Switch VirtualDisplay output back to the ImageReader for headless capture. Called when the
     * Viewer Activity is hidden or destroyed.
     * @throws VirtualDisplaySurfaceSwitchFailure if the switch cannot be confirmed.
     */
    fun switchToImageReader() {
        if (arbiter.state !is VdState.Running) return
        surfaceController.switchToImageReader()
    }

    /** Current surface mode, for UI to check. */
    fun getSurfaceMode(): VirtualDisplaySurfaceMode = surfaceController.mode()

    internal fun viewerTouchTarget(): VdState.Running? = arbiter.state as? VdState.Running

    /**
     * Forward a touch stream from VirtualDisplayViewerActivity into the virtual display.
     *
     */
    internal suspend fun onViewerTouch(
            target: VdState.Running,
            action: Int,
            x: Float,
            y: Float,
            downTime: Long,
            eventTime: Long,
            viewWidth: Int,
            viewHeight: Int,
    ): Boolean {
        return try {
            arbiter.withRunningLease { running ->
                if (running !== target) return@withRunningLease false
                withContext(Dispatchers.IO) {
                    viewerTouchHandler.onViewerTouch(
                            action = action,
                            x = x,
                            y = y,
                            downTime = downTime,
                            eventTime = eventTime,
                            viewWidth = viewWidth,
                            viewHeight = viewHeight
                    )
                }
            }
        } catch (_: PlatformNotRunningException) {
            false
        }
    }

    // ── Screen Capture ──────────────────────────────────────────

    override suspend fun captureScreen(): ScreenSnapshot {
        val currentPkg = getCurrentPackageName()

        // Null package = unknown foreground app — skip capture to avoid leaking artifacts
        if (currentPkg == null) {
            lastCaptureFailure = null
            return ScreenSnapshot(
                timestamp = System.currentTimeMillis(),
                elements = emptyList(),
                image = null
            )
        }

        // Privacy gate: BLOCKED apps get masked snapshot — no artifacts created
        if (isPackageBlocked(currentPkg)) {
            lastCaptureFailure = null
            return ScreenSnapshot(
                timestamp = System.currentTimeMillis(),
                elements = emptyList(),
                image = null
            )
        }

        return try {
            arbiter.withRunningLease {
            lastCaptureFailure = null
            val timestamp = System.currentTimeMillis()
            val pc = sessionConfig.perceptionConfig

            // 1. Capture a11y tree with trace artifacts (when tracing enabled)
            val a11yResult =
                    if (pc.capturesAccessibility)
                            captureCoordinator.captureA11yTreeWithArtifacts()
                    else
                            VirtualDisplayCaptureCoordinator.A11yCaptureResult(
                                    emptyList(), null, null
                            )

            lastCaptureFailure = a11yResult.failure

            // 2. Screenshot capture (when config requires it OR trace is enabled)
            val shouldCaptureScreenshot = pc.capturesScreenshot || traceRecorder.enabled
            val imageCapture =
                    if (shouldCaptureScreenshot) captureCoordinator.captureScreenshot() else null

            // 3. Only include screenshot in the snapshot if the perception config wants it
            val image = if (pc.capturesScreenshot) imageCapture?.image else null

            Log.d(
                    TAG,
                    "Captured screen: ${a11yResult.elements.size} elements, screenshot=${image != null}"
            )

            // 4. Build debug info
            val debug =
                    if (traceRecorder.enabled) {
                        ScreenSnapshotDebug(
                                rawA11yTreePath = a11yResult.rawTreeArtifactPath,
                                sanitizedA11yTreePath = a11yResult.sanitizedTreeArtifactPath,
                                screenshotPath = imageCapture?.tracePath
                        )
                    } else {
                        null
                    }

            ScreenSnapshot(
                    timestamp = timestamp,
                    elements = a11yResult.elements,
                    image = image,
                    debug = debug
            )
        }
        } catch (e: PlatformNotRunningException) {
            Log.w(TAG, "captureScreen: ${e.message}")
            ScreenSnapshot(
                timestamp = System.currentTimeMillis(),
                elements = emptyList(),
                image = null
            )
        }
    }

    override fun allowTapToFocus(): Boolean = false

    override suspend fun performAction(action: UIAction): ActionResult {
        return try {
            arbiter.withRunningLease {
                val suppressIme = action.mayTriggerIme() && !isKeyboardVisibleOnMainDisplay()
                if (suppressIme) setKeyboardHidden()

                try {
                    // Owner-present ordering signal (build 61): display 0 just before the action.
                    mainDisplayTasks?.beforeAgentAction()
                    if (isDispatchCancelled?.invoke() == true) {
                        return@withRunningLease ActionResult.Cancelled("Cancelled before input dispatch")
                    }
                    dispatchAction(action)
                } finally {
                    if (suppressIme) setKeyboardAuto()
                }
            }
        } catch (e: PlatformNotRunningException) {
            ActionResult.Failure("Virtual display not running (${e.message})")
        }
    }

    private suspend fun dispatchAction(action: UIAction): ActionResult =
            when (action) {
                is UIAction.ClickNodeAt -> {
                        showClick(action.x, action.y)
                        nodeActionPerformer.performNodeClickAt(action.x, action.y, action.semanticHint)
                }
                is UIAction.LongClickNodeAt -> {
                        showClick(action.x, action.y, longPress = true)
                        nodeActionPerformer.performNodeLongClickAt(action.x, action.y, action.semanticHint)
                }
                is UIAction.SetTextOnNodeAt ->
                        nodeActionPerformer.performSetTextOnNodeAt(
                                action.x,
                                action.y,
                                action.text,
                                action.clear
                        )
                is UIAction.SetTextOnFocused ->
                        nodeActionPerformer.performSetTextOnFocused(action.text, action.clear)
                is UIAction.InjectText -> {
                        action.focusX?.let { x -> action.focusY?.let { y -> showClick(x, y) } }
                        textInjector.inject(action)
                }
                is UIAction.TapAt -> {
                        showClick(action.x, action.y)
                        inputInjector.injectTap(action.x, action.y)
                }
                is UIAction.LongPressAt -> {
                        showClick(action.x, action.y, longPress = true)
                        inputInjector.injectLongPress(action.x, action.y, action.durationMs)
                }
                is UIAction.ScrollNodeAt ->
                        nodeActionPerformer.performScrollAt(action.x, action.y, action.direction)
                is UIAction.Swipe -> performSwipe(action)
                is UIAction.SystemButton -> inputInjector.injectSystemButton(action.button)
                is UIAction.Wait -> {
                    delay(action.durationMs)
                    ActionResult.Success("Waited ${action.durationMs}ms")
                }
            }

    private fun showClick(x: Int, y: Int, longPress: Boolean = false) {
        visualizer?.showClick(
                x = x.toFloat(),
                y = y.toFloat(),
                longPress = longPress
        )
    }

    // ===== Action Helpers =====

    /**
     * Clamp swipe coordinates to virtual display bounds.
     * No edge inset needed — virtual display doesn't have gesture-nav interference.
     */
    private suspend fun performSwipe(action: UIAction.Swipe): ActionResult {
        val maxX = (config.width - 1).coerceAtLeast(0)
        val maxY = (config.height - 1).coerceAtLeast(0)

        val startX = action.startX.coerceIn(0, maxX)
        val startY = action.startY.coerceIn(0, maxY)
        val endX = action.endX.coerceIn(0, maxX)
        val endY = action.endY.coerceIn(0, maxY)

        if (startX != action.startX ||
                        startY != action.startY ||
                        endX != action.endX ||
                        endY != action.endY
        ) {
            Log.w(TAG, "Swipe coordinates clamped to virtual display bounds")
        }

        Log.d(
                TAG,
                "Swipe: ($startX,$startY) -> ($endX,$endY), duration=${action.durationMs}ms"
        )
        visualizer?.showSwipe(
                startX = startX.toFloat(),
                startY = startY.toFloat(),
                endX = endX.toFloat(),
                endY = endY.toFloat(),
                durationMs = action.durationMs
        )
        return inputInjector.injectSwipe(
                UIAction.Swipe(startX, startY, endX, endY, action.durationMs)
        )
    }

    override fun hasRequiredPermissions(): Boolean {
        return shizuku.isAvailable() && shizuku.hasPermission()
    }

    override fun getCurrentPackageName(): String? {
        val root = windowAccessor.getRootOnDisplay() ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.recycleCompat()
        }
    }

    override fun getDisplayInfo(): DisplayInfo {
        return DisplayInfo(
                widthPixels = config.width,
                heightPixels = config.height,
                density = config.density
        )
    }

    override suspend fun getInstalledApps(): List<AppInfo> {
        return appController.getInstalledApps()
    }

    override suspend fun launchApp(packageName: String): ActionResult =
        launchApp(packageName, refuseIfOnMainDisplay = false)

    internal suspend fun launchApp(
        packageName: String,
        refuseIfOnMainDisplay: Boolean,
        alreadyInForeground: Boolean = false,
    ): ActionResult {
        return try {
            arbiter.withRunningLease {
                taskMutex.withLock { appController.launchApp(packageName, refuseIfOnMainDisplay, alreadyInForeground) }
            }
        } catch (e: PlatformNotRunningException) {
            ActionResult.Failure("Virtual display not running (${e.message})")
        }
    }

    /** Brings Chrome onto this virtual display without opening a tab. */
    suspend fun showChrome(): ActionResult {
        return try {
            arbiter.withRunningLease { withTaskLock { appController.showChrome() } }
        } catch (e: PlatformNotRunningException) {
            ActionResult.Failure("Virtual display not running (${e.message})")
        }
    }

    /** Chrome's root task ids on this display; null when not running or unreadable. */
    internal suspend fun chromeTaskIds(): Set<Int>? {
        return try {
            arbiter.withRunningLease { appController.chromeTaskIds() }
        } catch (e: PlatformNotRunningException) {
            null
        }
    }

    /** Removes one task by id. Callers pass only a task they created on this display. */
    internal suspend fun removeTask(taskId: Int): Boolean {
        return try {
            arbiter.withRunningLease { running ->
                withContext(Dispatchers.IO) {
                    withTaskLock { taskCleanup.close(running.displayId, listOf(taskId)).removed == 1 }
                }
            }
        } catch (e: PlatformNotRunningException) {
            false
        }
    }

    internal data class AppTaskRemoval(
            val outcome: String,
            val removedCount: Int = 0,
            val protectedCount: Int = 0,
            val failedCount: Int = 0,
    )

    /**
     * Enumerates and removes app tasks under one running-display lease and the restorer's
     * task-move lock. Android can still move tasks between the query and removal calls.
     */
    internal suspend fun removeAppTasks(packageName: String): AppTaskRemoval {
        return try {
            arbiter.withRunningLease { running ->
                if (running.displayId <= Display.DEFAULT_DISPLAY) {
                    return@withRunningLease AppTaskRemoval("display_unavailable")
                }
                val restorer = mainDisplayTasks
                if (restorer == null) {
                    removeAppTasksOnDisplay(running, packageName)
                } else {
                    restorer.withTaskMovesLocked { removeAppTasksOnDisplay(running, packageName) }
                }
            }
        } catch (e: PlatformNotRunningException) {
            AppTaskRemoval("display_unavailable")
        }
    }

    private suspend fun removeAppTasksOnDisplay(
            running: VdState.Running,
            packageName: String,
    ): AppTaskRemoval =
            withContext(Dispatchers.IO) {
                val displayId = running.displayId
                val taskIds = shizuku.rootTaskIdsOnDisplay(displayId, packageName)
                        ?: return@withContext AppTaskRemoval("task_query_failed")
                if (taskIds.isEmpty()) return@withContext AppTaskRemoval("no_tasks_found")
                val protectedIds = taskIdsProtectedFromRemoval(displayId, requireConfirmedHome = true)
                        ?: return@withContext AppTaskRemoval("task_query_failed")
                val removableIds = taskIds - protectedIds
                val protectedCount = taskIds.size - removableIds.size
                if (removableIds.isEmpty()) {
                    return@withContext AppTaskRemoval("protected_tasks", protectedCount = protectedCount)
                }
                var removedCount = 0
                var failedCount = 0
                for (taskId in removableIds) {
                    currentCoroutineContext().ensureActive()
                    if (isDispatchCancelled?.invoke() == true) {
                        return@withContext AppTaskRemoval("session_inactive", removedCount, protectedCount, failedCount)
                    }
                    if (arbiter.state !== running) {
                        return@withContext AppTaskRemoval("display_unavailable", removedCount, protectedCount, failedCount)
                    }
                    if (appController.removeTask(taskId)) removedCount++ else failedCount++
                }
                val outcome = when {
                    failedCount == 0 -> "removed"
                    removedCount == 0 -> "removal_failed"
                    else -> "partially_removed"
                }
                AppTaskRemoval(outcome, removedCount, protectedCount, failedCount)
            }

    /** Root tasks on the main display, front first; null when unreadable. */
    internal suspend fun mainDisplayTasks(): List<ShizukuActivityTaskTransport.RootTask>? =
            appController.mainDisplayTasks()

    /** Moves a root task onto this virtual display. False when it is not running. */
    internal suspend fun moveTaskHere(taskId: Int): Boolean {
        return try {
            arbiter.withRunningLease { withTaskLock { appController.moveTaskHere(taskId) } }
        } catch (e: PlatformNotRunningException) {
            false
        }
    }

    /** Moves a root task to the main display. Works while this display is still up. */
    internal suspend fun moveTaskToMainDisplay(taskId: Int): Boolean =
            withTaskLock {
                appController.moveTaskToMainDisplay(taskId).also { moved ->
                    if (moved) taskTracker.forget(taskId)
                }
            }

    /** Puts a task in front on its display. */
    internal suspend fun moveTaskToFront(taskId: Int): Boolean =
            appController.moveTaskToFront(taskId)

    /** Opens a URL in Chrome on this virtual display. */
    suspend fun openUrlInChrome(url: String): ActionResult {
        return try {
            arbiter.withRunningLease { withTaskLock { appController.openUrlInChrome(url) } }
        } catch (e: PlatformNotRunningException) {
            ActionResult.Failure("Virtual display not running (${e.message})")
        }
    }

    // ── IME Suppression ──────────────────────────────────────────

    /** Actions that can trigger IME on the wrong display. */
    private fun UIAction.mayTriggerIme(): Boolean =
            this is UIAction.ClickNodeAt ||
                    this is UIAction.TapAt ||
                    this is UIAction.LongClickNodeAt ||
                    this is UIAction.LongPressAt ||
                    this is UIAction.SetTextOnNodeAt ||
                    this is UIAction.SetTextOnFocused ||
                    this is UIAction.InjectText

    /** Set SHOW_MODE_HIDDEN to prevent VD-triggered IME from appearing on display 0. */
    private fun setKeyboardHidden() {
        try {
            service.softKeyboardController.setShowMode(
                    AccessibilityService.SHOW_MODE_HIDDEN
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to suppress keyboard", e)
        }
    }

    /** Restore keyboard to auto mode. Safe to call multiple times. */
    private fun setKeyboardAuto() {
        try {
            service.softKeyboardController.setShowMode(
                    AccessibilityService.SHOW_MODE_AUTO
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore keyboard", e)
        }
    }

    /** Check if IME window is visible on the main display (display 0). */
    private fun isKeyboardVisibleOnMainDisplay(): Boolean {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                val allWindows = service.getWindowsOnAllDisplays()
                val mainWindows = allWindows.get(Display.DEFAULT_DISPLAY) ?: return false
                try {
                    mainWindows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                } finally {
                    // Recycle all window objects across all displays
                    for (i in 0 until allWindows.size()) {
                        allWindows.valueAt(i)?.forEach { w ->
                            runCatching { w.recycle() }
                        }
                    }
                }
            } else {
                val windows = service.windows ?: return false
                try {
                    windows.any {
                        it.displayId == Display.DEFAULT_DISPLAY &&
                                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    }
                } finally {
                    windows.forEach { w -> runCatching { w.recycle() } }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    init {
        synchronized(registryLock) { instances[this] = Unit }
    }
}
