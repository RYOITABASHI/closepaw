package ai.closepaw.adb

internal data class AdbTrustLossRecord(
    val confirmedAtMs: Long,
    val port: Int,
    val evidence: String,
) {
    fun isReusable(nowMs: Long, currentPort: Int?): Boolean =
        confirmedAtMs > 0 && nowMs >= confirmedAtMs &&
            nowMs - confirmedAtMs <= MAX_AGE_MS && currentPort == port

    companion object {
        private const val MAX_AGE_MS = 24 * 60 * 60 * 1_000L
    }
}
