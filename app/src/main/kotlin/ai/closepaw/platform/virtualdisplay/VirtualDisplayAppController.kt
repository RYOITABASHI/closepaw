package ai.closepaw.platform.virtualdisplay

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import ai.closepaw.platform.ActionResult
import ai.closepaw.platform.AppInfo
import ai.closepaw.platform.AppLaunchFailureCode
import ai.closepaw.platform.AppManager
import ai.closepaw.browser.setup.ChromeFlagDeepLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** App-level operations on the virtual display (launch/list apps). */
internal class VirtualDisplayAppController(
        private val service: AccessibilityService,
        private val shizuku: ShizukuClient,
        private val displayIdProvider: () -> Int,
        /** Shelly background runs only: keeps display 0's tasks where the user left them. */
        private val mainDisplayTasks: MainDisplayTaskRestorer? = null,
        private val strictIsolation: Boolean = false,
        private val tracker: VdTaskTracker? = null,
        private val isDispatchCancelled: (() -> Boolean)? = null,
) {
        companion object {
                private const val TAG = "VDAppController"

        }

        /** Chrome's root task ids on this display, or null when they cannot be read. */
        suspend fun chromeTaskIds(): Set<Int>? {
                val displayId = displayIdProvider()
                return withContext(Dispatchers.IO) {
                        shizuku.rootTaskIdsOnDisplay(
                                displayId, ChromeFlagDeepLink.CHROME_PACKAGE, requireHelper = true,
                        )
                }
        }

        /** Removes one task by id. The caller must verify its ownership or session-display scope. */
        suspend fun removeTask(taskId: Int): Boolean =
                withContext(Dispatchers.IO) { shizuku.removeRootTask(taskId) }

        private val mainDisplayTaskReader by lazy { MainDisplayTaskReader(service, shizuku) }

        private data class Launcher(val intent: Intent, val component: ComponentName?)

        /** Root tasks on the main display, the one in front first; null when unreadable. */
        suspend fun mainDisplayTasks(): List<ShizukuActivityTaskTransport.RootTask>? =
                mainDisplayTaskReader.read()

        /** Moves a root task (with its windows) onto this display. */
        suspend fun moveTaskHere(taskId: Int): Boolean {
                val displayId = displayIdProvider()
                return withContext(Dispatchers.IO) { shizuku.moveRootTaskToDisplay(taskId, displayId) }
        }

        /** Moves a root task back to the main display. */
        suspend fun moveTaskToMainDisplay(taskId: Int): Boolean =
                withContext(Dispatchers.IO) {
                        shizuku.moveRootTaskToDisplay(taskId, Display.DEFAULT_DISPLAY)
                }

        /** Puts a task in front on its display. */
        suspend fun moveTaskToFront(taskId: Int): Boolean =
                withContext(Dispatchers.IO) { shizuku.moveTaskToFront(taskId) }

        suspend fun getInstalledApps(): List<AppInfo> {
                return withContext(Dispatchers.IO) {
                        try {
                                AppManager.getInstalledApps(service.packageManager)
                        } catch (e: Exception) {
                                Log.e(TAG, "Failed to get installed apps", e)
                                emptyList()
                        }
                }
        }

        /** Brings Chrome onto this display without opening a tab. */
        suspend fun showChrome(): ActionResult = startChrome(emptyArray())

        /** Opens [url] in Chrome on this display, as a new tab. Argv only, no shell parsing. */
        suspend fun openUrlInChrome(url: String): ActionResult =
                startChrome(arrayOf("-a", "android.intent.action.VIEW", "-d", url))

        private suspend fun reuse(packageName: String, displayId: Int): ActionResult? {
                val task = tracker?.newest(displayId, packageName) ?: return null
                if (task.taskId in mainDisplayTasks?.protectedTaskIds().orEmpty()) return null
                if (isDispatchCancelled?.invoke() == true) return ActionResult.Cancelled("Cancelled before reuse")
                if (!moveTaskToFront(task.taskId)) return ActionResult.Failure("Could not restore VD task")
                return verifyLaunchSurfaced(packageName, displayId)
                        ?: ActionResult.Success("Reused task on display $displayId")
        }

        private fun launchRecord(ids: Set<Int>?, pkg: String, displayId: Int, origin: VdTaskTracker.Origin) =
                ids?.let { VdTaskTracker.Launch(it, pkg, displayId, SystemClock.elapsedRealtime(), origin) }

        private suspend fun startChrome(intentArgs: Array<String>): ActionResult {
                val displayId = displayIdProvider()
                return withContext(Dispatchers.IO) {
                        val component =
                                "${ChromeFlagDeepLink.CHROME_PACKAGE}/${ChromeFlagDeepLink.CHROME_MAIN_ACTIVITY}"
                        val command =
                                arrayOf("am", "start") +
                                        intentArgs +
                                        arrayOf("-n", component, "--display", "$displayId")
                        val pkg = ChromeFlagDeepLink.CHROME_PACKAGE
                        var before = tracker?.snapshot(displayId)
                        // A VIEW intent carries a URL that foregrounding alone cannot deliver.
                        if (before != null) {
                                reuse(pkg, displayId)?.let {
                                        if (intentArgs.isEmpty() || it !is ActionResult.Success) return@withContext it
                                        before = tracker?.snapshot(displayId)
                                }
                        }
                        val launch = launchRecord(before, pkg, displayId, VdTaskTracker.Origin.CHROME)
                        val code = shizuku.executeQuietShellCommand(command)
                        if (code != 0) return@withContext ActionResult.Failure("am start failed with code $code")

                        verifyLaunchSurfaced(pkg, displayId, launch)
                                ?: ActionResult.Success("Opened Chrome on display $displayId")
                }
        }

        suspend fun launchApp(
                packageName: String,
                refuseIfOnMainDisplay: Boolean = false,
                alreadyInForeground: Boolean = false,
        ): ActionResult {
                val displayId = displayIdProvider()
                val target = LaunchTargetBinding(
                        packageName,
                        resolve = {
                                service.packageManager.getLaunchIntentForPackage(packageName)
                                        ?.let { Launcher(it, it.component) }
                        },
                        identify = { it.component?.flattenToShortString()?.launchIdentity() },
                )
                val canDuplicate = lazy { target.target?.component?.let(::canLaunchInSeparateTask) }
                var forceNewTask = false
                if (strictIsolation || refuseIfOnMainDisplay) {
                        val mainTaskIds = withContext(Dispatchers.IO) {
                                shizuku.rootTaskIdsOnDisplay(Display.DEFAULT_DISPLAY, packageName)
                        } ?: return ActionResult.Failure(
                                "Could not verify main-display tasks for an isolated session: $packageName",
                                AppLaunchFailureCode.UNVERIFIABLE,
                        )
                        if (mainTaskIds.isNotEmpty()) {
                                if (refuseIfOnMainDisplay) return ActionResult.Failure(
                                        callerVetoMessage(packageName), AppLaunchFailureCode.OWNER_ON_MAIN_DISPLAY,
                                )
                                val duplicable = withContext(Dispatchers.IO) {
                                        canDuplicate.value
                                } ?: return ActionResult.Failure(
                                        "Could not verify the launch activity for an isolated session: $packageName",
                                        AppLaunchFailureCode.UNVERIFIABLE,
                                )
                                if (!duplicable) {
                                        return ActionResult.Failure(
                                                "App is open on the main display; refusing to move it for an isolated session: $packageName",
                                                AppLaunchFailureCode.OWNER_ON_MAIN_DISPLAY,
                                        )
                                }
                                forceNewTask = true
                        }
                }
                if (alreadyInForeground) return ActionResult.Success("App is already in the foreground")
                return try {
                        val restorer = mainDisplayTasks ?: return launchApp(
                                packageName, displayId, forceNewTask, refuseIfOnMainDisplay, target, canDuplicate,
                        )
                        restorer.aroundLaunch(
                                packageName,
                                displayId,
                                launchGate = if (strictIsolation || refuseIfOnMainDisplay) { mainTasks ->
                                        if (mainTasks.none { it.packageName == packageName }) null
                                        else if (refuseIfOnMainDisplay) callerVetoMessage(packageName)
                                        else if (withContext(Dispatchers.IO) { canDuplicate.value } != true) {
                                                "App is open on the main display; refusing to move it for an isolated session: $packageName"
                                        } else null
                                } else null,
                        ) { newTask ->
                                launchApp(
                                        packageName, displayId, forceNewTask || newTask, refuseIfOnMainDisplay,
                                        target, canDuplicate,
                                )
                        }
                } catch (e: LaunchRefusedException) {
                        ActionResult.Failure(e.reason, e.code)
                }
        }

        private fun callerVetoMessage(packageName: String): String =
                "App is currently on the main display; launch refused by the caller's veto: $packageName"

        private fun String.launchIdentity(): LaunchComponent? {
                val separator = indexOf('/')
                if (separator <= 0 || separator == lastIndex) return null
                val packageName = substring(0, separator)
                val shortClassName = substring(separator + 1)
                val className = if (shortClassName.startsWith('.')) packageName + shortClassName else shortClassName
                return LaunchComponent(packageName, className)
        }

        private fun canLaunchInSeparateTask(component: ComponentName): Boolean? {
                val activity = try {
                        service.packageManager.getActivityInfo(component, 0)
                } catch (_: PackageManager.NameNotFoundException) {
                        return null
                }
                return when (activity.launchMode) {
                        ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE -> false
                        ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK -> true
                        else -> activity.documentLaunchMode != ActivityInfo.DOCUMENT_LAUNCH_NEVER
                }
        }

        /**
         * [newTask] adds FLAG_ACTIVITY_MULTIPLE_TASK to the shell launch so an app whose task is on
         * display 0 gets a separate task here instead of having that task moved off display 0
         * (singleTask / singleInstance activities ignore the flag; see [MainDisplayTaskGuard]).
         */
        private suspend fun launchApp(
                packageName: String,
                displayId: Int,
                newTask: Boolean,
                refuseIfOnMainDisplay: Boolean,
                target: LaunchTargetBinding<Launcher>,
                canDuplicate: Lazy<Boolean?>,
        ): ActionResult {
                return withContext(Dispatchers.IO) {
                        var shellLaunchAttempted = false
                        try {
                                val launchIntent = target.target?.intent ?: return@withContext ActionResult.Failure(
                                        "App not found or not launchable: $packageName",
                                        AppLaunchFailureCode.NOT_LAUNCHABLE,
                                )

                                fun verifyDispatchComponent(candidate: String?) {
                                        target.dispatchFailure(candidate?.launchIdentity())?.let {
                                                throw LaunchRefusedException(it.reason, checkNotNull(it.code))
                                        }
                                }

                                val component = launchIntent.component
                                val shizukuAvailable = shizuku.isAvailable()
                                Log.d(
                                        TAG,
                                        "launchApp: component=$component, shizukuAvailable=$shizukuAvailable"
                                )

                                // The restorer's sample precedes this dispatcher hop and intent lookup.
                                // Check again on the launch thread before each possible dispatch.
                                fun requiresSeparateTask(): Boolean {
                                        if (!strictIsolation && !refuseIfOnMainDisplay) return false
                                        val tasks = shizuku.rootTaskIdsOnDisplay(Display.DEFAULT_DISPLAY, packageName)
                                                ?: throw LaunchRefusedException(
                                                        "Could not revalidate main-display tasks for an isolated launch",
                                                        AppLaunchFailureCode.UNVERIFIABLE,
                                                )
                                        if (tasks.isEmpty()) return false
                                        if (refuseIfOnMainDisplay) {
                                                throw LaunchRefusedException(
                                                        callerVetoMessage(packageName),
                                                        AppLaunchFailureCode.OWNER_ON_MAIN_DISPLAY,
                                                )
                                        }
                                        if (canDuplicate.value != true) {
                                                throw LaunchRefusedException(
                                                        "App is open on the main display; refusing to move it for an isolated session: $packageName",
                                                        AppLaunchFailureCode.OWNER_ON_MAIN_DISPLAY,
                                                )
                                        }
                                        return true
                                }

                                var before = tracker?.snapshot(displayId)
                                if (before != null) reuse(packageName, displayId)?.let { return@withContext it }
                                var launch: VdTaskTracker.Launch? = null
                                var dispatchedMessage: String? = null
                                if (component != null && shizukuAvailable) {
                                        Log.d(TAG, "Launching $component on display $displayId via shell")
                                        val mustDuplicate = requiresSeparateTask()
                                        val flattenedComponent = component.flattenToShortString()
                                        verifyDispatchComponent(flattenedComponent)
                                        val cmd =
                                                arrayOf(
                                                        "am",
                                                        "start",
                                                        "-n",
                                                        flattenedComponent,
                                                        "--display",
                                                        "$displayId"
                                                ) + (if (newTask || mustDuplicate) arrayOf("--activity-multiple-task") else emptyArray<String>())
                                        if (isDispatchCancelled?.invoke() == true) {
                                                return@withContext ActionResult.Cancelled("Cancelled before launch")
                                        }
                                        launch = launchRecord(before, packageName, displayId, VdTaskTracker.Origin.SHELL)
                                        shellLaunchAttempted = true
                                        val code = shizuku.executeShellCommand(cmd)
                                        if (code == 0) {
                                                dispatchedMessage = "Launched $flattenedComponent on display $displayId (shell)"
                                        } else {
                                                Log.w(
                                                        TAG,
                                                        "Shell launch failed (code $code), falling back to intent"
                                                )
                                        }
                                }

                                if (dispatchedMessage == null) {
                                        if (shellLaunchAttempted) {
                                                before = tracker?.snapshot(displayId)
                                        }
                                        val mustDuplicate = requiresSeparateTask()
                                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        if (newTask || mustDuplicate) {
                                                launchIntent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                                        } else {
                                                launchIntent.removeFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                                        }
                                        launch = launchRecord(before, packageName, displayId, VdTaskTracker.Origin.INTENT)
                                        if (isDispatchCancelled?.invoke() == true) {
                                                return@withContext ActionResult.Cancelled("Cancelled before launch")
                                        }
                                        verifyDispatchComponent(launchIntent.component?.flattenToShortString())
                                        shizuku.launchOnDisplay(service, launchIntent, displayId)
                                        dispatchedMessage = "Launched $packageName on display $displayId (intent)"
                                }

                                verifyLaunchSurfaced(checkNotNull(target.component).packageName, displayId, launch)
                                        ?.let { return@withContext it }
                                ActionResult.Success(dispatchedMessage)
                        } catch (e: LaunchRefusedException) {
                                // Keep restoration tracking after a shell launch attempt, even if
                                // revalidation subsequently vetoes the intent fallback.
                                if (refuseIfOnMainDisplay && !shellLaunchAttempted) throw e
                                ActionResult.Failure(e.reason, e.code)
                        } catch (e: Exception) {
                                Log.e(TAG, "Failed to launch $packageName on display $displayId", e)
                                ActionResult.Failure("Failed to launch $packageName: ${e.message}")
                        }
                }
        }

        /**
         * An `am start` exit code of 0 confirms intent delivery. When the app has an existing
         * task, Android can reparent it to the virtual display while leaving another task on top.
         * Require an observation of the target in front before reporting launch success.
         * [LaunchSurfacingLimits.TIMEOUT_MS] is a wall-clock window on the elapsed-time clock.
         * No observation starts at or after the deadline, and observations completed at or
         * after it are discarded. Verification may return after the deadline by at most the
         * latency of one observation or move already in flight when the deadline passed.
         */
        private suspend fun verifyLaunchSurfaced(
                packageName: String,
                displayId: Int,
                launch: VdTaskTracker.Launch? = null,
        ): ActionResult? {
                var pending = launch
                val deadlineMs = LaunchSurfacing.deadlineMs(SystemClock.elapsedRealtime())
                val cancelledMessage = "Cancelled while verifying launch of $packageName"
                var sawTargetTask = false
                var sawReadableObservation = false
                while (true) {
                        if (isDispatchCancelled?.invoke() == true) {
                                return ActionResult.Cancelled(cancelledMessage)
                        }
                        if (!LaunchSurfacing.mayStartOperation(SystemClock.elapsedRealtime(), deadlineMs)) break

                        val tasks = shizuku.rootTasksOnDisplay(displayId)
                        val completedMs = SystemClock.elapsedRealtime()
                        if (!LaunchSurfacing.observationCounts(completedMs, deadlineMs)) break
                        if (tasks == null) pending = null
                        if (tasks != null) {
                                tracker?.observe(displayId, tasks)
                                if (tasks.any { it.packageName == packageName && !it.pinned }) {
                                        pending?.let { tracker?.register(it, tasks) }
                                        pending = null
                                }
                                sawReadableObservation = true
                                when (val assessment = LaunchSurfacing.assess(tasks, packageName)) {
                                        LaunchSurfacingAssessment.Surfaced -> return null
                                        is LaunchSurfacingAssessment.PresentNotFront -> {
                                                sawTargetTask = true
                                                if (!LaunchSurfacing.mayStartOperation(SystemClock.elapsedRealtime(), deadlineMs)) break
                                                moveTaskToFront(assessment.taskId)
                                        }
                                        LaunchSurfacingAssessment.Absent -> Unit
                                }
                        }

                        val delayMs = LaunchSurfacing.nextPollDelayMs(SystemClock.elapsedRealtime(), deadlineMs)
                        if (delayMs <= 0) break
                        delay(delayMs)
                        if (isDispatchCancelled?.invoke() == true) {
                                return ActionResult.Cancelled(cancelledMessage)
                        }
                }

                if (isDispatchCancelled?.invoke() == true) {
                        return ActionResult.Cancelled(cancelledMessage)
                }
                return when (LaunchSurfacing.failureKind(sawTargetTask, sawReadableObservation)) {
                        LaunchSurfacingFailure.NEVER_APPEARED -> ActionResult.Failure(
                                "Launch delivered but $packageName never appeared on display $displayId",
                                AppLaunchFailureCode.LAUNCH_NOT_SURFACED,
                        )
                        LaunchSurfacingFailure.NOT_BROUGHT_TO_FRONT -> ActionResult.Failure(
                                "Launch delivered but $packageName did not come to the front on display $displayId",
                                AppLaunchFailureCode.LAUNCH_NOT_SURFACED,
                        )
                        LaunchSurfacingFailure.UNVERIFIABLE -> ActionResult.Failure(
                                "Launch delivered but surfacing of $packageName on display $displayId could not be verified",
                                AppLaunchFailureCode.UNVERIFIABLE,
                        )
                }
        }
}
