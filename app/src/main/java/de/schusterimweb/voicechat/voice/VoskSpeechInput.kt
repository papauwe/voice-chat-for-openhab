package de.schusterimweb.voicechat.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import de.schusterimweb.voicechat.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Offline speech recognition with Vosk (press-to-talk, on-device).
 *
 * Works on devices without a speech service (e.g. Amazon FireOS tablets).
 * The first use downloads the small Vosk model for the configured language
 * automatically (~40-50 MB, once); afterwards recognition runs fully offline.
 *
 * Performance notes (why this looks more complicated than it needs to be):
 *  - Model() blocks for several seconds on slower hardware (FireOS: ~4 s).
 *    It is therefore loaded on a BACKGROUND thread, never on the caller
 *    (main) thread, and kept warm across sessions ([warmModel]).
 *  - While the model loads, a capture thread keeps draining the microphone
 *    into a buffer - nothing the user says right after tapping the mic is
 *    lost, even on a cold start.
 *
 * Flow (same semantics as SpeechInput):
 *  - start() begins recognition (with automatic model download if needed)
 *  - partial results land in [partial]
 *  - on stop() the final result is delivered via [onResult]
 *  - errors land in [error]; download progress lands in [status]
 */
class VoskSpeechInput(
    context: Context,
    private val modelStore: VoskModelStore = VoskModelStore(context),
) : SpeechEngine {

    private val appContext = context.applicationContext

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _partial = MutableStateFlow("")
    override val partial: StateFlow<String> = _partial.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    override val status: StateFlow<String?> = _status.asStateFlow()

    private var onResult: ((String) -> Unit)? = null
    private var recognitionThread: Thread? = null

    @Volatile
    private var stopRequested = false

    /** Session token: threads abort as soon as it no longer matches. */
    private val currentSession = AtomicReference<String?>(null)

    /** Language of the last start() - used by [prepare]. */
    @Volatile
    private var lastLanguage: String? = null

    /** Warm model cache: keyed by model directory. NOT closed per session -
     *  reloading the Kaldi model costs several seconds on slower devices. */
    @Volatile
    private var warmModel: Pair<String, Model>? = null

    private var released = false

    @SuppressLint("MissingPermission") // RECORD_AUDIO is requested by the UI before start()
    override fun start(language: String, onResult: (String) -> Unit) {
        stop()
        _error.value = null
        _partial.value = ""
        _status.value = null
        this.onResult = onResult
        lastLanguage = language

        if (released) {
            _error.value = appContext.getString(R.string.speech_error_client)
            return
        }

        val modelName = VoskModels.smallModelFor(language)
        if (modelName == null) {
            _error.value = appContext.getString(R.string.vosk_no_model_for_language, language)
            return
        }

        val token = newSession()

        if (modelStore.installedDir(modelName) == null) {
            // First use: download the model in the background, then start recognition.
            _status.value = appContext.getString(R.string.vosk_downloading_started)
            Thread({
                try {
                    modelStore.download(modelName) { downloaded, total ->
                        if (total > 0) {
                            val percent = (downloaded * 100 / total).toInt()
                            _status.value = appContext.getString(R.string.vosk_downloading_progress, percent)
                        }
                    }
                    _status.value = null
                    runRecognition(modelName, token)
                } catch (e: IOException) {
                    Log.w(TAG, "Model download failed", e)
                    _status.value = null
                    _error.value = appContext.getString(R.string.vosk_download_failed, e.message ?: "")
                }
            }, "vosk-download").start()
            return
        }

        runRecognition(modelName, token)
    }

    /** Fresh session token; invalidates all threads of the previous session. */
    private fun newSession(): String {
        stopRequested = false
        val token = UUID.randomUUID().toString()
        currentSession.set(token)
        return token
    }

    private fun isCurrent(token: String) = currentSession.get() == token

    /**
     * Loads the model and starts the audio loop on a background thread.
     * The microphone is captured from the first millisecond: while the model
     * loads (several seconds on slower devices), a capture thread buffers the
     * audio and it is fed to the recognizer afterwards - no lost words.
     */
    private fun runRecognition(modelName: String, token: String) {
        val modelDir: File = modelStore.installedDir(modelName) ?: run {
            if (isCurrent(token)) {
                _error.value = appContext.getString(R.string.vosk_download_failed, "")
            }
            return
        }
        val thread = Thread({
            var recognizer: Recognizer? = null
            val pending = ConcurrentLinkedQueue<ShortArray>()
            val modelReady = AtomicBoolean(false)
            val rec = createAudioRecord() ?: run {
                if (isCurrent(token)) {
                    _error.value = appContext.getString(R.string.speech_error_audio)
                }
                return@Thread
            }
            val capture = Thread({
                val buf = ShortArray(BUFFER_SIZE)
                while (isCurrent(token) && !modelReady.get()) {
                    val n = rec.read(buf, 0, BUFFER_SIZE)
                    if (n > 0) {
                        pending.add(buf.copyOf(n))
                        // Cap the buffer (~30 s audio); on overflow drop the oldest.
                        while (pending.size > MAX_PENDING_CHUNKS) pending.poll()
                    }
                }
            }, "vosk-capture")
            try {
                rec.startRecording()
                _isListening.value = true
                capture.start()
                // Background model load (warm-cached - see [warmModel]).
                val model = obtainModel(modelDir)
                recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
                modelReady.set(true)
                capture.join()
                // Feed the audio captured during the model load.
                var lastFinal = ""
                var chunk = pending.poll()
                while (chunk != null) {
                    if (recognizer.acceptWaveForm(chunk, chunk.size)) {
                        val text = resultText(recognizer.result)
                        if (text.isNotBlank()) lastFinal = text
                    } else {
                        val partial = resultText(recognizer.partialResult)
                        if (partial.isNotBlank()) _partial.value = partial
                    }
                    chunk = pending.poll()
                }
                // Live loop: press-to-talk until stop() or a new session.
                val buffer = ShortArray(BUFFER_SIZE)
                while (isCurrent(token) && !stopRequested) {
                    val n = rec.read(buffer, 0, BUFFER_SIZE)
                    if (n <= 0) continue
                    if (recognizer.acceptWaveForm(buffer, n)) {
                        val text = resultText(recognizer.result)
                        if (text.isNotBlank()) lastFinal = text
                    } else {
                        val partial = resultText(recognizer.partialResult)
                        if (partial.isNotBlank()) _partial.value = partial
                    }
                }
                // Press-to-talk: flush the remaining audio and deliver the final result.
                val finalText = resultText(recognizer.finalResult).ifBlank { lastFinal }
                _partial.value = ""
                if (finalText.isNotBlank()) onResult?.invoke(finalText)
                else if (isCurrent(token)) {
                    _error.value = appContext.getString(R.string.speech_no_match)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Vosk recognition failed", e)
                if (isCurrent(token)) {
                    _error.value = appContext.getString(R.string.speech_error_client)
                }
            } finally {
                modelReady.set(true) // capture thread must always terminate
                try {
                    capture.join(500)
                } catch (_: InterruptedException) {
                }
                try {
                    rec.let { if (it.state == AudioRecord.STATE_INITIALIZED) it.stop() }
                } catch (_: IllegalStateException) {
                }
                rec.release()
                recognizer?.closeQuietly()
                // warmModel is intentionally NOT closed - kept across sessions.
                if (isCurrent(token)) _isListening.value = false
            }
        }, "vosk-recognition")
        recognitionThread = thread
        thread.start()
    }

    /** Returns the warm model for [dir], loading it once if needed. */
    private fun obtainModel(dir: File): Model = synchronized(this) {
        warmModel?.takeIf { it.first == dir.absolutePath }?.second?.let { return it }
        val model = Model(dir.absolutePath)
        warmModel?.second?.close() // language switched: release the old model
        warmModel = dir.absolutePath to model
        model
    }

    /**
     * Preloads the model for the last used language (default de-DE) in the
     * background - only if it is already installed (no download on app start).
     * Called once at app start so the first mic tap starts instantly.
     */
    override fun prepare() {
        val language = lastLanguage ?: "de-DE"
        val modelName = VoskModels.smallModelFor(language) ?: return
        val dir = modelStore.installedDir(modelName) ?: return
        if (warmModel?.first == dir.absolutePath) return
        Thread({
            runCatching { obtainModel(dir) }
                .onFailure { Log.w(TAG, "Vosk preload failed", it) }
        }, "vosk-preload").start()
    }

    override fun stop() {
        stopRequested = true
        currentSession.set(null)
        _isListening.value = false
        // Do not join here: stop() may be called from the main thread while the
        // recognition thread is flushing the final result.
        recognitionThread = null
    }

    override fun release() {
        stop()
        released = true
    }

    private fun createAudioRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
        val audio = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, BUFFER_SIZE * 2)
        )
        if (audio.state != AudioRecord.STATE_INITIALIZED) {
            audio.release()
            return null
        }
        return audio
    }

    private fun resultText(json: String?): String = runCatching {
        JSONObject(json.orEmpty()).optString("text", "")
    }.getOrDefault("")

    private fun Recognizer.closeQuietly() {
        try {
            close()
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16000
        const val BUFFER_SIZE = 4096

        /** Capture buffer cap: ~30 s of audio (256 ms per chunk). */
        const val MAX_PENDING_CHUNKS = 120
        const val TAG = "VoskSpeechInput"
    }
}
