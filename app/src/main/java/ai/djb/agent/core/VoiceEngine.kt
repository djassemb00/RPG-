package ai.djb.agent.core

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The Android side of voice: one microphone, one speaker, one thing at a time.
 *
 * Every decision worth testing lives in [VoicePolicy]; this class is the plumbing that
 * cannot be unit-tested without a device, so it is kept as thin and as honest as possible.
 *
 * Two constraints shape it:
 *  - **`SpeechRecognizer` must be created and used on the main thread**, and only one
 *    instance may listen at a time. A second `startListening` throws, so this class holds
 *    an explicit state machine instead of trusting callers.
 *  - **Nothing here grants a permission.** If the microphone is not permitted, this class
 *    reports that plainly and stops. Asking is the UI's job, because granting the
 *    microphone is a privacy decision that belongs to the owner of the phone.
 */
class VoiceEngine(private val context: Context) {

    /** What the microphone is doing, for the UI to render. */
    enum class ListenState { IDLE, REQUESTING, LISTENING, PROCESSING, ERROR }

    sealed class Event {
        /** A finished utterance, ready to be submitted as a task. */
        data class Heard(val text: String) : Event()
        /** Live partial text, for showing progress while the user speaks. */
        data class Partial(val text: String) : Event()
        /** A failure already translated into words the user can act on. */
        data class Failed(val message: String, val transient: Boolean) : Event()
        /** Speech synthesis finished (or was abandoned). */
        data class Spoken(val utteranceId: String) : Event()
    }

    private val _state = MutableStateFlow(ListenState.IDLE)
    val state: StateFlow<ListenState> = _state.asStateFlow()

    private val _available = MutableStateFlow(false)
    /** Whether this device has a recogniser and a TTS engine at all. */
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = AtomicBoolean(false)
    private val listening = AtomicBoolean(false)

    /** Set by the caller so the engine never invents its own listener lifetime. */
    @Volatile
    private var onEvent: ((Event) -> Unit)? = null

    // ---------------------------------------------------------------- availability

    fun hasRecognizer(): Boolean = runCatching {
        SpeechRecognizer.isRecognitionAvailable(context)
    }.getOrDefault(false)

    /**
     * Initialises TTS. Completion is asynchronous by nature: the engine loads its voice
     * data after construction, so `ttsReady` is set from the callback, never assumed.
     */
    fun init(textToSpeech: TextToSpeech? = null) {
        _available.value = hasRecognizer()
        if (tts != null) {
            tts = textToSpeech
            ttsReady.set(true)
            wireTts()
            return
        }
        tts = TextToSpeech(context) { status ->
            ttsReady.set(status == TextToSpeech.SUCCESS)
            if (status == TextToSpeech.SUCCESS) {
                // Arabic first: the user writes and reads Arabic, so the default voice
                // should be Arabic when the device has it.
                runCatching { tts?.setLanguage(Locale("ar")) }
                    .onFailure { runCatching { tts?.setLanguage(Locale.getDefault()) } }
            }
            wireTts()
        }
    }

    private fun wireTts() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                _speaking.value = false
                utteranceId?.let { onEvent?.invoke(Event.Spoken(it)) }
            }

            @Deprecated("Required override; the modern path is onError(String, Int).")
            override fun onError(utteranceId: String?) {
                _speaking.value = false
                utteranceId?.let { onEvent?.invoke(Event.Spoken(it)) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                _speaking.value = false
                utteranceId?.let { onEvent?.invoke(Event.Spoken(it)) }
            }
        })
    }

    fun setEventSink(sink: ((Event) -> Unit)?) {
        onEvent = sink
    }

    // ------------------------------------------------------------------- speaking

    /**
     * Reads a reply aloud, unless [VoicePolicy] refuses.
     *
     * Returns the reason it refused, or null when speech started — so the caller can
     * show the refusal instead of leaving the user wondering why it went quiet.
     */
    fun speak(text: String, utteranceId: String = "reply"): String? {
        val blocker = VoicePolicy.speakBlocker(text)
        if (blocker != null) return blocker
        val engine = tts ?: return "لا يوجد محرّك قراءة صوتية على هذا الجهاز."
        if (!ttsReady.get()) return "محرّك القراءة الصوتية لم يجهز بعد."

        val spoken = VoicePolicy.forSpeech(text)
        if (spoken.isBlank()) return "لا شيء يُقرأ بصوت."

        _speaking.value = true
        val mode = TextToSpeech.QUEUE_FLUSH
        val params = Bundle()
        val result = engine.speak(spoken, mode, params, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            _speaking.value = false
            return "تعذّر تشغيل القراءة الصوتية."
        }
        return null
    }

    /** Stops speech immediately. Used when the user submits a task while it talks. */
    fun stopSpeaking() {
        runCatching { tts?.stop() }
        _speaking.value = false
    }

    // ----------------------------------------------------------------- listening

    /**
     * Starts one recognition pass.
     *
     * Refuses when already listening rather than throwing: `SpeechRecognizer` throws
     * "recognition already in progress", and a crash on a double tap is not acceptable.
     *
     * @return null when listening started, or an Arabic reason why it did not.
     */
    fun startListening(sink: (Event) -> Unit): String? {
        if (!hasRecognizer()) return "هذا الجهاز لا يوفّر التعرّف على الكلام."
        if (!listening.compareAndSet(false, true)) return null

        onEvent = sink
        stopSpeaking() // never listen while the speaker is still going: it hears itself
        _state.value = ListenState.REQUESTING

        val engine = recognizer ?: runCatching {
            SpeechRecognizer.createSpeechRecognizer(context)
        }.getOrNull()

        if (engine == null) {
            listening.set(false)
            _state.value = ListenState.ERROR
            return VoicePolicy.describeRecognitionError(5)
        }
        recognizer = engine

        engine.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _state.value = ListenState.LISTENING
            }

            override fun onBeginningOfSpeech() {
                _state.value = ListenState.LISTENING
            }

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                // Not the end of the attempt: results arrive after this.
                _state.value = ListenState.PROCESSING
            }

            override fun onError(error: Int) {
                listening.set(false)
                _state.value = ListenState.ERROR
                sink(Event.Failed(VoicePolicy.describeRecognitionError(error), VoicePolicy.isTransientError(error)))
            }

            override fun onResults(results: Bundle?) {
                listening.set(false)
                _state.value = ListenState.IDLE
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isBlank()) {
                    // Silence is a normal outcome, not a failure worth an alarm.
                    sink(Event.Failed(VoicePolicy.describeRecognitionError(7), true))
                } else {
                    sink(Event.Heard(text))
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotBlank()) sink(Event.Partial(text))
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar")
            // One clear sentence is a task; an endless dictation is not wanted here.
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }

        return runCatching {
            engine.startListening(intent)
            null
        }.getOrElse {
            listening.set(false)
            _state.value = ListenState.ERROR
            "تعذّر بدء الاستماع: ${it.message ?: it.javaClass.simpleName}"
        }
    }

    /** Abandons the current pass. Safe to call when idle. */
    fun stopListening() {
        if (!listening.getAndSet(false)) return
        runCatching { recognizer?.cancel() }
        _state.value = ListenState.IDLE
    }

    /**
     * Releases both engines.
     *
     * Called from `onCleared`, because a leaked `SpeechRecognizer` keeps the microphone
     * open — which the user would reasonably read as spyware.
     */
    fun release() {
        listening.set(false)
        runCatching { recognizer?.destroy() }
        recognizer = null
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady.set(false)
        _speaking.value = false
        _state.value = ListenState.IDLE
    }
}
