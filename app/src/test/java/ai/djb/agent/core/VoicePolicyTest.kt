package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards voice.
 *
 * The stakes are unusual for a unit test: these rules decide what a speaker says out
 * loud in a room the app cannot see. A screen can be turned away from; a voice cannot
 * be un-said. So the secret rule is tested hardest, and every failure message is tested
 * for being actionable rather than for matching a string.
 */
class VoicePolicyTest {

    // --- the privacy boundary ----------------------------------------------------

    @Test
    fun `an openai-style key is never spoken`() {
        val reply = "تم الحفظ. مفتاحك هو sk-proj-abcd1234efgh5678ijkl"
        assertTrue(VoicePolicy.containsSecret(reply))
        assertFalse(VoicePolicy.canSpeak(reply))
        val blocker = VoicePolicy.speakBlocker(reply)
        assertNotNull(blocker)
        assertTrue("the reason must say why, not just refuse", blocker!!.contains("بصوت"))
        assertTrue("it must direct the user to the screen", blocker.contains("الشاشة"))
    }

    @Test
    fun `a github token is never spoken`() {
        assertTrue(VoicePolicy.containsSecret("token: ghp_1234567890abcdefghijABCDEFGHIJ"))
    }

    @Test
    fun `a bearer header is never spoken`() {
        assertTrue(VoicePolicy.containsSecret("أرسلت الطلب مع Authorization: Bearer abcdef123456"))
    }

    @Test
    fun `an arabic password mention is never spoken`() {
        // The Arabic pattern must not rely on \b: Java defines it over [A-Za-z0-9_], so a
        // boundary before an Arabic letter never exists and the guard silently fails.
        assertTrue(VoicePolicy.containsSecret("كلمة المرور هي abc123"))
        assertTrue(VoicePolicy.containsSecret("الرمز: x9y8z7"))
    }

    @Test
    fun `ordinary arabic speech about a key is not muted`() {
        // "المفتاح هو الأساس" is normal conversation. Over-eager matching trains the user
        // to ignore the warning that actually matters.
        assertFalse(VoicePolicy.containsSecret("المفتاح هو الأساس في هذا التصميم المعماري"))
        assertTrue(VoicePolicy.canSpeak("المفتاح هو الأساس في هذا التصميم المعماري"))
    }

    @Test
    fun `a jwt is never spoken`() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NSJ9.abcdefghij"
        assertTrue(VoicePolicy.containsSecret(jwt))
    }

    @Test
    fun `an ordinary arabic reply is spoken`() {
        val reply = "أنهيت المهمة: أرسلت الرسالة إلى أحمد، وكل شيء على ما يرام."
        assertTrue(VoicePolicy.canSpeak(reply))
        assertNull(VoicePolicy.speakBlocker(reply))
    }

    @Test
    fun `the word token alone is not treated as a secret`() {
        // Over-eager matching would make the agent mute during ordinary technical talk.
        assertFalse(VoicePolicy.containsSecret("عدد التوكنات في هذه الخطوة ٣٦٥٠، وهو أقل من قبل."))
    }

    @Test
    fun `an empty reply is not spoken`() {
        assertFalse(VoicePolicy.canSpeak("   "))
        assertNotNull(VoicePolicy.speakBlocker(""))
    }

    // --- preparing text for the ear ---------------------------------------------

    @Test
    fun `code fences are dropped rather than read aloud`() {
        val text = "عدّلت الملف:\n```kotlin\nfun main() { println(\"hi\") }\n```\nثم بنيت المشروع."
        val spoken = VoicePolicy.forSpeech(text)
        assertFalse("code must not be read symbol by symbol", spoken.contains("println"))
        assertTrue("the surrounding meaning survives", spoken.contains("عدّلت الملف"))
    }

    @Test
    fun `urls are replaced by a word, not spelled out`() {
        val spoken = VoicePolicy.forSpeech("الرابط هو https://example.com/a/b?c=d وهذا كل شيء")
        assertFalse(spoken.contains("https://"))
        assertTrue(spoken.contains("رابط"))
    }

    @Test
    fun `long text is cut at a sentence boundary`() {
        val sentence = "هذه جملة كاملة تنتهي بنقطة. "
        val long = sentence.repeat(60)
        val spoken = VoicePolicy.forSpeech(long)
        assertTrue("must respect the cap", spoken.length <= VoicePolicy.MAX_SPOKEN_CHARS + 10)
        assertTrue("a cut must be announced with an ellipsis", spoken.trimEnd().endsWith("…"))
        assertTrue(
            "cutting mid-sentence sounds like a fault; the text should end at punctuation",
            spoken.trimEnd().removeSuffix("…").trimEnd().endsWith("."),
        )
    }

    @Test
    fun `short text passes through unchanged apart from whitespace`() {
        assertEquals("مرحبا بك", VoicePolicy.forSpeech("  مرحبا   بك  "))
    }

    @Test
    fun `markdown emphasis does not become noise`() {
        val spoken = VoicePolicy.forSpeech("**مهم** و _أيضًا_ #عنوان")
        assertFalse(spoken.contains("*"))
        assertFalse(spoken.contains("#"))
    }

    // --- failure messages --------------------------------------------------------

    @Test
    fun `silence is treated as a retry, not a breakage`() {
        // ERROR_NO_MATCH is what happens when the user coughs.
        val msg = VoicePolicy.describeRecognitionError(7)
        assertTrue("it must offer a retry", msg.contains("أعد المحاولة") || msg.contains("اكتب"))
        assertTrue("silence is transient", VoicePolicy.isTransientError(7))
    }

    @Test
    fun `a missing microphone permission is reported as the user's decision`() {
        val msg = VoicePolicy.describeRecognitionError(9)
        assertTrue("the agent must not pretend it can fix this itself", msg.contains("قرارك"))
    }

    @Test
    fun `a permission error is not retried automatically`() {
        // Retrying would loop against a wall the agent cannot climb.
        assertFalse(VoicePolicy.isTransientError(9))
        assertFalse(VoicePolicy.isTransientError(2))
    }

    @Test
    fun `every error code produces a distinct, actionable sentence`() {
        val seen = HashSet<String>()
        for (code in 1..12) {
            val msg = VoicePolicy.describeRecognitionError(code)
            assertTrue("code $code gave an empty message", msg.isNotBlank())
            assertTrue("code $code must mention a next step or a cause",
                msg.contains("اكتب") || msg.contains("أعد") || msg.contains("انتظر") ||
                    msg.contains("جرّب") || msg.contains("قرارك") || msg.contains("خارج") ||
                    msg.contains("أُلغي") || msg.contains("خلل") || msg.contains("رمز"))
            seen += msg
        }
        assertTrue("messages must not all collapse into one", seen.size >= 8)
    }

    // --- sequencing ---------------------------------------------------------------

    @Test
    fun `the agent does not listen for a reply it refused to speak`() {
        // A secret-containing reply is silent, so nothing follows it.
        assertFalse(VoicePolicy.shouldListenAfterSpeaking("المفتاح sk-abcdefgh12345678"))
    }

    @Test
    fun `an ordinary spoken reply allows a follow-up`() {
        assertTrue(VoicePolicy.shouldListenAfterSpeaking("تم. هل تريد شيئًا آخر؟"))
    }
}
