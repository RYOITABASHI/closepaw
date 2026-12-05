package ai.closepaw.rpc

import org.junit.Assert.*
import org.junit.Test

class RpcEndpointTest {
    @Test fun nonDefaultPortAccepted() {
        val url = RpcEndpoint("wss://vm.example.ts.net:8443", "").httpsUrl()
        assertEquals("https", url.scheme)
        assertEquals("vm.example.ts.net", url.host)
        assertEquals(8443, url.port)
    }

    @Test fun defaultPortAccepted() {
        val url = RpcEndpoint("wss://vm.example.ts.net:443", "").httpsUrl()
        assertEquals("vm.example.ts.net", url.host)
        assertEquals(443, url.port)
    }

    @Test(expected = IllegalArgumentException::class) fun nonWssSchemeRejected() {
        RpcEndpoint("ws://vm.example.ts.net", "").httpsUrl()
    }

    @Test(expected = IllegalArgumentException::class) fun queryRejected() {
        RpcEndpoint("wss://vm.example.ts.net?x=1", "").httpsUrl()
    }

    @Test(expected = IllegalArgumentException::class) fun userinfoRejected() {
        RpcEndpoint("wss://user:pass@vm.example.ts.net", "").httpsUrl()
    }

    @Test(expected = IllegalArgumentException::class) fun fragmentRejected() {
        RpcEndpoint("wss://vm.example.ts.net#frag", "").httpsUrl()
    }
}
