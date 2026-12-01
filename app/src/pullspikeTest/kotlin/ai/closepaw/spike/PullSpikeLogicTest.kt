package ai.closepaw.spike

import com.google.common.truth.Truth.assertThat
import java.net.InetAddress
import org.junit.Test

/**
 * JVM tests for the spike's pure logic. These live in the pullspikeTest
 * source set, which is only wired into the build with `-PpullSpike=true`,
 * so normal builds never see them.
 */
class PullSpikeLogicTest {

    private fun addr(host: String): InetAddress = InetAddress.getByName(host)

    @Test
    fun tailnetRangeBoundaries() {
        assertThat(PullSpikeLogic.isTailnetIpv4(addr("100.64.0.1"))).isTrue()
        assertThat(PullSpikeLogic.isTailnetIpv4(addr("100.127.255.254"))).isTrue()
        assertThat(PullSpikeLogic.isTailnetIpv4(addr("100.63.255.255"))).isFalse()
        assertThat(PullSpikeLogic.isTailnetIpv4(addr("100.128.0.1"))).isFalse()
        assertThat(PullSpikeLogic.isTailnetIpv4(addr("192.168.1.6"))).isFalse()
        assertThat(PullSpikeLogic.isTailnetIpv4(addr("10.0.0.5"))).isFalse()
    }

    @Test
    fun selectPrefersTunInterface() {
        val picked = PullSpikeLogic.selectBindAddress(
            listOf(
                PullSpikeLogic.IfaceAddr("wlan0", addr("100.90.1.2")),
                PullSpikeLogic.IfaceAddr("tun0", addr("100.83.52.23")),
            ),
        )
        assertThat(picked).isEqualTo(addr("100.83.52.23"))
    }

    @Test
    fun selectFallsBackToAnyTailnetAddress() {
        val picked = PullSpikeLogic.selectBindAddress(
            listOf(
                PullSpikeLogic.IfaceAddr("wlan0", addr("192.168.1.6")),
                PullSpikeLogic.IfaceAddr("rmnet0", addr("100.90.1.2")),
            ),
        )
        assertThat(picked).isEqualTo(addr("100.90.1.2"))
    }

    @Test
    fun selectReturnsNullWithoutTailnet() {
        val picked = PullSpikeLogic.selectBindAddress(
            listOf(
                PullSpikeLogic.IfaceAddr("wlan0", addr("192.168.1.6")),
                PullSpikeLogic.IfaceAddr("lo", addr("127.0.0.1")),
            ),
        )
        assertThat(picked).isNull()
    }

    @Test
    fun headPathIsTheOnly200() {
        assertThat(PullSpikeLogic.responseFor("GET", "/v1/head").first).isEqualTo(200)
        assertThat(PullSpikeLogic.responseFor("GET", "/v1/head").second)
            .isEqualTo("""{"spike":true,"seq":0}""")
        assertThat(PullSpikeLogic.responseFor("GET", "/").first).isEqualTo(404)
        assertThat(PullSpikeLogic.responseFor("POST", "/v1/head").first).isEqualTo(404)
        assertThat(PullSpikeLogic.responseFor("GET", "/v1/outbox").first).isEqualTo(404)
    }

    @Test
    fun livenessLineShape() {
        val line = PullSpikeLogic.livenessLine(1700000000L, 3661L, "bound", "100.83.52.23:8443")
        assertThat(line).isEqualTo(
            """{"ts":1700000000,"uptimeSec":3661,"listener":"bound","detail":"100.83.52.23:8443"}""",
        )
    }

    @Test
    fun trimKeepsOnlyLinesInsideRetention() {
        val now = 1700000000L
        val lines = listOf(
            PullSpikeLogic.livenessLine(now - 15L * 24 * 3600, 1, "bound", "x"),
            PullSpikeLogic.livenessLine(now - 13L * 24 * 3600, 2, "bound", "x"),
            PullSpikeLogic.livenessLine(now - 60, 3, "unbound", "no_tailnet_address"),
            "not a liveness line",
        )
        val kept = PullSpikeLogic.trimLiveness(lines, now)
        assertThat(kept).hasSize(2)
        assertThat(kept[0]).contains("\"uptimeSec\":2")
        assertThat(kept[1]).contains("\"uptimeSec\":3")
    }
}
