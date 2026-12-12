package ai.closepaw.browser.cdp.shizuku

import ai.closepaw.mcp.CaptureMode
import ai.closepaw.mcp.LOG_BYTE_LIMIT
import ai.closepaw.mcp.boundedLogText
import ai.closepaw.mcp.execProcess
import ai.closepaw.mcp.logcatArgs
import ai.closepaw.mcp.pidofArgs
import ai.closepaw.mcp.validateLogcatOptions
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal object LogcatReply {
    const val PACKAGE_PID_UNAVAILABLE = -1
    const val TIMEOUT = -2
    const val IO_FAILURE = -3

    fun encode(status: Int, text: String = "") = "$status\n$text"
}

/** Validates the Binder boundary independently of the MCP caller. */
internal fun readBoundedLogcat(
    packageName: String?,
    pid: Int,
    maxLines: Int,
    regexFilter: String?,
    timeoutMs: Int,
): String {
    require(pid >= 0 && (packageName == null || pid == 0))
    require(timeoutMs in 1..10_000)
    val lookup = packageName?.let(::pidofArgs)
    validateLogcatOptions(maxLines, regexFilter)

    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
    fun launch(argv: Array<String>): Process {
        if (deadline - System.nanoTime() <= 0) throw TimeoutException()
        return ProcessBuilder(listOf("/system/bin/${argv.first()}") + argv.drop(1)).start()
    }
    return try {
        val resolved = if (lookup != null) {
            val result = execProcess(lookup, deadline, 1024, CaptureMode.PREFIX, ::launch)
            val packagePid = result.text.decodeToString().trim().split(Regex("\\s+"))
                .firstNotNullOfOrNull { it.toIntOrNull()?.takeIf { candidate -> candidate > 0 } }
            if (result.exit != 0 || packagePid == null) {
                return LogcatReply.encode(LogcatReply.PACKAGE_PID_UNAVAILABLE)
            }
            packagePid
        } else {
            pid.takeIf { it > 0 }
        }
        val argv = logcatArgs(maxLines, regexFilter, resolved)
        val result = execProcess(argv, deadline, LOG_BYTE_LIMIT + 1, CaptureMode.TAIL, ::launch)
        if (result.exit == 0) {
            LogcatReply.encode(result.exit, boundedLogText(result.text, maxLines = maxLines))
        } else {
            LogcatReply.encode(result.exit)
        }
    } catch (_: TimeoutException) {
        LogcatReply.encode(LogcatReply.TIMEOUT)
    } catch (_: IOException) {
        LogcatReply.encode(LogcatReply.IO_FAILURE)
    } catch (_: ExecutionException) {
        LogcatReply.encode(LogcatReply.IO_FAILURE)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        LogcatReply.encode(LogcatReply.IO_FAILURE)
    }
}
