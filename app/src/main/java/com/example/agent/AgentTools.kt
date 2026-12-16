package com.example.agent

internal fun json(vararg fields: Pair<String, Any?>): Map<String, Any?> = linkedMapOf(*fields)

internal fun invalid(message: String): Nothing = throw AgentError("invalid_arguments", message, 400)

internal data class Argument(val name: String, val schema: Map<String, Any?>, val required: Boolean)

internal fun string(name: String, required: Boolean = true, max: Int = 30_000, allowEmpty: Boolean = false) =
    Argument(name, json("type" to "string", "maxLength" to max, "minLength" to if (allowEmpty) 0 else 1), required)

internal fun enumString(name: String, values: List<String>, required: Boolean = true) =
    Argument(name, json("type" to "string", "enum" to values), required)

internal fun flag(name: String, required: Boolean = true) =
    Argument(name, json("type" to "boolean"), required)

internal fun count(name: String, min: Int = 0, max: Int = Int.MAX_VALUE, required: Boolean = false) =
    Argument(name, json("type" to "integer", "minimum" to min, "maximum" to max), required)

internal fun Map<String, Any?>.reqString(name: String): String =
    this[name] as? String ?: invalid("Missing $name.")

internal fun Map<String, Any?>.optString(name: String, fallback: String = ""): String =
    (this[name] as? String) ?: fallback

internal fun Map<String, Any?>.reqBoolean(name: String): Boolean =
    this[name] as? Boolean ?: invalid("Missing $name.")

internal fun Map<String, Any?>.optInt(name: String, fallback: Int): Int =
    (this[name] as? Number)?.toInt() ?: fallback

/**
 * Schema-driven & scope-enforcing command registry driving both MCP discovery and runtime dispatch.
 * Enforces privilege separation at the router layer before any tool action runs.
 */
internal class AgentTools {
    private class Tool(
        val spec: Map<String, Any?>,
        val requiredScope: TokenScope,
        val args: List<Argument>,
        val action: suspend Map<String, Any?>.(TokenScope) -> Map<String, Any?>,
    )

    private val tools = linkedMapOf<String, Tool>()

    fun tool(
        name: String,
        description: String,
        vararg args: Argument,
        requiredScope: TokenScope = TokenScope.READ_CHAT,
        action: suspend Map<String, Any?>.(TokenScope) -> Map<String, Any?>,
    ) {
        check(name !in tools)
        val schema = json(
            "type" to "object",
            "additionalProperties" to false,
            "properties" to json(*args.map { it.name to it.schema }.toTypedArray()),
            "required" to args.filter { it.required }.map { it.name },
        )
        tools[name] = Tool(
            json(
                "name" to name,
                "description" to description,
                "inputSchema" to schema,
                "requiredScope" to requiredScope.wireName,
            ),
            requiredScope,
            args.toList(),
            action,
        )
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun dispatch(request: Map<String, Any?>, callerScope: TokenScope): Map<String, Any?> {
        if (request.keys.any { it != "name" && it != "arguments" }) {
            invalid("Unknown request field.")
        }
        val name = request["name"] as? String ?: invalid("Missing tool name.")
        val input: Map<String, Any?> = if ("arguments" in request) {
            request["arguments"] as? Map<String, Any?> ?: invalid("Expected arguments object.")
        } else {
            emptyMap()
        }
        if (name == "discover") {
            val visible = tools.values.filter {
                callerScope == TokenScope.ADMIN_CLI || it.requiredScope == TokenScope.READ_CHAT
            }
            return json("tools" to visible.map { it.spec }, "scope" to callerScope.wireName)
        }
        val tool = tools[name] ?: throw AgentError("unknown_tool", "Use discover to list commands.", 404)

        // Hard privilege-separation enforcement at router layer BEFORE argument execution.
        if (tool.requiredScope == TokenScope.ADMIN_CLI && callerScope != TokenScope.ADMIN_CLI) {
            throw AgentError(
                "insufficient_scope",
                "Token scope '${callerScope.wireName}' is strictly read/chat only and cannot invoke '$name'.",
                403
            )
        }

        if (input.keys.any { key -> tool.args.none { it.name == key } }) {
            invalid("Unexpected argument for $name.")
        }
        for ((key, spec, required) in tool.args) {
            if (key !in input || input[key] == null) {
                if (required) invalid("Missing $key.")
                continue
            }
            val value = input[key]
            val valid = when (spec["type"] as String) {
                "string" -> {
                    val maxLen = (spec["maxLength"] as? Number)?.toInt() ?: Int.MAX_VALUE
                    val minLen = (spec["minLength"] as? Number)?.toInt() ?: 0
                    val enumVals = spec["enum"] as? List<String>
                    value is String &&
                        value.length <= maxLen &&
                        (minLen == 0 || value.isNotBlank()) &&
                        (enumVals == null || value in enumVals)
                }
                "boolean" -> value is Boolean
                "integer" -> (value is Int || value is Long) &&
                    (value as Number).toLong() in
                    ((spec["minimum"] as Number).toLong()..(spec["maximum"] as Number).toLong())
                else -> false
            }
            if (!valid) invalid("Invalid $key for $name.")
        }
        return tool.action(input, callerScope)
    }
}
