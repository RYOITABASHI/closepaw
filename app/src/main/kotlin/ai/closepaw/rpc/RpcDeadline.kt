package ai.closepaw.rpc

import java.time.Instant

interface RpcClock {
    fun wallTime(): Instant
    fun monotonicMs(): Long
}

class RpcDeadline internal constructor(
    internal val expiresAt: Instant,
    internal val receivedAtMs: Long,
    internal val budgetMs: Long,
    internal val relativeTtlMs: Long?,
)

class RpcClockOffset(
    private val clock: RpcClock,
    private val skewThresholdMs: Long = 300_000,
) {
    @Volatile
    var offsetMs: Long? = null
        private set

    val skewed: Boolean
        get() = offsetMs?.let(::isSkewed) == true

    fun updateOffset(serverMinusDeviceMs: Long) {
        offsetMs = serverMinusDeviceMs
    }

    fun estimatedServerTime(): Instant? = offsetMs?.let { clock.wallTime().plusMillis(it) }

    fun receive(request: RpcRequest): RpcDeadline {
        val offset = offsetMs
        val wall = clock.wallTime()
        val relative = request.relativeTtlMs
        val remaining = if (offset == null || isSkewed(offset)) {
            relative ?: 0
        } else {
            val absolute = millisBetween(wall.plusMillis(offset), request.expiresAt)
            relative?.let { minOf(it, absolute) } ?: absolute
        }
        return RpcDeadline(request.expiresAt, clock.monotonicMs(), remaining, relative)
    }

    fun check(deadline: RpcDeadline, write: Boolean): RpcErrorCode? {
        val offset = offsetMs
        if (offset == null || isSkewed(offset)) {
            if (write) return RpcErrorCode.SAFETY_STATE_UNKNOWN
            val ttl = deadline.relativeTtlMs ?: return RpcErrorCode.DEADLINE_EXCEEDED
            val age = clock.monotonicMs() - deadline.receivedAtMs
            return if (age !in 0 until minOf(ttl, deadline.budgetMs)) RpcErrorCode.DEADLINE_EXCEEDED else null
        }
        val age = clock.monotonicMs() - deadline.receivedAtMs
        if (age !in 0 until deadline.budgetMs || clock.wallTime().plusMillis(offset) >= deadline.expiresAt) {
            return RpcErrorCode.DEADLINE_EXCEEDED
        }
        return null
    }

    private fun isSkewed(offset: Long) = offset > skewThresholdMs || offset < -skewThresholdMs
}

internal fun millisBetween(from: Instant, to: Instant): Long = try {
    java.time.Duration.between(from, to).toMillis()
} catch (_: ArithmeticException) {
    if (to > from) Long.MAX_VALUE else Long.MIN_VALUE
}
