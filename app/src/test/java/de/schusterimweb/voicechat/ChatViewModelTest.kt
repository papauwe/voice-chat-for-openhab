package de.schusterimweb.voicechat

import android.app.Application
import de.schusterimweb.voicechat.data.AppSettings
import de.schusterimweb.voicechat.data.ChatMessage
import de.schusterimweb.voicechat.data.OpenHabApi
import de.schusterimweb.voicechat.data.OpenHabReply
import de.schusterimweb.voicechat.data.SettingsStore
import de.schusterimweb.voicechat.data.ToolCall
import de.schusterimweb.voicechat.voice.SpeechEngine
import de.schusterimweb.voicechat.voice.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for ChatViewModel with fakes (no Robolectric, no Android services).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var store: FakeSettingsStore
    private lateinit var client: FakeClient
    private lateinit var tts: FakeTts
    private lateinit var speech: FakeSpeech
    private lateinit var vm: ChatViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        store = FakeSettingsStore()
        client = FakeClient()
        tts = FakeTts()
        speech = FakeSpeech()
        vm = ChatViewModel(Application(), store, client, tts, speech, DefaultChatStrings)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val userMsgs get() = vm.messages.value.filter { it.role == ChatMessage.Role.USER }
    private val lastMsg get() = vm.messages.value.last()

    // ---------- Initialisierung ----------

    @Test
    fun `init creates conversation ID when empty`() {
        assertTrue(store.settings.value.conversationId.isNotBlank())
    }

    @Test
    fun `init keeps existing conversation ID`() {
        val store2 = FakeSettingsStore(AppSettings(conversationId = "fixed"))
        val vm2 = ChatViewModel(Application(), store2, client, tts, speech, DefaultChatStrings)
        assertEquals("fixed", vm2.settings.value.conversationId)
    }

    // ---------- sendText ----------

    @Test
    fun `empty input is ignored`() = runTest {
        vm.sendText("   ")
        advanceUntilIdle()
        assertEquals(1, vm.messages.value.size)
        assertEquals(null, client.lastText)
    }

    @Test
    fun `successful answer appends USER and ASSISTANT messages and sends TTS`() = runTest {
        client.result = Result.success(OpenHabReply("Antwort"))
        vm.sendText("Frage")
        advanceUntilIdle()
        assertEquals(ChatMessage.Role.USER, vm.messages.value[1].role)
        assertEquals("Frage", vm.messages.value[1].text)
        assertEquals(ChatMessage.Role.ASSISTANT, vm.messages.value[2].role)
        assertEquals("Antwort", vm.messages.value[2].text)
        assertFalse(vm.isSending.value)
        assertEquals(listOf("Antwort"), tts.spoken)
    }

    @Test
    fun `markdown in answer is stripped for TTS`() = runTest {
        client.result = Result.success(OpenHabReply("## Titel\n**wichtig** ✅"))
        vm.sendText("Frage")
        advanceUntilIdle()
        assertEquals(listOf("Titel\nwichtig"), tts.spoken)
    }

    @Test
    fun `TTS disabled - nothing spoken`() = runTest {
        store.save(store.settings.value.copy(ttsEnabled = false))
        client.result = Result.success(OpenHabReply("Antwort"))
        vm.sendText("Frage")
        advanceUntilIdle()
        assertTrue(tts.spoken.isEmpty())
    }

    @Test
    fun `error creates SYSTEM message without TTS`() = runTest {
        client.result = Result.failure(IOException("404 - Kein LLM-Interpreter"))
        vm.sendText("Frage")
        advanceUntilIdle()
        assertEquals(ChatMessage.Role.SYSTEM, lastMsg.role)
        assertTrue(lastMsg.text.startsWith("⚠️"))
        assertTrue(lastMsg.text.contains("404"))
        assertFalse(vm.isSending.value)
        assertTrue(tts.spoken.isEmpty())
    }

    @Test
    fun `duplicate send while request is running is ignored`() = runTest {
        vm.sendText("erste")
        vm.sendText("zweite")
        advanceUntilIdle()
        assertEquals("erste", client.lastText)
        assertEquals(listOf("erste"), userMsgs.map { it.text })
    }

    // ---------- clearChat ----------

    @Test
    fun `clearChat clears history and sets new conversation ID`() = runTest {
        val oldId = store.settings.value.conversationId
        vm.sendText("Frage")
        advanceUntilIdle()
        vm.clearChat()
        advanceUntilIdle()
        assertTrue(client.deleted)
        assertTrue(store.settings.value.conversationId != oldId)
        assertEquals(1, vm.messages.value.size)
    }

    // ---------- Auto-Reset nach leeren Antworten ----------

    @Test
    fun `three empty replies in a row reset the conversation`() = runTest {
        val oldId = store.settings.value.conversationId
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        vm.sendText("Frage 1"); advanceUntilIdle()
        vm.sendText("Frage 2"); advanceUntilIdle()
        vm.sendText("Frage 3"); advanceUntilIdle()
        assertTrue("deleteConversation sollte aufgerufen werden", client.deleted)
        assertTrue("neue Conversation-ID erwartet", store.settings.value.conversationId != oldId)
        // clearChat setzt den Verlauf zurueck, haengt die Info-Nachricht und die
        // (leere) Antwort an -> genau zwei Nachrichten nach dem Reset.
        assertEquals(2, vm.messages.value.size)
    }

    @Test
    fun `two empty replies followed by a real answer do not reset`() = runTest {
        val oldId = store.settings.value.conversationId
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        client.resultQueue.addLast(Result.success(OpenHabReply("Antwort")))
        vm.sendText("Frage 1"); advanceUntilIdle()
        vm.sendText("Frage 2"); advanceUntilIdle()
        vm.sendText("Frage 3"); advanceUntilIdle()
        assertFalse("kein Reset bei unterbrochener Serie", client.deleted)
        assertEquals(oldId, store.settings.value.conversationId)
        assertEquals("Antwort", lastMsg.text)
    }

    @Test
    fun `failure interrupts the empty-reply counter`() = runTest {
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        client.resultQueue.addLast(Result.failure(IOException("offline")))
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        vm.sendText("Frage 1"); advanceUntilIdle()
        vm.sendText("Frage 2"); advanceUntilIdle()
        vm.sendText("Frage 3"); advanceUntilIdle()
        assertFalse("Fehler soll den Zaehler zuruecksetzen", client.deleted)
    }

    @Test
    fun `blank reply shows fallback text and counts towards reset`() = runTest {
        client.result = Result.success(OpenHabReply(""))
        vm.sendText("Frage")
        advanceUntilIdle()
        assertEquals(DefaultChatStrings.commandSent, lastMsg.text)
        assertFalse(client.deleted)
        client.result = Result.success(OpenHabReply("Antwort"))
        vm.sendText("Nochmal")
        advanceUntilIdle()
        assertFalse("interrupted series -> no reset", client.deleted)
    }

    // ---------- Tool calls (executed commands) ----------

    @Test
    fun `empty answer with tool calls shows the executed commands`() = runTest {
        client.result = Result.success(
            OpenHabReply(
                answer = "",
                toolCalls = listOf(
                    ToolCall("items_control", "Fernseher_Power", "ON", "Fernseher"),
                    ToolCall("items_control", "Receiver_Power", "OFF", "Verstärker"),
                ),
            )
        )
        vm.sendText("Mach alles aus")
        advanceUntilIdle()
        assertEquals(
            "✅ Command sent to openHAB:\n- Fernseher → ON\n- Verstärker → OFF",
            lastMsg.text,
        )
        // The command info is display-only: not read aloud, no auto reset.
        assertTrue(tts.spoken.isEmpty())
        assertFalse(client.deleted)
    }

    @Test
    fun `empty answer without tool calls shows the plain fallback`() = runTest {
        client.result = Result.success(OpenHabReply(""))
        vm.sendText("Frage")
        advanceUntilIdle()
        assertEquals(DefaultChatStrings.commandSent, lastMsg.text)
    }

    @Test
    fun `empty turns with tool calls still count towards the auto reset`() = runTest {
        client.resultQueue.addLast(
            Result.success(OpenHabReply("", listOf(ToolCall("items_control", "TV", "ON", "Fernseher"))))
        )
        client.resultQueue.addLast(
            Result.success(OpenHabReply("", listOf(ToolCall("items_control", "TV", "OFF", "Fernseher"))))
        )
        client.resultQueue.addLast(Result.success(OpenHabReply("")))
        vm.sendText("Frage 1"); advanceUntilIdle()
        vm.sendText("Frage 2"); advanceUntilIdle()
        vm.sendText("Frage 3"); advanceUntilIdle()
        assertTrue("three empty turns with commands -> reset", client.deleted)
    }

    // ---------- saveSettings ----------

    @Test
    fun `saveSettings keeps conversation ID when new ID is empty`() {
        val id = store.settings.value.conversationId
        vm.saveSettings(AppSettings(serverUrl = "http://x:8080"))
        assertEquals("http://x:8080", store.settings.value.serverUrl)
        assertEquals(id, store.settings.value.conversationId)
    }

    // ---------- onMicClick ----------

    @Test
    fun `onMicClick starts speech recognition with language setting and stops TTS`() {
        vm.onMicClick()
        assertEquals("de-DE", speech.startLanguage)
        assertTrue(tts.stopped)
    }

    @Test
    fun `onMicClick stops running recognition`() {
        speech.isListening.value = true
        vm.onMicClick()
        assertTrue(speech.stopCount > 0)
    }

    @Test
    fun `speech recognition result triggers sendText`() = runTest {
        vm.onMicClick()
        speech.onResultCallback!!.invoke("Sprachbefehl")
        advanceUntilIdle()
        assertEquals("Sprachbefehl", client.lastText)
        assertEquals(listOf("Sprachbefehl"), userMsgs.map { it.text })
    }

    // ---------- Fakes ----------

    private class FakeSettingsStore(initial: AppSettings = AppSettings()) : SettingsStore {
        private val _settings = MutableStateFlow(initial)
        override val settings: StateFlow<AppSettings> = _settings
        override fun save(new: AppSettings) {
            _settings.value = new
        }
    }

    private class FakeClient : OpenHabApi {
        var result: Result<OpenHabReply> = Result.success(OpenHabReply("Antwort"))

        /** When filled, entries are consumed before [result] (for answer sequences). */
        val resultQueue = ArrayDeque<Result<OpenHabReply>>()
        var lastText: String? = null
        var deleted = false
        override suspend fun send(text: String): Result<OpenHabReply> {
            lastText = text
            return if (resultQueue.isNotEmpty()) resultQueue.removeFirst() else result
        }
        override suspend fun deleteConversation(): Result<Unit> {
            deleted = true
            return Result.success(Unit)
        }
    }

    private class FakeTts : TtsEngine {
        val spoken = mutableListOf<String>()
        var stopped = false
        var shutdown = false
        override fun speak(text: String, languageTag: String) {
            spoken += text
        }
        override fun stop() {
            stopped = true
        }
        override fun shutdown() {
            shutdown = true
        }
    }

    private class FakeSpeech : SpeechEngine {
        override val isListening = MutableStateFlow(false)
        override val partial = MutableStateFlow("")
        override val status = MutableStateFlow<String?>(null)
        override val error = MutableStateFlow<String?>(null)
        var startLanguage: String? = null
        var onResultCallback: ((String) -> Unit)? = null
        var stopCount = 0
        var released = false
        override fun start(language: String, onResult: (String) -> Unit) {
            startLanguage = language
            onResultCallback = onResult
        }
        override fun stop() {
            stopCount++
        }
        override fun release() {
            released = true
        }
    }
}
