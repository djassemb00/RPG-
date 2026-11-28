package ai.djb.agent.core

/**
 * The decisions behind voice, separated from the microphone.
 *
 * Why a separate file: `SpeechRecognizer` and `TextToSpeech` need an Android runtime, so
 * anything written directly against them is untestable — and voice is precisely where
 * untested mistakes are expensive. It touches the microphone, reads replies aloud, and
 * can leak a secret out loud in a room full of people. The rules below are the ones that
 * must never be wrong, so they live in plain Kotlin with no Android imports:
 *
 *  1. **Speaking is a privacy boundary, not a convenience.** A reply that contains a key,
 *     a token or a password must not be read aloud, ever — a screen can be turned away
 *     from, a speaker cannot.
 *  2. **Long text is summarised for the ear, not for the eye.** Reading 2,000 characters
 *     of transcription aloud is worse than useless.
 *  3. **A failed recognition is a normal outcome, not an error.** Silence, a cough, a
 *     noisy room: the agent should offer to retry, not apologise as if it broke.
 */
object VoicePolicy {

    /**
     * Hard cap on how much text is spoken.
     *
     * Speech runs at roughly 150 words a minute; past this the user stops listening,
     * and the app is holding the audio focus for no reason.
     */
    const val MAX_SPOKEN_CHARS = 600

    /** A very short reply is not worth waking the ear for a fragment. */
    const val MIN_SPOKEN_CHARS = 3

    /**
     * Patterns that mean "never say this out loud".
     *
     * Deliberately blunt and slightly over-eager: a false positive makes the agent
     * quieter than it needed to be, a false negative reads a secret aloud.
     */
    private val SECRET_PATTERNS: List<Regex> = listOf(
        Regex("""\b(sk|pk|rk)-[A-Za-z0-9_\-]{8,}"""),                 // OpenAI-style keys
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}"""),                     // GitHub tokens
        Regex("""\bAIza[0-9A-Za-z_\-]{20,}"""),                        // Google API keys
        Regex("""\bxox[baprs]-[A-Za-z0-9\-]{10,}"""),                  // Slack tokens
        Regex("""\bey[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\."""),    // JWTs
        // Arabic terms are matched WITHOUT \b: Java's \b is defined over [A-Za-z0-9_],
        // so a boundary before an Arabic letter never exists and the whole pattern
        // silently fails to match. That is exactly how "كلمة المرور" slipped past.
        Regex("""(?i)\b(bearer|token|api[_\- ]?key|secret|password)\b\s*[:=]?\s*\S{6,}"""),
        // Requires a separator and a Latin/digit value: "المفتاح هو الأساس في هذا التصميم"
        // is ordinary speech, while "كلمة المرور هي abc123" is a leak. Being blunt here
        // would mute the agent during normal conversation, which trains the user to
        // ignore the one warning that matters.
        Regex("""(كلمة المرور|كلمة السر|المفتاح|الرمز)\s*(هي|:|=)\s*[A-Za-z0-9!@#$%^&*_\-]{4,}"""),
    )

    /**
     * Why a reply will not be spoken, or null when it may be.
     *
     * Returns an Arabic explanation rather than a bare boolean, because the user will
     * see this: an agent that goes silent without saying why looks broken.
     */
    fun speakBlocker(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return "لا شيء يُقرأ."
        if (trimmed.length < MIN_SPOKEN_CHARS) return "الردّ أقصر من أن يُقرأ."
        if (containsSecret(trimmed)) {
            return "لم أقرأ الردّ بصوت عالٍ: يحتوي ما يبدو مفتاحًا أو كلمة مرور. اقرأه على الشاشة."
        }
        return null
    }

    /** Whether a reply may be read aloud at all. */
    fun canSpeak(text: String): Boolean = speakBlocker(text) == null

    fun containsSecret(text: String): Boolean = SECRET_PATTERNS.any { it.containsMatchIn(text) }

    /**
     * Prepares text for the ear.
     *
     * Strips the scaffolding that only makes sense on screen — fenced code, JSON braces,
     * URLs, markdown emphasis — then truncates at a sentence boundary when it must
     * truncate at all. Cutting mid-word sounds like a fault; cutting at a full stop
     * sounds like an ending.
     */
    fun forSpeech(text: String): String {
        var out = text
            .replace(Regex("```[\\s\\S]*?```"), " … ")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("https?://\\S+"), " رابط ")
            .replace(Regex("[*_#>]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // A stray brace pile is unlistenable.
        out = out.replace(Regex("[{}\\[\\]]{2,}"), " ").replace(Regex("\\s+"), " ").trim()

        if (out.length <= MAX_SPOKEN_CHARS) return out

        val window = out.take(MAX_SPOKEN_CHARS)
        val lastStop = maxOf(
            window.lastIndexOf('.'),
            window.lastIndexOf('؟'),
            window.lastIndexOf('!'),
            window.lastIndexOf('،'),
            window.lastIndexOf('؛'),
        )
        // Only cut at a boundary when one exists reasonably deep in the window;
        // cutting at character 30 would throw most of the reply away.
        return if (lastStop > MAX_SPOKEN_CHARS / 2) {
            window.take(lastStop + 1).trim() + " …"
        } else {
            window.trim() + " …"
        }
    }

    /**
     * Turns a recogniser error code into something the user can act on.
     *
     * The distinction that matters: "nothing was heard" is normal and deserves a retry,
     * while "the microphone is not permitted" and "no recogniser on this device" are
     * situations where retrying is pointless and saying so saves the user a loop.
     */
    fun describeRecognitionError(code: Int): String = when (code) {
        // SpeechRecognizer.ERROR_NO_MATCH
        7 -> "لم أسمع كلامًا واضحًا. أعد المحاولة، أو اكتب طلبك."
        // SpeechRecognizer.ERROR_SPEECH_TIMEOUT
        6 -> "لم يصل صوت. تحقّق من الميكروفون ثم أعد المحاولة."
        // SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
        9 -> "إذن الميكروفون غير ممنوح. لن أطلبه بنفسي — القرار قرارك من الإعدادات."
        // SpeechRecognizer.ERROR_RECOGNIZER_BUSY
        8 -> "المحرّك مشغول بطلب آخر. انتظر لحظة."
        // SpeechRecognizer.ERROR_NETWORK / ERROR_NETWORK_TIMEOUT
        2, 1 -> "التعرّف يحتاج شبكة ولم تصل. جرّب بعد قليل أو اكتب."
        // SpeechRecognizer.ERROR_CLIENT
        5 -> "أُلغي الاستماع."
        // SpeechRecognizer.ERROR_AUDIO
        3 -> "خلل في الميكروفون."
        4 -> "خلل في خادم التعرّف، وهذا خارج يدي."
        else -> "تعذّر التعرّف على الكلام (رمز $code). يمكنك الكتابة بدلًا منه."
    }

    /** Whether an error is worth an immediate retry without user action. */
    fun isTransientError(code: Int): Boolean = code == 7 || code == 6 || code == 8

    /**
     * How the assistant should behave after speaking.
     *
     * Barge-in is a decision, not a default: listening while the speaker is still
     * talking makes the agent transcribe itself, which produces phantom requests.
     */
    fun shouldListenAfterSpeaking(text: String): Boolean = canSpeak(text) && forSpeech(text).isNotBlank()
}
