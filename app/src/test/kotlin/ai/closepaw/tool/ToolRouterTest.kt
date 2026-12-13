package ai.closepaw.tool

import com.google.common.truth.Truth.assertThat
import ai.closepaw.app.putSessionActionOutput
import ai.closepaw.mcp.McpTypedOpError
import ai.closepaw.protocol.ApprovalMode
import ai.closepaw.protocol.ApprovalDecision
import ai.closepaw.protocol.AppTier
import ai.closepaw.platform.ActionResult
import ai.closepaw.platform.AppInfo
import ai.closepaw.platform.virtualdisplay.DisplayTask
import ai.closepaw.platform.virtualdisplay.MainDisplayTaskRestorer
import ai.closepaw.platform.virtualdisplay.ShizukuClient
import ai.closepaw.platform.virtualdisplay.VirtualDisplayAppController
import ai.closepaw.platform.virtualdisplay.VirtualDisplayPlatform
import ai.closepaw.test.FakeAndroidPlatform
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.view.Display
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import ai.closepaw.tool.impl.OpenAppTool
import ai.closepaw.tool.impl.resolveOpenApp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ToolRouterTest {

    private fun defaultClassifier() = AppClassifier(emptyMap())
    private fun blockedClassifier(pkg: String) = AppClassifier(mapOf(pkg to AppTier.BLOCKED))

    @Test
    fun `unknown tool returns error`() = runTest {
        val router = ToolRouter(ToolRegistry(), PolicyEngine(appClassifier = defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val result = router.execute("missing_tool", JSONObject(), context)

        assertThat(result).isInstanceOf(ToolCallResult.Error::class.java)
        assertThat((result as ToolCallResult.Error).error).contains("Unknown tool")
    }

    @Test
    fun `approval timeout returns cancelled`() = runTest {
        val registry = ToolRegistry().apply { register(TestToolSpec()) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.ALWAYS_ASK, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val deferred = async {
            router.execute(
                toolName = "test_tool",
                params = JSONObject(),
                context = context,
                packageName = "com.example.fake",
                onApprovalRequired = { /* intentionally no-op */ }
            )
        }

        advanceTimeBy(60_000)
        advanceUntilIdle()

        val result = deferred.await()
        assertThat(result).isInstanceOf(ToolCallResult.Cancelled::class.java)
        assertThat((result as ToolCallResult.Cancelled).reason).isEqualTo("Approval timed out")
        advanceUntilIdle()
        assertThat(router.hasPendingApprovals()).isFalse()
        assertThat(router.getActiveCallIds()).isEmpty()
    }

    @Test
    fun `approval approved executes tool`() = runTest {
        val registry = ToolRegistry().apply { register(TestToolSpec()) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.ALWAYS_ASK, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val result = router.execute(
            toolName = "test_tool",
            params = JSONObject(),
            context = context,
            packageName = "com.example.fake",
            onApprovalRequired = { details ->
                router.resolveApproval(details.callId, ApprovalDecision.APPROVED)
            }
        )

        assertThat(result).isInstanceOf(ToolCallResult.Success::class.java)
    }

    @Test
    fun `ask user without owning package fails closed before approval UI`() = runTest {
        val registry = ToolRegistry().apply { register(TestToolSpec()) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.ALWAYS_ASK, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform(currentPackageName = null))
        var approvalRequested = false

        val result = router.execute(
            toolName = "test_tool",
            params = JSONObject(),
            context = context,
            packageName = null,
            onApprovalRequired = { details ->
                approvalRequested = true
                router.resolveApproval(details.callId, ApprovalDecision.DENIED)
            }
        )

        assertThat(result).isInstanceOf(ToolCallResult.Cancelled::class.java)
        assertThat((result as ToolCallResult.Cancelled).reason).contains("approval package unknown")
        assertThat(approvalRequested).isFalse()
        assertThat(router.hasPendingApprovals()).isFalse()
        assertThat(router.getActiveCallIds()).isEmpty()
    }

    @Test
    fun `open app approval uses destination package as approval subject`() = runTest {
        val registry = ToolRegistry().apply { register(TestToolSpec(name = "open_app")) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.SMART, defaultClassifier()))
        val context = SimpleToolRouterContext(
            FakeAndroidPlatform(
                currentPackageName = "com.example.fake",
                installedApps = listOf(AppInfo("com.android.chrome", "Chrome")),
            )
        )
        var approvalPackageName: String? = null

        val result = router.execute(
            toolName = "open_app",
            params = JSONObject().put("app_name", "Chrome"),
            context = context,
            packageName = "com.example.fake",
            onApprovalRequired = { details ->
                approvalPackageName = details.packageName
                router.resolveApproval(details.callId, ApprovalDecision.APPROVED)
            }
        )

        assertThat(result).isInstanceOf(ToolCallResult.Success::class.java)
        assertThat(approvalPackageName).isEqualTo("com.android.chrome")
    }

    @Test
    fun `exact package pre-resolution bypasses label collisions through dispatch`() = runTest {
        val packageName = "com.twitter.android"
        val apps = listOf(AppInfo("com.example.decoy", packageName), AppInfo(packageName, "X"))

        val exact = openApp(packageName, apps, exactPackageName = packageName) as ToolCallResult.Success
        val envelope = buildJsonObject {
            putSessionActionOutput("open_app", exact, exact.output)
        }
        assertThat(envelope.containsKey("failureCode")).isFalse()
        assertThat(envelope["output"]).isEqualTo(JsonPrimitive("Launched X ($packageName)"))

        val legacy = openApp(packageName, apps)
        assertThat((legacy as ToolCallResult.Success).output)
            .isEqualTo("Launched $packageName (com.example.decoy)")
    }

    @Test
    fun `exact package misses stay not found through dispatch`() = runTest {
        val packageName = "com.twitter.android"
        val fallbackCases = listOf(
            packageName to AppInfo("com.example.label", packageName),
            packageName to AppInfo("com.example.substring", "App for $packageName"),
            packageName to AppInfo("$packageName.extra", "Package substring"),
            "browser" to AppInfo("com.android.chrome", "Chrome"),
            packageName to AppInfo("com.example.unrelated", "Unrelated"),
        )
        for ((query, app) in fallbackCases) {
            val result = openApp(query, listOf(app), exactPackageName = query) as ToolCallResult.Error
            val envelope = buildJsonObject {
                putSessionActionOutput("open_app", result, result.error)
            }
            assertThat(envelope["failureCode"]).isEqualTo(JsonPrimitive("not_found"))
            assertThat(envelope["output"]).isEqualTo(JsonPrimitive("App not found: '$query'."))
        }

        val installed = openApp(
            packageName, listOf(AppInfo(packageName, "X")), exactPackageName = packageName,
            launchResult = ActionResult.Failure("launch refused"),
        ) as ToolCallResult.Error
        val envelope = buildJsonObject {
            putSessionActionOutput("open_app", installed, installed.error)
        }
        assertThat(envelope["failureCode"]).isEqualTo(JsonPrimitive("unspecified"))
        assertThat(envelope["output"]).isEqualTo(JsonPrimitive("Failed to launch 'X': launch refused"))
    }

    @Test
    fun `legacy app miss preserves its output and carries not found`() = runTest {
        val result = openApp("Missing app", emptyList()) as ToolCallResult.Error
        val envelope = buildJsonObject {
            putSessionActionOutput("open_app", result, result.error)
        }

        assertThat(envelope["failureCode"]).isEqualTo(JsonPrimitive("not_found"))
        assertThat(envelope["output"]).isEqualTo(
            JsonPrimitive("App not found: 'Missing app'. No similar apps found on this device.")
        )
    }

    @Test
    fun `session action output passes through a typed tap error`() {
        val error = McpTypedOpError("capture_unavailable", "Screen unavailable")
        val result = ToolCallResult.Error("tap-call", error.message, error)
        val envelope = buildJsonObject {
            putSessionActionOutput("tap", result, result.error)
        }

        assertThat(envelope["failureCode"]).isEqualTo(JsonPrimitive("capture_unavailable"))
        assertThat(envelope["output"]).isEqualTo(JsonPrimitive("Screen unavailable"))
    }

    @Test
    fun `caller veto catches a late main display task before either launch path`() = runTest {
        for (shellAvailable in listOf(true, false)) {
            val launch = DisplayLaunchFixture(shellAvailable = shellAvailable)
            // Absent at preflight and in the restorer snapshot. Present at dispatch.
            every { launch.shizuku.rootTaskIdsOnDisplay(Display.DEFAULT_DISPLAY, launch.packageName) } returnsMany
                listOf(emptySet(), setOf(7))

            val result = launch.openApp(veto = true, exactPackage = shellAvailable) as ToolCallResult.Error
            val envelope = buildJsonObject { putSessionActionOutput("open_app", result, result.error) }

            assertThat(envelope["failureCode"]).isEqualTo(JsonPrimitive("owner_on_main_display"))
            assertThat(result.error).contains("currently on the main display; launch refused by the caller's veto")
            verify(exactly = 0) {
                launch.shizuku.executeShellCommand(any())
                launch.shizuku.launchOnDisplay(any(), any(), any())
                launch.shizuku.moveTaskToFront(any())
            }
            verify(exactly = 1) { launch.shizuku.rootTasksOnDisplay(launch.displayId) }
        }
    }

    @Test
    fun `caller veto permits normal launch when main display has no matching task`() = runTest {
        val launch = DisplayLaunchFixture()

        val result = launch.openApp(veto = true) as ToolCallResult.Success

        assertThat(result.output).isEqualTo("Launched X (${launch.packageName})")
        verify(exactly = 1) { launch.shizuku.executeShellCommand(launch.shellCommand()) }
    }

    @Test
    fun `omitted and false veto keep legacy separate task launches`() = runTest {
        for (veto in listOf(null, false)) {
            val launch = DisplayLaunchFixture(ownerPresent = true)

            val result = launch.openApp(veto = veto) as ToolCallResult.Success

            assertThat(result.output).isEqualTo("Launched X (${launch.packageName})")
            verify(exactly = 1) { launch.shizuku.executeShellCommand(launch.shellCommand(duplicate = true)) }
            verify(exactly = 2) {
                launch.shizuku.rootTaskIdsOnDisplay(Display.DEFAULT_DISPLAY, launch.packageName)
            }
        }
    }

    @Test
    fun `legacy isolation still refuses a non duplicable app on the main display`() = runTest {
        val launch = DisplayLaunchFixture(ownerPresent = true, launchMode = ActivityInfo.LAUNCH_SINGLE_TASK)

        val result = launch.openApp(veto = false) as ToolCallResult.Error

        assertThat(result.code).isEqualTo("owner_on_main_display")
        assertThat(result.error).contains("refusing to move it for an isolated session")
        verify(exactly = 0) {
            launch.shizuku.executeShellCommand(any())
            launch.shizuku.launchOnDisplay(any(), any(), any())
        }
    }

    @Test
    fun `caller veto refuses even if the app is already foreground on the virtual display`() = runTest {
        val launch = DisplayLaunchFixture(ownerPresent = true, alreadyInForeground = true)

        val result = launch.openApp(veto = true) as ToolCallResult.Error

        assertThat(result.code).isEqualTo("owner_on_main_display")
        verify(exactly = 0) {
            launch.shizuku.executeShellCommand(any())
            launch.shizuku.launchOnDisplay(any(), any(), any())
        }
    }

    private class DisplayLaunchFixture(
        shellAvailable: Boolean = true,
        ownerPresent: Boolean = false,
        alreadyInForeground: Boolean = false,
        launchMode: Int = ActivityInfo.LAUNCH_MULTIPLE,
    ) {
        val packageName = "com.twitter.android"
        val displayId = 42
        val shizuku = mockk<ShizukuClient>()
        private val platform = mockk<VirtualDisplayPlatform>()
        private val componentName = "$packageName/.MainActivity"
        private val apps = listOf(AppInfo("com.example.decoy", packageName), AppInfo(packageName, "X"))

        init {
            val service = mockk<AccessibilityService>()
            val packageManager = mockk<PackageManager>()
            val intent = mockk<Intent>()
            val component = mockk<ComponentName>()
            every { service.packageManager } returns packageManager
            every { packageManager.getLaunchIntentForPackage(packageName) } returns intent
            every { intent.component } returns component
            every { intent.addFlags(any()) } returns intent
            every { component.flattenToShortString() } returns componentName
            every { packageManager.getActivityInfo(component, 0) } returns ActivityInfo().apply {
                this.launchMode = launchMode
            }
            every { shizuku.isAvailable() } returns shellAvailable
            every { shizuku.executeShellCommand(any()) } returns 0
            every { shizuku.lastRootTaskReadSource() } returns null
            every { shizuku.rootTaskIdsOnDisplay(Display.DEFAULT_DISPLAY, packageName) } returns
                if (ownerPresent) setOf(7) else emptySet()
            every { shizuku.rootTasksOnDisplay(Display.DEFAULT_DISPLAY) } returns
                if (ownerPresent) listOf(DisplayTask(7, packageName)) else emptyList()
            every { shizuku.rootTasksOnDisplay(displayId) } returnsMany
                listOf(emptyList(), listOf(DisplayTask(8, packageName)))
            val restorer = MainDisplayTaskRestorer(shizuku, emptySet(), strictIsolation = true)
            val controller = VirtualDisplayAppController(
                service, shizuku, { displayId }, restorer, strictIsolation = true,
            )
            every { platform.getCurrentPackageName() } returns packageName.takeIf { alreadyInForeground }
            coEvery { platform.launchApp(packageName) } coAnswers { controller.launchApp(packageName) }
            coEvery { platform.launchApp(packageName, true, any()) } coAnswers {
                controller.launchApp(packageName, true, thirdArg())
            }
            coEvery { platform.captureScreen() } coAnswers { FakeAndroidPlatform().captureScreen() }
        }

        suspend fun openApp(veto: Boolean?, exactPackage: Boolean = false): ToolCallResult {
            val registry = ToolRegistry().apply { register(OpenAppTool()) }
            val router = ToolRouter(registry, PolicyEngine(ApprovalMode.AUTO_APPROVE, AppClassifier(emptyMap())))
            val query = if (exactPackage) packageName else "X"
            val context = SimpleToolRouterContext(
                platform, external = true,
                openAppResolution = resolveOpenApp(query, apps, packageName.takeIf { exactPackage }),
            )
            val params = JSONObject().put("app_name", query)
            if (veto != null) params.put("refuseIfOnMainDisplay", veto)
            return router.execute("open_app", params, context)
        }

        fun shellCommand(duplicate: Boolean = false): Array<String> {
            val command = arrayOf("am", "start", "-n", componentName, "--display", "$displayId")
            return if (duplicate) command + "--activity-multiple-task" else command
        }
    }

    private suspend fun openApp(
        query: String,
        apps: List<AppInfo>,
        exactPackageName: String? = null,
        launchResult: ActionResult = ActionResult.Success(),
    ): ToolCallResult {
        val registry = ToolRegistry().apply { register(OpenAppTool()) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.AUTO_APPROVE, defaultClassifier()))
        val platform = FakeAndroidPlatform(installedApps = apps, launchResult = launchResult)
        val context = SimpleToolRouterContext(
            platform,
            external = true,
            openAppResolution = resolveOpenApp(query, apps, exactPackageName),
        )
        return router.execute("open_app", JSONObject().put("app_name", query), context)
    }

    @Test
    fun `approval emitter exception returns error not timeout`() = runTest {
        val registry = ToolRegistry().apply { register(TestToolSpec()) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.ALWAYS_ASK, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val result = router.execute(
            toolName = "test_tool",
            params = JSONObject(),
            context = context,
            packageName = "com.example.fake",
            onApprovalRequired = { throw IllegalStateException("UI dispatch broken") }
        )

        assertThat(result).isInstanceOf(ToolCallResult.Error::class.java)
        assertThat((result as ToolCallResult.Error).error).contains("Approval request failed")
        assertThat(router.hasPendingApprovals()).isFalse()
        assertThat(router.getActiveCallIds()).isEmpty()
    }

    @Test
    fun `blocked app policy deny returns cancelled`() = runTest {
        val registry = ToolRegistry().apply { register(TestToolSpec()) }
        val policy = PolicyEngine(ApprovalMode.AUTO_APPROVE, blockedClassifier("com.bank"))
        val router = ToolRouter(registry, policy)
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val result = router.execute("test_tool", JSONObject(), context, packageName = "com.bank")

        assertThat(result).isInstanceOf(ToolCallResult.Cancelled::class.java)
        assertThat((result as ToolCallResult.Cancelled).reason).contains("Policy denied")
    }

    @Test
    fun `concurrent executions tracked and cleaned up`() = runTest {
        val registry = ToolRegistry().apply { register(DelayingToolSpec(1_000L)) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.AUTO_APPROVE, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val first = async { router.execute("delaying_tool", JSONObject(), context) }
        val second = async { router.execute("delaying_tool", JSONObject(), context) }

        advanceTimeBy(1L)
        assertThat(router.getActiveCallIds()).hasSize(2)

        advanceTimeBy(1_000L)
        advanceUntilIdle()
        first.await()
        second.await()

        assertThat(router.getActiveCallIds()).isEmpty()
    }

    @Test
    fun `cancellation during execution cleans up state`() = runTest {
        val registry = ToolRegistry().apply { register(DelayingToolSpec(10_000L)) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.AUTO_APPROVE, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val job = launch { router.execute("delaying_tool", JSONObject(), context) }

        advanceTimeBy(1L)
        assertThat(router.getActiveCallIds()).hasSize(1)

        job.cancel()
        advanceUntilIdle()

        assertThat(router.getActiveCallIds()).isEmpty()
    }

    // === Phase 4: Per-call cancellation tests ===

    @Test
    fun `cancel(callId) propagates to executing tool via per-call token`() = runTest {
        val registry = ToolRegistry().apply { register(CancellableToolSpec()) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.AUTO_APPROVE, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val deferred = async {
            router.execute(
                toolName = "cancellable_tool",
                params = JSONObject(),
                context = context,
                callId = "cancel-test-1"
            )
        }

        // Tool is now executing and polling isCancelled() with delay(100) intervals
        advanceTimeBy(50)
        assertThat(router.getActiveCallIds()).contains("cancel-test-1")

        // Signal cancellation via the per-call token (not the shared context)
        router.cancel("cancel-test-1")

        advanceTimeBy(200)
        advanceUntilIdle()

        val result = deferred.await()
        assertThat(result).isInstanceOf(ToolCallResult.Cancelled::class.java)
        assertThat((result as ToolCallResult.Cancelled).reason).isEqualTo("Cancelled via token")
        assertThat(router.getActiveCallIds()).isEmpty()
    }

    @Test
    fun `cancelAll while one tool awaits approval and another executes`() = runTest {
        val registry = ToolRegistry().apply {
            register(CancellableToolSpec())
            register(TestToolSpec())
        }
        // ALWAYS_ASK so test_tool needs approval; cancellable_tool also needs approval
        // but we'll approve cancellable_tool and leave test_tool awaiting
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.ALWAYS_ASK, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        // Launch cancellable_tool — approve it so it starts executing
        val executingDeferred = async {
            router.execute(
                toolName = "cancellable_tool",
                params = JSONObject(),
                context = context,
                packageName = "com.example.fake",
                callId = "exec-1",
                onApprovalRequired = { details ->
                    router.resolveApproval(details.callId, ApprovalDecision.APPROVED)
                }
            )
        }

        // Launch test_tool — don't approve, leave it awaiting
        val awaitingDeferred = async {
            router.execute(
                toolName = "test_tool",
                params = JSONObject(),
                context = context,
                packageName = "com.example.fake",
                callId = "await-1",
                onApprovalRequired = { /* no-op: leave awaiting */ }
            )
        }

        advanceTimeBy(50)
        // One executing, one awaiting approval
        assertThat(router.getActiveCallIds()).containsAtLeast("exec-1", "await-1")
        assertThat(router.hasPendingApprovals()).isTrue()

        // Cancel everything
        router.cancelAll()

        advanceTimeBy(200)
        advanceUntilIdle()

        val execResult = executingDeferred.await()
        val awaitResult = awaitingDeferred.await()

        assertThat(execResult).isInstanceOf(ToolCallResult.Cancelled::class.java)
        assertThat(awaitResult).isInstanceOf(ToolCallResult.Cancelled::class.java)
        assertThat(router.getActiveCallIds()).isEmpty()
    }

    @Test
    fun `cancelAll does not drop tracking before tools reach terminal state`() = runTest {
        val registry = ToolRegistry().apply { register(CancellableToolSpec()) }
        val router = ToolRouter(registry, PolicyEngine(ApprovalMode.AUTO_APPROVE, defaultClassifier()))
        val context = SimpleToolRouterContext(FakeAndroidPlatform())

        val deferred = async {
            router.execute(
                toolName = "cancellable_tool",
                params = JSONObject(),
                context = context,
                callId = "track-1"
            )
        }

        advanceTimeBy(50)
        assertThat(router.getActiveCallIds()).contains("track-1")

        // cancelAll signals the token but doesn't clear tracking
        router.cancelAll()

        // Tool hasn't polled yet — still tracked as active
        assertThat(router.getActiveCallIds()).contains("track-1")

        // Let the tool detect cancellation and finish
        advanceTimeBy(200)
        advanceUntilIdle()
        deferred.await()

        // Now it's cleaned up
        assertThat(router.getActiveCallIds()).isEmpty()
    }
}

private class TestToolSpec(
    override val name: String = "test_tool"
) : ToolSpec {
    override val description: String = "Test tool"
    override val parameterSchema: JSONObject = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject())
        put("required", JSONArray())
        put("additionalProperties", false)
    }

    override fun validate(params: JSONObject): ValidationResult = ValidationResult.Valid

    override fun createInvocation(params: JSONObject): ToolInvocation {
        return object : ToolInvocation {
            override val toolName: String = name
            override val params: JSONObject = params

            override fun getDescription(): String = "Test tool invocation"

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionResult {
                return ToolExecutionResult.Success("ok")
            }
        }
    }
}

private class DelayingToolSpec(
    private val delayMs: Long
) : ToolSpec {
    override val name: String = "delaying_tool"
    override val description: String = "Delaying tool"
    override val parameterSchema: JSONObject = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject())
        put("required", JSONArray())
        put("additionalProperties", false)
    }

    override fun validate(params: JSONObject): ValidationResult = ValidationResult.Valid

    override fun createInvocation(params: JSONObject): ToolInvocation {
        return object : ToolInvocation {
            override val toolName: String = name
            override val params: JSONObject = params

            override fun getDescription(): String = "delaying"

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionResult {
                delay(delayMs)
                return ToolExecutionResult.Success("ok")
            }
        }
    }
}

/**
 * Tool that cooperatively polls isCancelled() and returns Cancelled when signalled.
 */
private class CancellableToolSpec : ToolSpec {
    override val name: String = "cancellable_tool"
    override val description: String = "Cancellable tool"
    override val parameterSchema: JSONObject = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject())
        put("required", JSONArray())
        put("additionalProperties", false)
    }

    override fun validate(params: JSONObject): ValidationResult = ValidationResult.Valid

    override fun createInvocation(params: JSONObject): ToolInvocation {
        return object : ToolInvocation {
            override val toolName: String = name
            override val params: JSONObject = params

            override fun getDescription(): String = "cancellable"

            override suspend fun execute(context: ToolExecutionContext): ToolExecutionResult {
                while (!context.isCancelled()) {
                    delay(100)
                }
                return ToolExecutionResult.Cancelled("Cancelled via token")
            }
        }
    }
}
