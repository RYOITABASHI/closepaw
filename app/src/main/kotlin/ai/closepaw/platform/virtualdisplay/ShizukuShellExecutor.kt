package ai.closepaw.platform.virtualdisplay

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import rikka.shizuku.Shizuku

/**
 * Bounded stdout capture of a shell command run through Shizuku (mirrors the adb
 * channel's ShellResult shape). [exitCode] is null on timeout or spawn failure.
 */
data class ShizukuShellResult(val stdout: String, val exitCode: Int?, val truncated: Boolean = false)

/** Executes shell commands through Shizuku with timeout handling. */
internal class ShizukuShellExecutor {
        companion object {
                private const val TAG = "ShizukuShellExec"
                private const val MAX_CAPTURED_OUTPUT_BYTES = 64 * 1024
                private const val DRAIN_JOIN_MS = 1_000L
        }

        /**
         * @param quiet the command names private data (a URL with a publication in it), so logs
         *   carry only the program name, and neither stderr nor exception text.
         */
        fun execute(command: Array<String>, quiet: Boolean = false): Int {
                val shown = if (quiet) command.first() else command.joinToString(" ")
                return try {
                        val process = newProcessViaShizuku(command)
                        if (!waitForProcess(process, 30, TimeUnit.SECONDS)) {
                                process.destroy()
                                Log.e(TAG, "Shell command timed out: $shown")
                                return -1
                        }
                        val exitCode = process.exitValue()
                        if (exitCode != 0) {
                                val error =
                                        if (quiet) ""
                                        else process.errorStream.bufferedReader().use { it.readText() }
                                Log.w(TAG, "Shell command non-zero exit ($exitCode): $shown\n$error")
                        } else {
                                Log.d(TAG, "Shell command success: $shown")
                        }
                        exitCode
                } catch (e: Exception) {
                        if (quiet) Log.e(TAG, "Failed to execute shell command: $shown: ${e.javaClass.simpleName}")
                        else Log.e(TAG, "Failed to execute shell command: $shown", e)
                        -1
                }
        }

        /**
         * [execute] with bounded stdout capture, for commands whose output is parsed.
         * Both streams are drained concurrently so a chatty command cannot block on a
         * full pipe; stderr is drained and discarded. Only the program name is logged:
         * captured commands may embed long generated scripts.
         */
        fun executeCapturing(
                command: Array<String>,
                timeoutMs: Long,
                maxOutputBytes: Int = MAX_CAPTURED_OUTPUT_BYTES,
        ): ShizukuShellResult {
                return try {
                        val process = newProcessViaShizuku(command)
                        val stdout = BoundedCapture(maxOutputBytes)
                        val stderr = BoundedCapture(maxOutputBytes)
                        val outThread = drainAsync(process.inputStream, stdout)
                        val errThread = drainAsync(process.errorStream, stderr)
                        if (!waitForProcess(process, timeoutMs, TimeUnit.MILLISECONDS)) {
                                process.destroy()
                                outThread.join(DRAIN_JOIN_MS)
                                errThread.join(DRAIN_JOIN_MS)
                                Log.e(TAG, "Shell command timed out: ${command.firstOrNull()}")
                                return ShizukuShellResult(stdout.text(), null, stdout.truncated)
                        }
                        outThread.join(DRAIN_JOIN_MS)
                        errThread.join(DRAIN_JOIN_MS)
                        ShizukuShellResult(stdout.text(), process.exitValue(), stdout.truncated)
                } catch (e: Exception) {
                        Log.e(
                                TAG,
                                "Failed to execute shell command: ${command.firstOrNull()}: ${e.javaClass.simpleName}",
                        )
                        ShizukuShellResult("", null, false)
                }
        }

        private fun drainAsync(stream: InputStream, capture: BoundedCapture): Thread =
                Thread {
                                try {
                                        val chunk = ByteArray(8192)
                                        while (true) {
                                                val count = stream.read(chunk)
                                                if (count < 0) break
                                                capture.append(chunk, count)
                                        }
                                } catch (_: Exception) {
                                        // Stream closed by destroy(); keep what was captured.
                                }
                        }
                        .apply {
                                isDaemon = true
                                start()
                        }

        /** Thread-safe bounded byte capture; [truncated] once the input exceeded the cap. */
        private class BoundedCapture(private val maxBytes: Int) {
                private val buffer = ByteArrayOutputStream()
                @Volatile var truncated = false
                        private set

                fun append(chunk: ByteArray, count: Int) {
                        synchronized(buffer) {
                                val room = maxBytes - buffer.size()
                                if (room <= 0) {
                                        truncated = true
                                        return
                                }
                                if (count > room) truncated = true
                                buffer.write(chunk, 0, minOf(count, room))
                        }
                }

                fun text(): String = synchronized(buffer) { buffer.toString(Charsets.UTF_8.name()) }
        }

        /**
         * Custom waitFor implementation to handle Shizuku's incorrect exception usage.
         * ShizukuRemoteProcess throws IllegalArgumentException instead of IllegalThreadStateException
         * when process hasn't exited.
         */
        private fun waitForProcess(process: Process, timeout: Long, unit: TimeUnit): Boolean {
                val startTime = System.nanoTime()
                val remNanos = unit.toNanos(timeout)
                var rem = remNanos
                var sleepMs = 10L

                do {
                        try {
                                process.exitValue()
                                return true
                        } catch (e: IllegalThreadStateException) {
                                // Expected, keep waiting.
                        } catch (e: IllegalArgumentException) {
                                if (e.message?.contains("process hasn't exited") != true) {
                                        throw e
                                }
                        }

                        if (rem > 0) {
                                try {
                                        Thread.sleep(
                                                minOf(TimeUnit.NANOSECONDS.toMillis(rem) + 1, sleepMs)
                                        )
                                        sleepMs = minOf(sleepMs * 2, 100L)
                                } catch (e: InterruptedException) {
                                        return false
                                }
                        }
                        rem = remNanos - (System.nanoTime() - startTime)
                } while (rem > 0)

                return false
        }

        /**
         * Obtain a Process via Shizuku.
         *
         * Some Shizuku versions expose newProcess as a public method, while others keep it private.
         */
        private fun newProcessViaShizuku(command: Array<String>): Process {
                val shizukuClass = Shizuku::class.java
                val method =
                        runCatching {
                                        shizukuClass.getMethod(
                                                "newProcess",
                                                Array<String>::class.java,
                                                Array<String>::class.java,
                                                String::class.java
                                        )
                                }
                                .getOrNull()
                                ?: shizukuClass.getDeclaredMethod(
                                        "newProcess",
                                        Array<String>::class.java,
                                        Array<String>::class.java,
                                        String::class.java
                                )
                method.isAccessible = true
                return method.invoke(null, command, null, null) as Process
        }
}
