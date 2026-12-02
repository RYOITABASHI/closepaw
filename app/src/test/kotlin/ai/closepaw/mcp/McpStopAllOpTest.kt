package ai.closepaw.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stop_all typed op's structural guarantees at the handler layer: it is
 * advertised and routed only through the typed-op surface (the external,
 * token-authenticated MCP server), and it never appears in — or routes
 * through — the session-op surface that drives brain sessions.
 */
class McpStopAllOpTest {
    @Test
    fun advertisesStopAllOnlyWithTypedOpsAndRoutesThere() {
        val typedCalls = mutableListOf<String>()
        val sessionCalls = mutableListOf<String>()
        val handler = handler(
            typedOps = { name, _ ->
                typedCalls += name
                buildJsonObject { put("stopAllActive", true) }
            },
            sessionOps = { name, _ ->
                sessionCalls += name
                buildJsonObject {}
            },
        )
        val headers = session(handler)
        val tools = result(handler.handle(request("tools/list", headers))).getValue("tools").jsonArray
            .associateBy { it.jsonObject.getValue("name").jsonPrimitive.content }
        val schema = tools.getValue("stop_all").jsonObject.getValue("inputSchema").jsonObject
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        assertFalse(schema.containsKey("required"))
        val reason = schema.getValue("properties").jsonObject.getValue("reason").jsonObject
        assertEquals(JsonPrimitive("string"), reason["type"])
        assertEquals(JsonPrimitive(200), reason["maxLength"])

        val call = result(handler.handle(request(
            "tools/call", headers, ""","params":{"name":"stop_all","arguments":{"reason":"case B"}}""",
        )))
        assertEquals(JsonPrimitive(false), call["isError"])
        assertEquals(listOf("stop_all"), typedCalls)
        assertTrue(sessionCalls.isEmpty())
    }

    @Test
    fun stopAllIsUnknownWithoutTypedOps() {
        val handler = handler(sessionOps = { _, _ -> buildJsonObject {} })
        val headers = session(handler)
        val names = result(handler.handle(request("tools/list", headers))).getValue("tools").jsonArray
            .map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertFalse("stop_all" in names)
        val response = handler.handle(request("tools/call", headers, ""","params":{"name":"stop_all"}"""))
        val body = Json.parseToJsonElement(requireNotNull(response.body)).jsonObject
        assertTrue(body.containsKey("error"))
    }

    private fun handler(
        typedOps: ((String, JsonObject) -> JsonObject)? = null,
        sessionOps: ((String, JsonObject) -> JsonObject)? = null,
    ) = McpHandler(
        expectedToken = { TOKEN },
        registry = McpRunRegistry(),
        backend = object : McpBackend {
            override fun stopRun(runHandle: String) = error("Unexpected stop")
            override fun status() = error("Unexpected status")
        },
        audit = {},
        serverVersion = "test",
        typedOps = typedOps,
        sessionOps = sessionOps,
    )

    private fun session(handler: McpHandler): Map<String, String> {
        val headers = mapOf("authorization" to "Bearer $TOKEN")
        val init = handler.handle(request("initialize", headers))
        return headers + ("mcp-session-id" to init.headers.getValue(McpHandler.SESSION_HEADER))
    }

    private fun request(method: String, headers: Map<String, String>, params: String = "") =
        McpHttpRequest("POST", "/mcp", headers, """{"jsonrpc":"2.0","id":1,"method":"$method"$params}""")

    private fun result(response: McpHttpResponse) =
        Json.parseToJsonElement(requireNotNull(response.body)).jsonObject.getValue("result").jsonObject

    private companion object {
        val TOKEN = "a".repeat(64)
    }
}
