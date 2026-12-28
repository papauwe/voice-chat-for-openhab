package de.schusterimweb.voicechat.data

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for OpenHabClient with MockWebServer - no real openHAB server needed.
 */
class OpenHabClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val base get() = "http://localhost:${server.port}"

    private fun settings(
        mode: ChatMode = ChatMode.OPENHAB5_CHAT,
        conversationId: String = "abc",
        apiToken: String = "",
        username: String = "",
        password: String = "",
        customPath: String = "",
        serverUrl: String = base,
    ) = AppSettings(
        serverUrl = serverUrl,
        chatMode = mode,
        conversationId = conversationId,
        apiToken = apiToken,
        username = username,
        password = password,
        customPath = customPath,
    )

    /** Dispatcher: 1st GET -> firstGet, further GETs -> laterGet, POST -> postBody (default: empty). */
    private fun conversationDispatcher(firstGet: String, laterGet: String, postBody: String = "") =
        object : Dispatcher() {
            val getCalls = AtomicInteger()
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "GET") {
                    val n = getCalls.incrementAndGet()
                    return MockResponse().setBody(if (n == 1) firstGet else laterGet)
                }
                return MockResponse().setBody(postBody)
            }
        }

    /**
     * Dispatcher for the tool-call flow: POST -> empty body, GET /rest/items/ ->
     * body from the item map (else 404), other GETs -> conversation histories.
     */
    private fun toolCallDispatcher(
        firstHistory: String,
        laterHistory: String,
        items: Map<String, String> = emptyMap(),
    ) = object : Dispatcher() {
        val itemPaths = mutableListOf<String?>()
        private var conversationGets = 0
        override fun dispatch(request: RecordedRequest): MockResponse = when {
            request.method == "POST" -> MockResponse().setBody("")
            request.path!!.startsWith("/rest/items/") -> {
                itemPaths += request.path
                items[request.path!!.substringAfter("/rest/items/")]
                    ?.let { MockResponse().setBody(it) }
                    ?: MockResponse().setResponseCode(404)
            }
            else -> MockResponse().setBody(
                if (++conversationGets == 1) firstHistory else laterHistory
            )
        }
    }

    /** Single history message as JSON (same field names as the real server). */
    private fun message(id: Int, role: String, content: String): String =
        JSONObject().put("id", id).put("role", role).put("content", content).toString()

    /** TOOL_CALL message with the ChatGPT binding's JSON content format. */
    private fun toolCallMessage(
        id: Int,
        item: String = "Fernseher_Power",
        command: String = "ON",
    ): String = message(
        id,
        "TOOL_CALL",
        JSONObject()
            .put("id", "call_1")
            .put("tool", "items_control")
            .put("params", JSONObject().put("itemName", item).put("command", command))
            .toString(),
    )

    private fun history(vararg messages: String): String =
        """{"messages":[""" + messages.joinToString(",") + """]}"""

    // ---------- openHAB 5 Chat ----------

    @Test
    fun `openhab5 with plain-text answer returns answer text`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET")
                    MockResponse().setBody("""{"messages":[{"id":1,"role":"OPENHAB","content":"alt"}]}""")
                else MockResponse().setBody("Die Temperatur liegt bei 21 Grad.")
        }
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        val result = client.send("Wie ist die Temperatur?")
        assertEquals("Die Temperatur liegt bei 21 Grad.", result.getOrThrow().answer)

        val get = server.takeRequest()
        assertEquals("/rest/voice/conversations/abc", get.path)
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertTrue(post.path!!.startsWith("/rest/voice/interpreters"))
        assertEquals("abc", post.requestUrl!!.queryParameter("conversation"))
        assertEquals("Wie ist die Temperatur?", post.body.readUtf8())
        assertEquals("de", post.getHeader("Accept-Language"))
    }

    @Test
    fun `openhab5 with empty body fetches new answer from the history`() = runTest {
        server.dispatcher = conversationDispatcher(
            firstGet = """{"messages":[{"id":1,"role":"OPENHAB","content":"alt"}]}""",
            laterGet = """{"messages":[{"id":1,"role":"OPENHAB","content":"alt"},{"id":2,"role":"OPENHAB","content":"neu"}]}""",
        )
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        assertEquals("neu", client.send("Mach das Licht an").getOrThrow().answer)
    }

    @Test
    fun `openhab5 chart img tag is stripped and exposed as absolute url`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                "Hier ist der Temperaturverlauf: <img src=\"/chart?items=Wohnzimmer_Temperatur&period=D\">"
            )
        }
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        val reply = client.send("Zeig den Temperaturverlauf").getOrThrow()
        assertEquals("Hier ist der Temperaturverlauf:", reply.answer)
        assertEquals(
            "$base/chart?items=Wohnzimmer_Temperatur&period=D",
            reply.chartUrl,
        )
    }

    @Test
    fun `openhab5 chart tag from conversation history is stripped`() = runTest {
        server.dispatcher = conversationDispatcher(
            firstGet = history(message(0, "USER", "Verlauf?")),
            laterGet = history(
                message(0, "USER", "Verlauf?"),
                message(1, "OPENHAB", "Gestern war es mild. <img src='/chart?items=Temp&period=D' width='100%'>"),
            ),
        )
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        val reply = client.send("Verlauf?").getOrThrow()
        assertEquals("Gestern war es mild.", reply.answer)
        assertEquals("$base/chart?items=Temp&period=D", reply.chartUrl)
    }

    @Test
    fun `openhab5 plain answer has no chart url`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("Die Temperatur liegt bei 21 Grad.")
        }
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        val reply = client.send("Wie ist die Temperatur?").getOrThrow()
        assertEquals("Die Temperatur liegt bei 21 Grad.", reply.answer)
        assertNull(reply.chartUrl)
    }

    @Test
    fun `openhab5 empty answer with TOOL_RETURN uses tool return`() = runTest {
        server.dispatcher = conversationDispatcher(
            firstGet = """{"messages":[{"id":1,"role":"TOOL_RETURN","content":"erledigt"}]}""",
            laterGet = """{"messages":[{"id":1,"role":"TOOL_RETURN","content":"erledigt"},{"id":2,"role":"TOOL_RETURN","content":"okay"}]}""",
        )
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        assertEquals("okay", client.send("Licht an").getOrThrow().answer)
    }

    @Test
    fun `openhab5 without new messages returns fallback text`() = runTest {
        server.dispatcher = conversationDispatcher(
            firstGet = """{"messages":[]}""",
            laterGet = """{"messages":[]}""",
        )
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        assertEquals("✅ Command sent to openHAB.", client.send("Licht an").getOrThrow().answer)
    }

    @Test
    fun `openhab5 with blank OPENHAB message returns blank answer`() = runTest {
        // A blank OPENHAB message = tool ran, but no verbal answer. The raw blank
        // value must reach the caller so the empty-answer counter can detect it.
        server.dispatcher = conversationDispatcher(
            firstGet = """{"messages":[{"id":1,"role":"OPENHAB","content":"alt"}]}""",
            laterGet = """{"messages":[{"id":1,"role":"OPENHAB","content":"alt"},{"id":2,"role":"OPENHAB","content":""}]}""",
        )
        val client = OpenHabClient({
            AppSettings(serverUrl = base, chatMode = ChatMode.OPENHAB5_CHAT, conversationId = "abc")
        })
        assertEquals("", client.send("Wie ist die Temperatur?").getOrThrow().answer)
    }

    // ---------- Tool calls (executed commands) ----------

    @Test
    fun `openhab5 tool call without verbal answer resolves item labels`() = runTest {
        val dispatcher = toolCallDispatcher(
            firstHistory = history(message(1, "OPENHAB", "alt")),
            laterHistory = history(
                message(1, "OPENHAB", "alt"),
                toolCallMessage(2),
                message(3, "OPENHAB", ""),
            ),
            items = mapOf("Fernseher_Power" to """{"name":"Fernseher_Power","label":"Fernseher","type":"Switch"}"""),
        )
        server.dispatcher = dispatcher
        val reply = OpenHabClient({ settings() }).send("Fernseher an").getOrThrow()
        assertEquals("", reply.answer)
        assertEquals(1, reply.toolCalls.size)
        assertEquals("items_control", reply.toolCalls[0].tool)
        assertEquals("Fernseher_Power", reply.toolCalls[0].itemName)
        assertEquals("ON", reply.toolCalls[0].commandValue)
        assertEquals("Fernseher", reply.toolCalls[0].itemLabel)
        assertEquals("Fernseher → ON", reply.toolCalls[0].describe())
        assertEquals(listOf("/rest/items/Fernseher_Power"), dispatcher.itemPaths)
    }

    @Test
    fun `openhab5 multiple tool calls are all collected`() = runTest {
        val dispatcher = toolCallDispatcher(
            firstHistory = history(message(1, "OPENHAB", "alt")),
            laterHistory = history(
                message(1, "OPENHAB", "alt"),
                toolCallMessage(2, item = "DummyTV_Power", command = "OFF"),
                message(3, "TOOL_RETURN", "OFF"),
                toolCallMessage(4, item = "DummyReceiver_Power", command = "OFF"),
                message(5, "TOOL_RETURN", "OFF"),
                message(6, "OPENHAB", ""),
            ),
            items = mapOf(
                "DummyTV_Power" to """{"name":"DummyTV_Power","label":"Fernseher"}""",
                "DummyReceiver_Power" to """{"name":"DummyReceiver_Power","label":"Verstärker"}""",
            ),
        )
        server.dispatcher = dispatcher
        val reply = OpenHabClient({ settings() }).send("Mach alles aus").getOrThrow()
        assertEquals("", reply.answer)
        assertEquals(2, reply.toolCalls.size)
        assertEquals("Fernseher → OFF", reply.toolCalls[0].describe())
        assertEquals("Verstärker → OFF", reply.toolCalls[1].describe())
        assertEquals(2, dispatcher.itemPaths.size) // one lookup per unique item
    }

    @Test
    fun `openhab5 repeated tool call on the same item looks it up only once`() = runTest {
        val dispatcher = toolCallDispatcher(
            firstHistory = history(message(1, "OPENHAB", "alt")),
            laterHistory = history(
                message(1, "OPENHAB", "alt"),
                toolCallMessage(2, command = "ON"),
                message(3, "OPENHAB", ""),
                toolCallMessage(4, command = "OFF"),
                message(5, "OPENHAB", ""),
            ),
            items = mapOf("Fernseher_Power" to """{"name":"Fernseher_Power","label":"Fernseher"}"""),
        )
        server.dispatcher = dispatcher
        val reply = OpenHabClient({ settings() }).send("Fernseher schalten").getOrThrow()
        assertEquals("", reply.answer)
        assertEquals(2, reply.toolCalls.size)
        assertEquals("Fernseher → OFF", reply.toolCalls[1].describe())
        assertEquals(1, dispatcher.itemPaths.size) // same item -> single lookup
    }

    @Test
    fun `openhab5 failing label lookup falls back to the technical name`() = runTest {
        server.dispatcher = toolCallDispatcher(
            firstHistory = history(message(1, "OPENHAB", "alt")),
            laterHistory = history(
                message(1, "OPENHAB", "alt"),
                toolCallMessage(2),
                message(3, "OPENHAB", ""),
            ),
            // empty item map -> 404 on the label lookup
        )
        val reply = OpenHabClient({ settings() }).send("Fernseher an").getOrThrow()
        assertNull(reply.toolCalls[0].itemLabel)
        assertEquals("Fernseher_Power → ON", reply.toolCalls[0].describe())
    }

    @Test
    fun `openhab5 tool calls with verbal answer are not label-resolved`() = runTest {
        val dispatcher = toolCallDispatcher(
            firstHistory = history(message(1, "OPENHAB", "alt")),
            laterHistory = history(
                message(1, "OPENHAB", "alt"),
                toolCallMessage(2),
                message(3, "OPENHAB", "Fernseher ist eingeschaltet."),
            ),
        )
        server.dispatcher = dispatcher
        val reply = OpenHabClient({ settings() }).send("Fernseher an").getOrThrow()
        assertEquals("Fernseher ist eingeschaltet.", reply.answer)
        assertEquals(1, reply.toolCalls.size)
        assertNull(reply.toolCalls[0].itemLabel)
        assertEquals(0, dispatcher.itemPaths.size) // no extra requests needed
    }

    @Test
    fun `openhab5 tool calls from previous turns are not collected`() = runTest {
        val dispatcher = toolCallDispatcher(
            // lastKnownId = 2 -> the TOOL_CALL with id 1 is old history
            firstHistory = history(toolCallMessage(1), message(2, "OPENHAB", "alt")),
            laterHistory = history(
                toolCallMessage(1),
                message(2, "OPENHAB", "alt"),
                message(3, "OPENHAB", ""),
            ),
        )
        server.dispatcher = dispatcher
        val reply = OpenHabClient({ settings() }).send("Frage").getOrThrow()
        assertEquals("", reply.answer)
        assertEquals(0, reply.toolCalls.size)
        assertEquals(0, dispatcher.itemPaths.size)
    }

    @Test
    fun `openhab5 tool call with unknown content format does not crash`() = runTest {
        server.dispatcher = toolCallDispatcher(
            firstHistory = history(message(1, "OPENHAB", "alt")),
            laterHistory = history(
                message(1, "OPENHAB", "alt"),
                message(2, "TOOL_CALL", "kein json"),
                message(3, "OPENHAB", ""),
            ),
        )
        val reply = OpenHabClient({ settings() }).send("Frage").getOrThrow()
        assertEquals("", reply.answer)
        assertEquals(0, reply.toolCalls.size)
    }

    // ---------- HABot ----------

    @Test
    fun `habot extracts answer field`() = runTest {
        server.enqueue(MockResponse().setBody("""{"answer":"Alles aus"}"""))
        val client = OpenHabClient({ settings(ChatMode.HABOT) })
        assertEquals("Alles aus", client.send("Mach alles aus").getOrThrow().answer)
        val req = server.takeRequest()
        assertEquals("/rest/habot/chat", req.path)
        assertEquals("Mach alles aus", req.body.readUtf8())
    }

    @Test
    fun `habot extracts text field as fallback`() = runTest {
        server.enqueue(MockResponse().setBody("""{"text":"Hallo"}"""))
        val client = OpenHabClient({ settings(ChatMode.HABOT) })
        assertEquals("Hallo", client.send("hi").getOrThrow().answer)
    }

    @Test
    fun `habot extracts message field as fallback`() = runTest {
        server.enqueue(MockResponse().setBody("""{"message":"Fertig"}"""))
        val client = OpenHabClient({ settings(ChatMode.HABOT) })
        assertEquals("Fertig", client.send("hi").getOrThrow().answer)
    }

    @Test
    fun `habot non-JSON body is returned raw`() = runTest {
        server.enqueue(MockResponse().setBody("kein json"))
        val client = OpenHabClient({ settings(ChatMode.HABOT) })
        assertEquals("kein json", client.send("hi").getOrThrow().answer)
    }

    // ---------- Voice Interpreter ----------

    @Test
    fun `voice mode URL-encodes command and returns fallback`() = runTest {
        server.enqueue(MockResponse().setBody(""))
        val client = OpenHabClient({ settings(ChatMode.VOICE) })
        assertEquals("✅ Command sent to openHAB.", client.send("Lampe Wohnzimmer an").getOrThrow().answer)
        val req = server.takeRequest()
        assertEquals("/rest/voice/interpret?text=Lampe+Wohnzimmer+an", req.path)
        assertEquals("POST", req.method)
    }

    // ---------- Custom Endpoint ----------

    @Test
    fun `custom mode posts JSON to customPath`() = runTest {
        server.enqueue(MockResponse().setBody("""{"message":"Fertig"}"""))
        val client = OpenHabClient({ settings(ChatMode.CUSTOM, customPath = "/rest/mybridge") })
        assertEquals("Fertig", client.send("Status").getOrThrow().answer)
        val req = server.takeRequest()
        assertEquals("/rest/mybridge", req.path)
        assertEquals("""{"message":"Status"}""", req.body.readUtf8())
    }

    // ---------- Auth ----------

    @Test
    fun `token sets Bearer and X-OpenHAB-Token headers`() = runTest {
        server.enqueue(MockResponse().setBody("ok"))
        val client = OpenHabClient({ settings(ChatMode.HABOT, apiToken = "tok123") })
        client.send("hi")
        val req = server.takeRequest()
        assertEquals("tok123", req.getHeader("X-OpenHAB-Token"))
        assertEquals("Bearer tok123", req.getHeader("Authorization"))
    }

    @Test
    fun `basic auth sets Authorization header`() = runTest {
        server.enqueue(MockResponse().setBody("ok"))
        val client = OpenHabClient({ settings(ChatMode.HABOT, username = "u", password = "p") })
        client.send("hi")
        val req = server.takeRequest()
        assertEquals("Basic dTpw", req.getHeader("Authorization"))
    }

    @Test
    fun `basic auth overrides token authorization`() = runTest {
        server.enqueue(MockResponse().setBody("ok"))
        val client = OpenHabClient({
            settings(ChatMode.HABOT, apiToken = "tok123", username = "u", password = "p")
        })
        client.send("hi")
        val req = server.takeRequest()
        assertEquals("tok123", req.getHeader("X-OpenHAB-Token"))
        assertEquals("Basic dTpw", req.getHeader("Authorization"))
    }

    // ---------- Error cases ----------

    @Test
    fun `missing server URL fails with hint`() = runTest {
        val client = OpenHabClient({ settings(ChatMode.HABOT, serverUrl = "") })
        val result = client.send("hi")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("No server URL configured"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `404 in openhab5 mode returns LLM hint`() = runTest {
        // 2x 404: the first GET (conversation) and the POST each need a response
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        val client = OpenHabClient({ settings(ChatMode.OPENHAB5_CHAT, conversationId = "abc") })
        val msg = client.send("hi").exceptionOrNull()!!.message!!
        assertTrue(msg.startsWith("404"))
        assertTrue(msg.contains("LLM interpreter installed"))
    }

    @Test
    fun `401 returns authentication hint`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        val client = OpenHabClient({ settings(ChatMode.HABOT) })
        val msg = client.send("hi").exceptionOrNull()!!.message!!
        assertTrue(msg.contains("401"))
        assertTrue(msg.contains("Check authentication"))
    }

    // ---------- deleteConversation ----------

    @Test
    fun `deleteConversation deletes in openhab5 mode via DELETE`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = OpenHabClient({ settings(ChatMode.OPENHAB5_CHAT, conversationId = "abc") })
        client.deleteConversation()
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/rest/voice/conversations/abc", req.path)
    }

    @Test
    fun `deleteConversation is ignored in other modes`() = runTest {
        val client = OpenHabClient({ settings(ChatMode.HABOT, conversationId = "abc") })
        client.deleteConversation()
        assertEquals(0, server.requestCount)
    }
}
