package de.schusterimweb.voicechat.data

import org.json.JSONException
import org.json.JSONObject

/**
 * Result of one send() round trip to openHAB.
 *
 * @param answer    verbal answer of the interpreter (blank if the model only
 *                  executed tools without producing a verbal answer). A chart
 *                  <img> tag, if any, is already stripped - see [chartUrl].
 * @param toolCalls tool calls the interpreter executed for this turn (only
 *                  filled in openHAB 5 chat mode; used to display the executed
 *                  commands when there is no verbal answer).
 * @param chartUrl  absolute URL of a chart image the model embedded via an
 *                  <img src="/chart?..."> tag (openHAB classic chart servlet);
 *                  null if the answer contains no chart. The tag is stripped
 *                  from [answer] so it is neither rendered as raw text nor
 *                  spoken by TTS.
 */
data class OpenHabReply(
    val answer: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val chartUrl: String? = null,
)

/**
 * Extracts the chart <img> tag the interpreter embeds for chart requests
 * (system prompt convention: `<img src="/chart?items=...&period=...">`).
 * openHAB's Main-UI chat renders the tag via v-html as an inline image; this
 * app strips it from the text and renders it as an image bubble instead.
 */
object ChartTag {
    /** Matches <img ... src="/chart?..." ...> (double or single quotes, extra attributes allowed). */
    private val IMG = Regex(
        """<img\s+[^>]*src\s*=\s*["'](/chart\?[^"']*)["'][^>]*/?>""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Removes the chart tag from [answer] and returns the cleaned text plus the
     * relative chart URL (null if the answer contains no chart tag).
     */
    fun extract(answer: String): Pair<String, String?> {
        val match = IMG.find(answer) ?: return answer to null
        val cleaned = answer.replaceRange(match.range, "")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        return cleaned to match.groupValues[1]
    }
}

/**
 * One tool call executed by the server-side LLM interpreter, parsed from a
 * TOOL_CALL message of the openHAB 5 conversation history. The conversation
 * stores each tool call as its own message, so a single user prompt may
 * produce several [ToolCall] instances.
 */
data class ToolCall(
    val tool: String,
    /** Item name the tool call targets, if present in the params. */
    val itemName: String?,
    /** Command/state value the tool call sets, if present in the params. */
    val commandValue: String?,
    /** Label of [itemName] resolved via the REST API (null = not resolved). */
    val itemLabel: String?,
) {
    /**
     * Human-readable description for the chat, e.g. "Fernseher → ON".
     * Falls back to the technical item name and finally to the tool name.
     */
    fun describe(): String = when {
        itemLabel != null && commandValue != null -> "$itemLabel → $commandValue"
        itemLabel != null -> itemLabel
        itemName != null && commandValue != null -> "$itemName → $commandValue"
        itemName != null -> itemName
        else -> tool.ifBlank { "?" }
    }

    companion object {
        /** Param keys that may carry the target item name. */
        private val ITEM_KEYS = listOf("itemName", "item")
        /** Param keys that may carry the command/state value. */
        private val VALUE_KEYS = listOf("command", "state", "value")

        /**
         * Parses the JSON content of a TOOL_CALL conversation message, e.g.
         * `{"id":"call_…","tool":"items_control","params":{"itemName":"…","command":"ON"}}`.
         * Tolerant parsing: unknown formats yield null instead of crashing.
         */
        fun fromContent(content: String): ToolCall? {
            if (content.isBlank()) return null
            val obj = try {
                JSONObject(content)
            } catch (_: JSONException) {
                return null
            }
            val tool = obj.optString("tool").takeIf { it.isNotBlank() }
                ?: obj.optString("name").takeIf { it.isNotBlank() }
                ?: return null
            var params: JSONObject? = obj.optJSONObject("params")
            if (params == null) {
                val arguments = obj.optString("arguments")
                if (arguments.isNotBlank()) {
                    params = try {
                        JSONObject(arguments)
                    } catch (_: JSONException) {
                        null
                    }
                }
            }
            return ToolCall(
                tool = tool,
                itemName = params?.let { p -> firstNonBlank(ITEM_KEYS.map { p.optString(it) }) },
                commandValue = params?.let { p -> firstNonBlank(VALUE_KEYS.map { p.optString(it) }) },
                itemLabel = null,
            )
        }

        /** First non-blank value (ignoring the "null" string for JSON nulls). */
        private fun firstNonBlank(values: List<String>): String? =
            values.firstOrNull { it.isNotBlank() && it != "null" }
    }
}