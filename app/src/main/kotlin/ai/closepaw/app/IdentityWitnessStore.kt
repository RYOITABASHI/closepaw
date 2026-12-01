package ai.closepaw.app

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Durable home of the identity witness (bundle W-2, 2026-12-01): the last-seen record
 * plus a bounded transitions log, in app-private files. All calls are synchronous file
 * I/O and belong on an I/O dispatcher; the maintenance scope already runs there.
 */
internal class IdentityWitnessStore(context: Context) {
    private val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
    private val recordFile = File(dir, RECORD_NAME)
    private val transitionsFile = File(dir, TRANSITIONS_NAME)

    /**
     * The stored record, or an empty one when none was ever written. A corrupt record
     * also reads as empty: the next pass re-establishes it, and the transitions log
     * shows those fields arriving from "unobserved" rather than inventing a history.
     */
    @Synchronized
    fun load(): WitnessRecord =
        IdentityWitnessPlan.decodeRecord(
            try {
                recordFile.takeIf { it.isFile }?.readText()
            } catch (e: Exception) {
                Log.w(TAG, "Identity witness record read failed: ${e.javaClass.simpleName}")
                null
            },
        ) ?: WitnessRecord()

    @Synchronized
    fun save(record: WitnessRecord) {
        try {
            writeAtomically(recordFile, IdentityWitnessPlan.encodeRecord(record))
        } catch (e: Exception) {
            Log.w(TAG, "Identity witness record write failed: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun appendTransitions(lines: List<String>) {
        if (lines.isEmpty()) return
        try {
            FileOutputStream(transitionsFile, true).use { out ->
                for (line in lines) out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            trimTransitions()
        } catch (e: Exception) {
            Log.w(TAG, "Identity witness transitions write failed: ${e.javaClass.simpleName}")
        }
    }

    /** Once the log passes [TRANSITIONS_MAX_BYTES], it is rewritten to its newest [TRANSITIONS_KEEP_BYTES]. */
    private fun trimTransitions() {
        if (transitionsFile.length() <= TRANSITIONS_MAX_BYTES) return
        val bytes = transitionsFile.readBytes()
        var start = bytes.size - TRANSITIONS_KEEP_BYTES
        while (start < bytes.size && bytes[start] != NEWLINE) start++
        if (start < bytes.size) start++
        writeAtomically(transitionsFile, String(bytes, start, bytes.size - start, Charsets.UTF_8))
    }

    /** Temp file + fsync + rename in the same directory, the FileRpcLedgerStore idiom. */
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
        private const val TAG = "ClosePawIdentityWitness"
        private const val DIR_NAME = "identity_witness"
        private const val RECORD_NAME = "last_seen.json"
        private const val TRANSITIONS_NAME = "transitions.jsonl"
        internal const val TRANSITIONS_MAX_BYTES = 64 * 1024
        internal const val TRANSITIONS_KEEP_BYTES = 32 * 1024
        private const val NEWLINE = '\n'.code.toByte()
    }
}
