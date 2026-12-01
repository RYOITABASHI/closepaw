package ai.closepaw.spike

import java.net.InetAddress

/**
 * Pure decision logic for the B2-0 pull spike (design §8, M1(b)/M2).
 * Kept free of Android APIs so it can be unit-tested on the JVM.
 */
internal object PullSpikeLogic {

    const val PORT = 8443
    const val HEAD_PATH = "/v1/head"
    const val HEAD_BODY = """{"spike":true,"seq":0}"""
    const val LIVENESS_INTERVAL_MS = 60_000L
    const val LIVENESS_RETENTION_SEC = 14L * 24L * 60L * 60L

    /** One network interface address candidate: interface name + address. */
    data class IfaceAddr(val iface: String, val address: InetAddress)

    /** True for IPv4 addresses in Tailscale's CGNAT range 100.64.0.0/10. */
    fun isTailnetIpv4(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size != 4) return false
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        return first == 100 && second in 64..127
    }

    /**
     * Picks the address the spike listener must bind to: a Tailscale-range
     * IPv4 address, preferring one on a tun* interface. Returns null when the
     * device currently has no tailnet address (listener stays unbound and the
     * liveness log records why). Never returns a wildcard address.
     */
    fun selectBindAddress(candidates: List<IfaceAddr>): InetAddress? {
        val tailnet = candidates.filter { isTailnetIpv4(it.address) }
        if (tailnet.isEmpty()) return null
        return (tailnet.firstOrNull { it.iface.startsWith("tun") } ?: tailnet.first()).address
    }

    /** Response for one parsed request line: HTTP status + JSON body. */
    fun responseFor(method: String, path: String): Pair<Int, String> =
        if (method == "GET" && path == HEAD_PATH) {
            200 to HEAD_BODY
        } else {
            404 to """{"error":"not found"}"""
        }

    /** One liveness record line (JSONL). */
    fun livenessLine(epochSec: Long, uptimeSec: Long, listener: String, detail: String): String {
        val escaped = detail.replace("\\", "\\\\").replace("\"", "\\\"")
        return """{"ts":$epochSec,"uptimeSec":$uptimeSec,"listener":"$listener","detail":"$escaped"}"""
    }

    /**
     * Retention for the liveness log: keeps only lines whose leading
     * `{"ts":<epochSec>` is within [retentionSec] of [nowSec]. Lines that do
     * not parse are dropped (the log is append-only measurement data).
     */
    fun trimLiveness(lines: List<String>, nowSec: Long, retentionSec: Long = LIVENESS_RETENTION_SEC): List<String> {
        val cutoff = nowSec - retentionSec
        return lines.filter { line ->
            val ts = TS_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
            ts != null && ts >= cutoff
        }
    }

    private val TS_REGEX = Regex("""^\{"ts":(\d+),""")
}
