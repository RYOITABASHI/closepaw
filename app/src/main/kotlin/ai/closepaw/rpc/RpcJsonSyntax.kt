package ai.closepaw.rpc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

/** Bounds tree depth and rejects ambiguous input before parsing it as a JSON tree. */
internal class RpcJsonSyntax(private val input: String) {
    private var index = 0

    fun validate() {
        value(0)
        whitespace()
        require(index == input.length)
    }

    private fun value(depth: Int) {
        require(depth <= 128)
        whitespace()
        when (input.getOrNull(index)) {
            '{' -> collection('}', depth, objectKeys = true)
            '[' -> collection(']', depth, objectKeys = false)
            '"' -> string()
            't' -> literal("true")
            'f' -> literal("false")
            'n' -> literal("null")
            else -> number()
        }
    }

    private fun collection(end: Char, depth: Int, objectKeys: Boolean) {
        index++
        whitespace()
        if (take(end)) return
        val keys = if (objectKeys) HashSet<String>() else null
        do {
            whitespace()
            if (keys != null) {
                val start = index
                string()
                require(keys.add(Json.parseToJsonElement(input.substring(start, index)).jsonPrimitive.content))
                whitespace()
                require(take(':'))
            }
            value(depth + 1)
            whitespace()
        } while (take(','))
        require(take(end))
    }

    private fun string() {
        require(take('"'))
        while (!take('"')) {
            val char = input[index++]
            require(char >= ' ')
            if (char == '\\') {
                val escape = input[index++]
                if (escape == 'u') {
                    repeat(4) { require(input[index++] in "0123456789abcdefABCDEF") }
                } else {
                    require(escape in "\"\\/bfnrt")
                }
            }
        }
    }

    private fun number() {
        take('-')
        if (!take('0')) {
            require(input.getOrNull(index)?.let { it in '1'..'9' } == true)
            digits()
        }
        if (take('.')) digits()
        if (take('e') || take('E')) {
            if (!take('+')) take('-')
            digits()
        }
    }

    private fun digits() {
        val start = index
        while (input.getOrNull(index)?.let { it in '0'..'9' } == true) index++
        require(index > start)
    }

    private fun literal(value: String) {
        require(input.startsWith(value, index))
        index += value.length
    }

    private fun whitespace() {
        while (input.getOrNull(index)?.let { it in " \t\r\n" } == true) index++
    }

    private fun take(char: Char): Boolean {
        if (input.getOrNull(index) != char) return false
        index++
        return true
    }
}
