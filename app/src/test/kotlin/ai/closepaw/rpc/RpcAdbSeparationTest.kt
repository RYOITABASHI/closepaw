package ai.closepaw.rpc

import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.serialization.json.JsonPrimitive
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

    @Test
    fun `ADB state serializes trust diagnosis alongside the connection error`() {
        val state = RpcAdbState(
            RpcAdbStatus.FAILED,
            errorCode = "CONNECT_FAILED",
            trustProbeClassification = "CERT_REJECTED",
        )

        assertThat(state.json()["error_code"]).isEqualTo(JsonPrimitive("CONNECT_FAILED"))
        assertThat(state.json()["trust_probe_classification"]).isEqualTo(JsonPrimitive("CERT_REJECTED"))
        assertThat(state.copy(trustProbeClassification = null).json().containsKey("trust_probe_classification"))
            .isFalse()
    }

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
        // Dependency direction only: serializing an adb status label from a
        // snapshot the residency was handed (e.g. the local_adb_state field in
        // RpcResidency's status JSON) is fine — reading the channel or the adb
        // package from here is not.
        for (name in residencySources) {
            val text = sourceFile(name).readText()
            assertThat(text).doesNotContain("AdbShellChannel")
            assertThat(text).doesNotContain("ai.closepaw.adb")
        }
    }
}
