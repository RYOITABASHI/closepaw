package ai.closepaw.rpc

import org.junit.Assert.assertEquals
import org.junit.Test

class RpcEndpointTest {
    private val ca = "dummy-ca"

    @Test fun explicitPortIsPreserved() {
        assertEquals(8443, RpcEndpoint("wss://host:8443", ca).httpsUrl().port)
    }

    @Test fun omittedPortDefaultsTo443() {
        assertEquals(443, RpcEndpoint("wss://host", ca).httpsUrl().port)
    }

    @Test fun wsSchemeFails() {
        assertFails { RpcEndpoint("ws://host", ca).httpsUrl() }
    }

    @Test fun httpsSchemeFails() {
        assertFails { RpcEndpoint("https://host", ca).httpsUrl() }
    }

    @Test fun queryFails() {
        assertFails { RpcEndpoint("wss://host?query=value", ca).httpsUrl() }
    }

    @Test fun fragmentFails() {
        assertFails { RpcEndpoint("wss://host#fragment", ca).httpsUrl() }
    }

    @Test fun userInfoFails() {
        assertFails { RpcEndpoint("wss://user:pass@host", ca).httpsUrl() }
    }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected endpoint validation to fail")
        } catch (_: IllegalArgumentException) {
        }
    }
}
