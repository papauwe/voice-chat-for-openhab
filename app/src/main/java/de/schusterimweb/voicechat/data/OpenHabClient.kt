package de.schusterimweb.voicechat.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Abstraction of the openHAB REST connection (testable without a real server).
 */
interface OpenHabApi {
    suspend fun send(text: String): Result<OpenHabReply>
    suspend fun deleteConversation(): Result<Unit>
}

/**
 * Minimal REST client for openHAB.
 *
 * Supports:
 *  - openHAB 5 chat:    POST /rest/voice/interpreters?conversation=...  (plain text in, plain text out)
 *  - HABot chat:        POST /rest/habot/chat        plain text in -> ChatReply JSON
 *  - Voice interpreter: POST /rest/voice/interpret?text=...
 *  - Custom endpoint:   POST <customPath>            {"message": ...}
 */
class OpenHabClient(
    private val settingsProvider: () -> AppSettings,
    textsOverride: OpenHabTexts? = null,
) : OpenHabApi {

    private val texts = textsOverride ?: DefaultOpenHabTexts
    // openHAB's Jetty closes idle keep-alive connections after ~30 s (default idleTimeout).
    // OkHttp's default pool keeps them for 5 minutes -> reusing such a connection throws
    // "unexpected end of stream". Keep the pool idle timeout BELOW the server's idle
    // timeout so OkHttp discards connections before the server closes them.
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(5, 20, TimeUnit.SECONDS))
        // Important: no silent retry for POST messages - otherwise the same
        // message could end up twice in the history on a dropped connection
        // (-> tools being executed twice on the server).
        .retryOnConnectionFailure(false)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val textType = "text/plain; charset=utf-8".toMediaType()

    override suspend fun send(text: String): Result<OpenHabReply> = withContext(Dispatchers.IO) {
        runCatching {
            val s = settingsProvider()
            require(s.hasServer) { texts.noServerConfigured }

            val base = s.serverUrl.trim().trimEnd('/')
            val conversationId = s.conversationId.ifBlank { UUID.randomUUID().toString() }

            // Before sending: remember the last known message ID (duplicate-answer fix)
            val lastKnownId = if (s.chatMode == ChatMode.OPENHAB5_CHAT) {
                fetchLastMessageId(base, s, conversationId)
            } else -1

            val request = when (s.chatMode) {
                ChatMode.OPENHAB5_CHAT -> Request.Builder()
                    .url("$base/rest/voice/interpreters?conversation=$conversationId")
                    .header("Accept-Language", s.sttLanguage.substringBefore('-'))
                    .post(text.toRequestBody(textType))
                    .build()
                    .addAuth(s)
                ChatMode.HABOT -> Request.Builder()
                    .url("$base/rest/habot/chat")
                    .post(text.toRequestBody(textType))
                    .build()
                    .addAuth(s)
                ChatMode.VOICE -> Request.Builder()
                    .url("$base/rest/voice/interpret?text=${URLEncoder.encode(text, "UTF-8")}")
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                    .addAuth(s)
                ChatMode.CUSTOM -> jsonPost("$base${s.customPath}", text).addAuth(s)
            }

            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("${response.code} - ${describeError(response.code, body, s.chatMode)}")
                }
                when {
                    s.chatMode == ChatMode.OPENHAB5_CHAT && body.isBlank() ->
                        // Empty body = e.g. a pure command without a verbal answer.
                        // Only read messages AFTER lastKnownId from the history -> no duplicated old answers.
                        fetchNewAnswer(base, s, conversationId, lastKnownId)
                    else -> {
                        val (text, chart) = ChartTag.extract(extractAnswer(s.chatMode, body))
                        OpenHabReply(text, chartUrl = chart?.let { base + it })
                    }
                }
            }
        }
    }

    /** Fetches the conversation (null if it does not exist yet or on error). */
    private fun fetchConversation(base: String, s: AppSettings, conversationId: String): JSONObject? {
        val request = Request.Builder()
            .url("$base/rest/voice/conversations/$conversationId")
            .get()
            .build()
            .addAuth(s)
        return client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) null
            else try { JSONObject(body) } catch (_: Exception) { null }
        }
    }

    /** Highest message ID of the conversation (-1 if empty/missing). */
    private fun fetchLastMessageId(base: String, s: AppSettings, conversationId: String): Int {
        val messages = fetchConversation(base, s, conversationId)?.optJSONArray("messages")
            ?: return -1
        var max = -1
        for (i in 0 until messages.length()) {
            val id = messages.optJSONObject(i)?.optInt("id", -1) ?: -1
            if (id > max) max = id
        }
        return max
    }

    /**
     * Fetches the new answer from the conversation history - but only messages
     * created AFTER our POST (id > lastKnownId).
     * Prefers the last OPENHAB message, otherwise the last TOOL_RETURN message,
     * otherwise a blank answer (or the "command sent" hint when no tool ran).
     * TOOL_CALL messages of this turn are collected as [ToolCall]s; the openHAB
     * 5 conversation stores each tool call as its own message, so a single
     * prompt can produce several of them.
     */
    private fun fetchNewAnswer(
        base: String,
        s: AppSettings,
        conversationId: String,
        lastKnownId: Int
    ): OpenHabReply {
        val messages = fetchConversation(base, s, conversationId)?.optJSONArray("messages")
            ?: return OpenHabReply(texts.commandSent)

        var lastOpenhab: String? = null
        var lastToolReturn = ""
        val toolCalls = mutableListOf<ToolCall>()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val id = m.optInt("id", -1)
            if (id <= lastKnownId) continue // old message -> skip
            val role = m.optString("role")
            val content = m.optString("content")
            when {
                // Keep the RAW content: a blank OPENHAB message means the model
                // ran a tool without producing a verbal answer. The caller must
                // be able to detect that (empty-answer counter / auto reset).
                role == "OPENHAB" -> lastOpenhab = content
                role == "TOOL_RETURN" && content.isNotBlank() -> lastToolReturn = content
                role == "TOOL_CALL" -> ToolCall.fromContent(content)?.let { toolCalls += it }
            }
        }
        val rawAnswer = when {
            lastOpenhab != null -> lastOpenhab
            lastToolReturn.isNotBlank() -> lastToolReturn
            // Preserve the old behavior for turns without any tool call.
            toolCalls.isEmpty() -> texts.commandSent
            else -> ""
        }
        // A chart <img> tag (system prompt convention) must not end up in the
        // displayed/spoken text - split it off and expose it as [OpenHabReply.chartUrl].
        val (stripped, chartPath) = ChartTag.extract(rawAnswer)
        val answer = stripped
        // Resolve the item labels only when the answer is blank - that is the
        // case where the caller displays the executed commands.
        val resolved = if (answer.isBlank() && toolCalls.isNotEmpty()) {
            resolveItemLabels(base, s, toolCalls)
        } else {
            toolCalls
        }
        return OpenHabReply(answer, resolved, chartUrl = chartPath?.let { base + it })
    }

    /**
     * Resolves the item labels of the tool calls via GET /rest/items/{name}.
     * One request per unique item name; failures keep the technical name.
     */
    private fun resolveItemLabels(base: String, s: AppSettings, toolCalls: List<ToolCall>): List<ToolCall> {
        val labels = HashMap<String, String?>()
        toolCalls.forEach { call ->
            val name = call.itemName ?: return@forEach
            if (!labels.containsKey(name)) labels[name] = fetchItemLabel(base, s, name)
        }
        return toolCalls.map { call ->
            val label = call.itemName?.let { labels[it] }
            if (label != null) call.copy(itemLabel = label) else call
        }
    }

    /** Label of an item via GET /rest/items/{name} (null on error or empty label). */
    private fun fetchItemLabel(base: String, s: AppSettings, itemName: String): String? {
        val request = Request.Builder()
            .url("$base/rest/items/${URLEncoder.encode(itemName, "UTF-8")}")
            .get()
            .build()
            .addAuth(s)
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body?.string().orEmpty()
            try {
                JSONObject(body).optString("label").takeIf { it.isNotBlank() && it != "null" }
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Deletes a server-side openHAB 5 conversation history (ignores errors, e.g. in other modes). */
    override suspend fun deleteConversation(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val s = settingsProvider()
            if (s.chatMode != ChatMode.OPENHAB5_CHAT || s.conversationId.isBlank()) return@runCatching
            val base = s.serverUrl.trim().trimEnd('/')
            val request = Request.Builder()
                .url("$base/rest/voice/conversations/${s.conversationId}")
                .delete()
                .build()
                .addAuth(s)
            client.newCall(request).execute().use { }
        }
    }

    private fun jsonPost(url: String, message: String): Request =
        Request.Builder()
            .url(url)
            .post(JSONObject().put("message", message).toString().toRequestBody(jsonType))
            .build()

    private fun Request.addAuth(s: AppSettings): Request {
        val builder = newBuilder()
        if (s.apiToken.isNotBlank()) {
            builder.header("X-OpenHAB-Token", s.apiToken)
            builder.header("Authorization", "Bearer ${s.apiToken}")
        }
        if (s.username.isNotBlank()) {
            val credentials = okhttp3.Credentials.basic(s.username, s.password)
            builder.header("Authorization", credentials)
        }
        return builder.build()
    }

    private fun extractAnswer(mode: ChatMode, body: String): String {
        if (mode == ChatMode.VOICE) {
            // The voice interpreter usually does not return an answer text.
            return texts.commandSent
        }
        if (mode == ChatMode.OPENHAB5_CHAT) {
            // Response is plain text (no JSON)
            return body.trim()
        }
        if (body.isBlank()) return texts.emptyResponse

        return try {
            val obj = JSONObject(body)
            sequenceOf("answer", "text", "message", "response", "result")
                .map { obj.optString(it) }
                .firstOrNull { it.isNotBlank() }
                ?: body.take(600)
        } catch (_: Exception) {
            body.take(600)
        }
    }

    private fun describeError(code: Int, body: String, mode: ChatMode): String {
        val hint = when {
            code == 404 && mode == ChatMode.OPENHAB5_CHAT -> texts.hintNoLlmInterpreter
            code == 404 && mode == ChatMode.HABOT -> texts.hintNoHabot
            code == 401 || code == 403 -> texts.hintCheckAuth
            else -> ""
        }
        val detail = body.take(200)
        return if (detail.isBlank()) hint.trimStart(' ', '-') else "$hint $detail".trim()
    }
}
