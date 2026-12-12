package ai.closepaw.app

import ai.closepaw.browser.cdp.shizuku.IChromeDevtoolsUserService
import ai.closepaw.browser.cdp.shizuku.LogcatReply
import ai.closepaw.browser.cdp.shizuku.readBoundedLogcat
import ai.closepaw.mcp.McpTypedOpError
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class McpLogcatTest {
    @Test
    fun missingUserServiceFailsExplicitly() {
        val ops = McpDeviceOps(mockk(), obtainLogcatService = { null }) {}
        val error = assertThrows(McpTypedOpError::class.java) {
            ops.call("read_logcat", JsonObject(emptyMap()))
        }
        assertEquals("shizuku_unavailable", error.code)
    }

    @Test
    fun bindFailureFailsExplicitly() {
        val ops = McpDeviceOps(mockk(), obtainLogcatService = { throw SecurityException() }) {}
        val error = assertThrows(McpTypedOpError::class.java) {
            ops.call("read_logcat", JsonObject(emptyMap()))
        }
        assertEquals("shizuku_unavailable", error.code)
    }

    @Test
    fun invalidArgumentsFailBeforeObtainingService() {
        val ops = McpDeviceOps(mockk(), obtainLogcatService = { error("Unexpected service lookup") }) {}
        val error = assertThrows(McpTypedOpError::class.java) {
            ops.call("read_logcat", JsonObject(mapOf("filter" to JsonPrimitive("-x"))))
        }
        assertEquals("invalid_params", error.code)
    }

    @Test
    fun binderReplyKeepsMultilineTextSeparateFromExitStatus() {
        val service = mockk<IChromeDevtoolsUserService>()
        every { service.readLogcat(null, 0, 200, null, 10_000) } returns "0\nfirst\nsecond\n"
        val ops = McpDeviceOps(mockk(), obtainLogcatService = { service }) {}

        assertEquals(
            JsonPrimitive("first\nsecond\n"),
            ops.call("read_logcat", JsonObject(emptyMap()))["text"],
        )
    }

    @Test
    fun unresolvedPackageKeepsItsErrorCode() {
        val service = mockk<IChromeDevtoolsUserService>()
        every { service.readLogcat("ai.closepaw", 0, 42, "message", 10_000) } returns
            LogcatReply.encode(LogcatReply.PACKAGE_PID_UNAVAILABLE)
        val ops = McpDeviceOps(mockk(), obtainLogcatService = { service }) {}
        val args = JsonObject(mapOf(
            "packageName" to JsonPrimitive("ai.closepaw"),
            "lines" to JsonPrimitive(42),
            "filter" to JsonPrimitive("message"),
        ))
        val error = assertThrows(McpTypedOpError::class.java) { ops.call("read_logcat", args) }
        assertEquals("package_pid_unavailable", error.code)
    }

    @Test
    fun serviceRevalidatesArgumentsBeforeLaunchingCommands() {
        assertThrows(IllegalArgumentException::class.java) {
            readBoundedLogcat("-s", 0, 42, null, 10_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readBoundedLogcat(null, 0, 42, "-c", 10_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readBoundedLogcat(null, 0, 1_001, null, 10_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            readBoundedLogcat(null, 0, 42, null, 10_001)
        }
    }

    @Test
    fun spoolWithoutSurfaceIsUnavailable() = runBlocking {
        val status = sampleDeathLogcatSpool(
            preferred = null,
            channelConnected = { error("Unexpected channel probe") },
            read = { error("Unexpected shell read") },
            record = { error("Unexpected spool write") },
        )
        assertEquals("unavailable", status)
    }

    @Test
    fun shizukuFailureFallsBackToConnectedChannel() = runBlocking {
        val attempted = mutableListOf<WatchdogSurface>()
        val recorded = mutableListOf<String>()
        val status = sampleDeathLogcatSpool(
            preferred = WatchdogSurface.SHIZUKU,
            channelConnected = { true },
            read = {
                attempted.add(it)
                if (it == WatchdogSurface.CHANNEL) "sample" else null
            },
            record = { recorded.add(it) },
        )
        assertEquals("recorded", status)
        assertEquals(listOf(WatchdogSurface.SHIZUKU, WatchdogSurface.CHANNEL), attempted)
        assertEquals(listOf("sample"), recorded)
    }
}
