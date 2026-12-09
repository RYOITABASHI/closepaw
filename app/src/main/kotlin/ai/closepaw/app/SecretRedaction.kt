package ai.closepaw.app

import java.security.MessageDigest

/**
 * Shared key / long-token redaction for every death-witness text that is persisted (and may be
 * exported by the diagnostics surfaces): the adb host history and power lines
 * ([DeathPowerWitness.sanitizeAdbLine]) and, since review D9, the unfiltered logcat spool, the
 * pre-death window and the harvest logcat lines ([sanitizeLogLine]).
 *
 * Moved verbatim from DeathPowerWitness (KEY_BLOB / LONG_TOKEN / SECRET_MARK, fingerprint).
 */
internal object SecretRedaction {
    /** Base64-looking blob of 40+ chars (adb RSA public keys are ~700). */
    val KEY_BLOB = Regex("[A-Za-z0-9+/]{40,}={0,2}")
    /** Any remaining 32+ char token (hex digests, bearer tokens, base64url). */
    val LONG_TOKEN = Regex("[A-Za-z0-9+/=_-]{32,}")
    val SECRET_MARK = Regex("(?i)BEGIN [A-Z ]*KEY|PRIVATE KEY|password|passwd|token=")

    const val TOKEN_PLACEHOLDER = "<tok>"
    const val REDACTED_MESSAGE = "<redacted>"

    private val DIGIT = Regex("[0-9]")
    /** Leading logcat header: `-v epoch` stamp or `-v threadtime` date/time, then pid / tid. */
    private val LOG_HEADER = Regex("""^\s*[0-9][0-9.:\- ]*""")

    /** `key#<first 8 hex of SHA-256>`: identifies a key across passes without being the key. */
    fun fingerprintPrefix(blob: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    /**
     * Replaces key blobs with `key#<fp>` and remaining long tokens with [TOKEN_PLACEHOLDER].
     * With [requireDigit], a match without any digit is left alone: logcat lines carry long
     * slash-separated JNI class names (`Lrikka/shizuku/server/ShizukuService;`) that are evidence,
     * while real key blobs and hex tokens always contain digits. Idempotent.
     */
    fun redactTokens(text: String, requireDigit: Boolean = false): String {
        fun keep(value: String) = requireDigit && !DIGIT.containsMatchIn(value)
        val keys = KEY_BLOB.replace(text) { if (keep(it.value)) it.value else "key#" + fingerprintPrefix(it.value) }
        return LONG_TOKEN.replace(keys) {
            if (it.value.startsWith("key#") || keep(it.value)) it.value else TOKEN_PLACEHOLDER
        }
    }

    /**
     * Review D9: one logcat line (`-v epoch` or `-v threadtime`) made safe to persist. The header
     * (timestamp, pid, tid, level, tag) is kept so time coverage and priority survive; key blobs
     * and long tokens are redacted; a line whose message looks like private material keeps its
     * header up to the first `": "` and the message becomes [REDACTED_MESSAGE]. Length is preserved
     * otherwise (no whitespace collapsing, so `-v epoch` stamps still parse).
     */
    fun sanitizeLogLine(line: String): String {
        if (SECRET_MARK.containsMatchIn(line)) {
            val colon = line.indexOf(": ")
            val head = if (colon >= 0) line.substring(0, colon + 2) else (LOG_HEADER.find(line)?.value ?: "")
            if (!SECRET_MARK.containsMatchIn(head)) return redactTokens(head, requireDigit = true) + REDACTED_MESSAGE
            return (LOG_HEADER.find(line)?.value ?: "") + REDACTED_MESSAGE
        }
        return redactTokens(line, requireDigit = true)
    }

    fun sanitizeLogLines(lines: List<String>): List<String> = lines.map(::sanitizeLogLine)
}
