package ai.closepaw.app

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Durable home of the death witness (bundle B W-3, 2026-12-03): the trigger-context
 * ring plus death snapshots, in app-private files, following the [IdentityWitnessStore]
 * idiom (temp + fsync + rename, bounded trims). All calls are synchronous file I/O and
 * belong on an I/O dispatcher; the maintenance scope already runs there.
 */
internal class DeathWitnessStore(context: Context) {
    private val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
    private val eventsFile = File(dir, EVENTS_NAME)
    private val logcatSpoolFile = File(dir, "logcat-spool.txt")
    private val spoolSampledAtFile = File(dir, "logcat-spool.at")
    private val adbHostFile = File(dir, "adb-host-history.txt")

    @Synchronized
    fun readLogcatSpool(): List<String> = try {
        logcatSpoolFile.takeIf { it.isFile }?.readLines() ?: emptyList()
    } catch (e: Exception) {
        Log.w(TAG, "Death witness logcat spool read failed: ${e.javaClass.simpleName}")
        emptyList()
    }

    @Synchronized
    fun appendLogcatSpool(output: String, nowMs: Long): List<String> {
        val previous = readLogcatSpool()
        val merged = DeathWitnessPlan.mergeLogcatSpool(
            previous, output.lines(), nowMs,
            maxLines = DeathWitnessPlan.SPOOL_MAX_LINES,
            maxBytes = DeathWitnessPlan.SPOOL_MAX_BYTES,
        )
        if (merged != previous) {
            writeAtomically(logcatSpoolFile, merged.joinToString("\n"))
        }
        // Item 7: the next pass dumps from here, so a slow tick leaves no gap in the spool.
        try {
            writeAtomically(spoolSampledAtFile, nowMs.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Death witness spool marker write failed: ${e.javaClass.simpleName}")
        }
        return merged
    }

    /** Wall-clock time of the last successful spool sample, or null (first pass / unreadable). */
    @Synchronized
    fun spoolSampledAtMs(): Long? = try {
        spoolSampledAtFile.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()
    } catch (e: Exception) {
        null
    }

    /** The rolling, sanitized adb host history (no key material; see [DeathPowerWitness]). */
    @Synchronized
    fun readAdbHostHistory(): List<String> = try {
        adbHostFile.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() } ?: emptyList()
    } catch (e: Exception) {
        Log.w(TAG, "Death witness adb host history read failed: ${e.javaClass.simpleName}")
        emptyList()
    }

    /** Merges already-sanitized [fresh] lines into the rolling history; returns the merged list. */
    @Synchronized
    fun appendAdbHostHistory(fresh: List<String>): List<String> {
        val previous = readAdbHostHistory()
        val merged = DeathPowerWitness.mergeAdbHostHistory(previous, fresh)
        if (merged != previous) {
            try {
                writeAtomically(adbHostFile, merged.joinToString("\n"))
            } catch (e: Exception) {
                Log.w(TAG, "Death witness adb host history write failed: ${e.javaClass.simpleName}")
            }
        }
        return merged
    }

    /** Appends one batch of ring events, fsyncs, then trims to the ring bound. */
    @Synchronized
    fun appendEvents(events: List<DeathRingEvent>) {
        if (events.isEmpty()) return
        try {
            FileOutputStream(eventsFile, true).use { out ->
                for (event in events) {
                    out.write((DeathWitnessPlan.encodeEvent(event) + "\n").toByteArray(Charsets.UTF_8))
                }
                out.fd.sync()
            }
            trimEvents()
        } catch (e: Exception) {
            Log.w(TAG, "Death witness events write failed: ${e.javaClass.simpleName}")
        }
    }

    /** The full ring as stored (bounded at [DeathWitnessPlan.EVENTS_MAX_BYTES]). */
    @Synchronized
    fun readEvents(): List<DeathRingEvent> = try {
        eventsFile.takeIf { it.isFile }?.let { DeathWitnessPlan.decodeEvents(it.readText()) } ?: emptyList()
    } catch (e: Exception) {
        Log.w(TAG, "Death witness events read failed: ${e.javaClass.simpleName}")
        emptyList()
    }

    /** Once the ring passes the max, it is rewritten to its newest keep-bytes. */
    private fun trimEvents() {
        if (eventsFile.length() <= DeathWitnessPlan.EVENTS_MAX_BYTES) return
        val trimmed = DeathWitnessPlan.trimmedBytes(eventsFile.readBytes())
        writeAtomically(eventsFile, String(trimmed, Charsets.UTF_8))
    }

    /** Persists [snapshot] atomically, then enforces retention (deaths awaiting collection protected). */
    @Synchronized
    fun saveSnapshot(snapshot: DeathSnapshot) {
        try {
            val file = File(dir, DeathWitnessPlan.snapshotFileName(snapshot.detectedAtMs))
            // Read-merge-write under the store lock: concurrent savers (binder-death listener,
            // recovery pass) each hold their own read, and neither may undo the other.
            val stored = if (file.isFile) DeathWitnessPlan.decodeSnapshot(file.readText()) else null
            writeAtomically(file, DeathWitnessPlan.encodeSnapshot(DeathWitnessPlan.mergeSnapshot(stored, snapshot)))
            enforceRetention()
        } catch (e: Exception) {
            Log.w(TAG, "Death witness snapshot write failed: ${e.javaClass.simpleName}")
        }
    }

    /** All stored snapshots, oldest first; corrupt files are skipped, never fatal. */
    @Synchronized
    fun loadSnapshots(): List<DeathSnapshot> {
        val names = dir.list()?.toList() ?: return emptyList()
        return names.mapNotNull { name ->
            DeathWitnessPlan.parseSnapshotFileName(name)?.let { name }
        }.mapNotNull { name ->
            try {
                DeathWitnessPlan.decodeSnapshot(File(dir, name).readText())
            } catch (e: Exception) {
                Log.w(TAG, "Death witness snapshot read failed: ${e.javaClass.simpleName}")
                null
            }
        }.sortedBy { it.detectedAtMs }
    }

    /** Snapshots still awaiting their post-recovery harvest, oldest first. */
    fun pendingSnapshots(): List<DeathSnapshot> = loadSnapshots().filter { it.pendingHarvest }

    private fun enforceRetention() {
        val names = dir.list()?.toList() ?: return
        val entries = names.mapNotNull { name ->
            val stamp = DeathWitnessPlan.parseSnapshotFileName(name) ?: return@mapNotNull null
            val snapshot = try {
                DeathWitnessPlan.decodeSnapshot(File(dir, name).readText())
            } catch (e: Exception) {
                null
            }
            // An unreadable file holds no evidence anyone can use: never protected.
            DeathRetentionEntry(name, stamp, snapshot?.let(DeathWitnessPlan::awaitingCollection) ?: false)
        }
        for (name in DeathWitnessPlan.snapshotsToDelete(entries)) {
            try {
                File(dir, name).delete()
            } catch (e: Exception) {
                Log.w(TAG, "Death witness snapshot delete failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Temp file + fsync + rename in the same directory, the IdentityWitnessStore idiom. */
    private fun writeAtomically(target: File, text: String) {
        val temp = File.createTempFile(target.name, ".tmp", dir)
        try {
            FileOutputStream(temp).use {
                it.write(text.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            check(temp.renameTo(target)) { "rename failed" }
        } finally {
            temp.delete()
        }
    }

    companion object {
        private const val TAG = "ClosePawDeathWitness"
        private const val DIR_NAME = "death_witness"
        private const val EVENTS_NAME = "events.jsonl"
    }
}
