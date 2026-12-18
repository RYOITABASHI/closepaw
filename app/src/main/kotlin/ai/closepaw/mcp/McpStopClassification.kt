package ai.closepaw.mcp

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal object McpStopClassification {
    fun isStopCall(body: String): Boolean = toolName(body) == McpHandler.TOOL_STOP_RUN

    fun toolName(body: String): String? {
        val decoded = try {
            Json.parseToJsonElement(body)
        } catch (_: SerializationException) {
            return null
        }
        val root = decoded as? JsonObject ?: return null
        val method = (root["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (method != "tools/call") return null
        val params = root["params"] as? JsonObject ?: return null
        return (params["name"] as? JsonPrimitive)?.contentOrNull
    }
}
