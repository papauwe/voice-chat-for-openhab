package de.schusterimweb.voicechat

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.schusterimweb.voicechat.data.AppSettings
import de.schusterimweb.voicechat.data.ChatMessage
import de.schusterimweb.voicechat.data.OpenHabApi
import de.schusterimweb.voicechat.data.OpenHabClient
import de.schusterimweb.voicechat.data.PrefsSettingsStore
import de.schusterimweb.voicechat.data.ResourceOpenHabTexts
import de.schusterimweb.voicechat.data.SettingsStore
import android.speech.SpeechRecognizer
import de.schusterimweb.voicechat.data.stripMarkdown
import de.schusterimweb.voicechat.voice.SpeechEngine
import de.schusterimweb.voicechat.voice.SpeechInput
import de.schusterimweb.voicechat.voice.SpeechRouter
import de.schusterimweb.voicechat.voice.TtsEngine
import de.schusterimweb.voicechat.voice.TtsManager
import de.schusterimweb.voicechat.voice.VoskModelStore
import de.schusterimweb.voicechat.voice.VoskSpeechInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

class ChatViewModel(
    app: Application,
    settingsStoreOverride: SettingsStore? = null,
    clientOverride: OpenHabApi? = null,
    ttsOverride: TtsEngine? = null,
    speechOverride: SpeechEngine? = null,
    chatStringsOverride: ChatStrings? = null,
) : AndroidViewModel(app) {

    // For the AndroidViewModelFactory (by viewModels()): it searches via reflection
    // for a constructor taking (Application). Kotlin default parameters do not
    // generate such an overload, hence this explicit secondary constructor.
    constructor(app: Application) : this(app, null, null, null, null, null)

    val settingsStore: SettingsStore = settingsStoreOverride ?: PrefsSettingsStore(app)

    private val clientImpl =
        clientOverride ?: OpenHabClient({ settingsStore.settings.value }, ResourceOpenHabTexts(app))
    private val ttsImpl = ttsOverride ?: TtsManager(app)
    // Router: system speech service if available, otherwise offline Vosk
    // (FireOS devices ship without a speech service). The setting
    // SttEngine forces one of the two engines.
    private val speechImpl = speechOverride ?: SpeechRouter(
        systemEngine = SpeechInput(app),
        offlineEngine = VoskSpeechInput(app, VoskModelStore(app)),
        preference = { settingsStore.settings.value.sttEngine },
        systemAvailable = { SpeechRecognizer.isRecognitionAvailable(app) },
        scope = viewModelScope,
    )
    private val strings = chatStringsOverride ?: ResourceChatStrings(app)

    val settings: StateFlow<AppSettings> = settingsStore.settings

    val isListening: StateFlow<Boolean> = speechImpl.isListening
    val partialText: StateFlow<String> = speechImpl.partial
    val speechError: StateFlow<String?> = speechImpl.error
    /** Non-blocking status of the speech engine (e.g. model download progress). */
    val speechStatus: StateFlow<String?> = speechImpl.status

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _messages = MutableStateFlow(
        listOf(
            ChatMessage(
                id = 0L,
                role = ChatMessage.Role.ASSISTANT,
                text = strings.greeting
            )
        )
    )
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private var nextId = 1L

    /** Counter for consecutive empty replies (indicates a stuck conversation). */
    private var consecutiveEmptyReplies = 0

    init {
        // Ensure a conversation ID for the openHAB 5 chat
        if (settings.value.conversationId.isBlank()) {
            settingsStore.save(settings.value.copy(conversationId = UUID.randomUUID().toString()))
        }
        // Warm up the speech engine (Vosk model preload) so the first mic tap
        // starts instantly - only the engine actually in use is prepared.
        viewModelScope.launch { speechImpl.prepare() }
    }

    fun onMicClick() {
        if (isListening.value) {
            speechImpl.stop()
        } else {
            ttsImpl.stop() // Barge-in: immediately mute a running answer
            speechImpl.start(language = settings.value.sttLanguage) { text ->
                if (text.isNotBlank()) sendText(text)
            }
        }
    }

    fun sendText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || _isSending.value) return

        ttsImpl.stop()
        appendMessage(ChatMessage.Role.USER, clean)
        _isSending.value = true

        viewModelScope.launch {
            val result = clientImpl.send(clean)
            _isSending.value = false
            result.fold(
                onSuccess = { reply ->
                    val answer = reply.answer
                    consecutiveEmptyReplies =
                        if (answer.isBlank()) consecutiveEmptyReplies + 1 else 0
                    // Three empty replies in a row: the server-side conversation
                    // history is probably stuck with hanging tool calls ->
                    // reset the conversation so the chat works again.
                    if (consecutiveEmptyReplies >= 3) {
                        consecutiveEmptyReplies = 0
                        clearChat() // shows the "new conversation" message itself
                    }
                    // Show a fallback for empty turns (e.g. commands without a
                    // verbal answer): the executed commands in readable form
                    // (item label → value) instead of a generic hint.
                    appendMessage(
                        ChatMessage.Role.ASSISTANT,
                        answer.ifBlank {
                            if (reply.toolCalls.isEmpty()) strings.commandSent
                            else strings.commandSentWithCommands(
                                // Markdown list: the chat renders GFM bullets properly
                                reply.toolCalls.joinToString("\n") { "- ${it.describe()}" }
                            )
                        },
                        reply.chartUrl
                    )
                    val s = settings.value
                    if (s.ttsEnabled && answer.isNotBlank()) {
                        // The answer text never contains the chart tag (stripped in
                        // the client) -> TTS speaks only the verbal part.
                        ttsImpl.speak(stripMarkdown(answer), s.sttLanguage)
                    }
                },
                onFailure = { e ->
                    consecutiveEmptyReplies = 0
                    appendMessage(ChatMessage.Role.SYSTEM, "⚠️ ${e.message ?: strings.unknownError}")
                }
            )
        }
    }

    fun saveSettings(new: AppSettings) =
        settingsStore.save(new.copy(conversationId = new.conversationId.ifBlank { settings.value.conversationId }))

    fun clearChat() {
        viewModelScope.launch {
            clientImpl.deleteConversation() // delete the server-side history (openHAB 5)
            settingsStore.save(settings.value.copy(conversationId = UUID.randomUUID().toString()))
            consecutiveEmptyReplies = 0
        }
        _messages.value = listOf(
            ChatMessage(id = nextId++, role = ChatMessage.Role.ASSISTANT, text = strings.newConversation)
        )
    }

    private fun appendMessage(role: ChatMessage.Role, text: String, chartUrl: String? = null) {
        _messages.value = _messages.value + ChatMessage(nextId++, role, text, chartUrl = chartUrl)
    }

    override fun onCleared() {
        speechImpl.release()
        ttsImpl.shutdown()
    }
}
