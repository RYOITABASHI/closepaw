package ai.closepaw.rpc

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

/**
 * Dependency direction for the local-ADB trust repair: the RPC residency and
 * dial machinery must never read shell-channel state, and RPC startup must
 * never be gated on local-ADB health. The channel is a method-execution tool
 * for the RPC device facade (AndroidRpcDevice) only. If a future change
 * needs channel state inside residency, this test failing is the signal to
 * revisit the design, not to edit the test away.
 */
class RpcAdbSeparationTest {

    private val residencySources = listOf(
        "RpcResidency.kt",
        "RpcConnectionManager.kt",
        "RpcResidencyDriver.kt",
    )

    private fun sourceFile(name: String): File {
        val candidates = listOf(
            File("src/main/kotlin/ai/closepaw/rpc/$name"),
            File("app/src/main/kotlin/ai/closepaw/rpc/$name"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot locate $name from ${File("").absolutePath}")
    }

    @Test
    fun `residency and dial machinery never reference the shell channel`() {
        for (name in residencySources) {
            val text = sourceFile(name).readText()
            assertThat(text).doesNotContain("AdbShellChannel")
            assertThat(text).doesNotContain("ai.closepaw.adb")
            assertThat(text).doesNotContain("local_adb_state")
        }
    }
}
