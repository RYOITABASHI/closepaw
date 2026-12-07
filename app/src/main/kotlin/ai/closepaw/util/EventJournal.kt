package ai.closepaw.util

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** Best-effort diagnostics with one previous generation per journal file. */
internal class EventJournal(private val file: () -> File) {
    constructor(file: File) : this({ file })

    suspend fun latest(): JSONObject? = withContext(io) {
        try {
            val active = file()
            latestIn(active) ?: latestIn(previousGeneration(active))
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalStateException) {
            // Credential-encrypted storage can be unavailable before first unlock.
            null
        }
    }

    private fun latestIn(file: File): JSONObject? {
        if (!file.isFile || file.length() > MAX_BYTES) return null
        return file.readLines().asReversed().firstNotNullOfOrNull { line ->
            try {
                JSONObject(line)
            } catch (_: JSONException) {
                null
            }
        }
    }

    private fun previousGeneration(active: File): File =
        File(active.parentFile, "${active.name}.1")

    fun append(event: JSONObject): Job {
        val line = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
        return writer.launch {
            try {
                if (line.size > MAX_BYTES) return@launch
                val active = file()
                if (active.length() + line.size > MAX_BYTES) {
                    val previous = previousGeneration(active)
                    if (previous.exists() && !previous.delete()) {
                        throw IOException("Could not remove previous event journal")
                    }
                    if (!active.renameTo(previous)) {
                        throw IOException("Could not rotate event journal")
                    }
                }
                RandomAccessFile(active, "rw").use { output ->
                    val end = output.length()
                    // Drop a partial final record left by a process death during a write.
                    var boundary = end
                    while (boundary > 0) {
                        output.seek(boundary - 1)
                        if (output.read() == '\n'.code) break
                        boundary--
                    }
                    if (boundary != end) output.setLength(boundary)
                    output.seek(boundary)
                    output.write(line)
                    output.fd.sync()
                }
            } catch (_: Exception) {
                // Diagnostics must not affect recovery or the connection state.
            }
        }
    }

    private companion object {
        const val MAX_BYTES = 64 * 1024L

        // Process-owned so diagnostics from a stopping receiver, service, or manager can drain.
        val io = Dispatchers.IO.limitedParallelism(1)
        val writer = CoroutineScope(SupervisorJob() + io)
    }
}
