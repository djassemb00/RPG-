package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the agent's honesty about itself.
 *
 * This is the user's rule written as arithmetic: **never claim a capability is live when
 * only a path to it exists.** Before this file, nothing checked that claim — the agent
 * could say "I can control your phone" with Accessibility off and nothing contradicted it
 * until the task failed.
 *
 * Two failure directions matter equally, and both are tested:
 *  - **Overclaiming** promises something that will fail, and burns the user's trust.
 *  - **Underclaiming** says "I can't" when a second route exists (ADB), which is its own
 *    kind of lie and hides real capability.
 */
class CapabilityAuditTest {

    private fun facts(
        providerConfigured: Boolean = true,
        providerEnabled: Boolean = true,
        providerFailing: Boolean = false,
        accessibilityOn: Boolean = true,
        shellAvailable: Boolean = true,
        adbPaired: Boolean = false,
        githubConfigured: Boolean = true,
        workflowRegistered: Boolean = true,
        hasRecognizer: Boolean = true,
        microphoneGranted: Boolean = true,
        speakEnabled: Boolean = true,
        backgroundEnabled: Boolean = false,
        backgroundRunning: Boolean = false,
        nightShiftEnabled: Boolean = false,
        nightShiftMode: NightShift.Mode? = null,
        pupilEnabled: Boolean = true,
        pupilPhase: Mentorship.Phase = Mentorship.Phase.STUDENT,
        pupilLessons: Int = 0,
        localModelChosen: Boolean = false,
        localModelVerified: Boolean = false,
        localEngineInstalled: Boolean = false,
    ) = CapabilityAudit.Facts(
        providerConfigured, providerEnabled, providerFailing, accessibilityOn,
        shellAvailable, adbPaired, githubConfigured, workflowRegistered,
        hasRecognizer, microphoneGranted, speakEnabled,
        backgroundEnabled, backgroundRunning, nightShiftEnabled, nightShiftMode,
        pupilEnabled, pupilPhase, pupilLessons,
        localModelChosen, localModelVerified, localEngineInstalled,
    )

    private fun statusOf(f: CapabilityAudit.Facts, name: CapabilityAudit.Name) =
        CapabilityAudit.audit(f).first { it.name == name }.status

    @Test
    fun `the audit covers every capability that exists`() {
        val names = CapabilityAudit.audit(facts()).map { it.name }
        assertEquals(CapabilityAudit.Name.values().toList(), names)
    }

    @Test
    fun `a fully configured device reports everything live`() {
        // Background must be explicitly running: it is never assumed, by design.
        val list = CapabilityAudit.audit(
            facts(
                backgroundEnabled = true, backgroundRunning = true,
                // Even then the night shift is only ever PARTIAL: a build must be installed.
                nightShiftEnabled = true, nightShiftMode = NightShift.Mode.APPLY,
                // The local model needs weights nobody has trained yet, so a phone with
                // every *setting* configured is still blocked on it. That is the correct
                // reading, not a gap in the test: this capability is not a switch.
                localModelChosen = true, localModelVerified = true, localEngineInstalled = true,
            )
        )
        val blocked = list.filter { it.status == CapabilityAudit.Status.BLOCKED }
        assertTrue("nothing should be blocked, got $blocked", blocked.isEmpty())
        // The night shift is never LIVE by design: it changes code that must then be installed.
        assertFalse(
            "self-modification must never read as fully live",
            list.any { it.name == CapabilityAudit.Name.NIGHT_SHIFT && it.status == CapabilityAudit.Status.LIVE },
        )
    }

    // --- brain ------------------------------------------------------------------

    @Test
    fun `no key means the brain is blocked, not merely slow`() {
        val f = facts(providerConfigured = false)
        assertEquals(CapabilityAudit.Status.BLOCKED, statusOf(f, CapabilityAudit.Name.BRAIN))
        val message = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.BRAIN }.missing
        assertTrue("must say what to do", message.contains("مفتاح"))
    }

    @Test
    fun `all providers disabled is blocked even though a key exists`() {
        // A configured-looking agent that can never answer is the worst kind of broken.
        val f = facts(providerEnabled = false)
        assertEquals(CapabilityAudit.Status.BLOCKED, statusOf(f, CapabilityAudit.Name.BRAIN))
    }

    @Test
    fun `a failing provider downgrades to partial rather than blocked`() {
        // The key is there; the evidence only supports "it failed last time".
        val f = facts(providerFailing = true)
        assertEquals(CapabilityAudit.Status.PARTIAL, statusOf(f, CapabilityAudit.Name.BRAIN))
    }

    @Test
    fun `a provider failure is attributed to the provider, not the agent`() {
        val cap = CapabilityAudit.audit(facts(providerFailing = true))
            .first { it.name == CapabilityAudit.Name.BRAIN }
        assertTrue("blaming the agent misdirects the fix", cap.missing.contains("لا الوكيل"))
    }

    // --- screen -----------------------------------------------------------------

    @Test
    fun `accessibility on means the screen is live`() {
        assertEquals(CapabilityAudit.Status.LIVE, statusOf(facts(), CapabilityAudit.Name.SCREEN))
    }

    @Test
    fun `adb alone is partial, never blocked`() {
        // Claiming "blocked" while a paired device can act would hide real capability.
        val f = facts(accessibilityOn = false, adbPaired = true)
        assertEquals(CapabilityAudit.Status.PARTIAL, statusOf(f, CapabilityAudit.Name.SCREEN))
    }

    @Test
    fun `no accessibility and no adb is blocked with both routes named`() {
        val f = facts(accessibilityOn = false, adbPaired = false)
        assertEquals(CapabilityAudit.Status.BLOCKED, statusOf(f, CapabilityAudit.Name.SCREEN))
        val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.SCREEN }
        assertTrue(cap.missing.contains("Accessibility"))
        assertTrue("the second route must be offered too", cap.missing.contains("ADB"))
    }

    // --- shell ------------------------------------------------------------------

    @Test
    fun `shell is never reported live, only partial`() {
        // A tool exists inside the app sandbox; it is not root and must never read so.
        val f = facts(shellAvailable = true)
        assertEquals(CapabilityAudit.Status.PARTIAL, statusOf(f, CapabilityAudit.Name.SHELL))
        val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.SHELL }
        assertTrue("the limit must be stated", cap.missing.contains("root"))
    }

    @Test
    fun `no shell binary is blocked`() {
        assertEquals(
            CapabilityAudit.Status.BLOCKED,
            statusOf(facts(shellAvailable = false), CapabilityAudit.Name.SHELL),
        )
    }

    // --- self-build: the rule this whole file exists for ------------------------

    @Test
    fun `self-build without a registered workflow is blocked, and says why`() {
        val f = facts(workflowRegistered = false)
        assertEquals(CapabilityAudit.Status.BLOCKED, statusOf(f, CapabilityAudit.Name.SELF_BUILD))
        val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.SELF_BUILD }
        assertTrue("the repository fact must be stated", cap.missing.contains("الفرع الافتراضي"))
    }

    @Test
    fun `self-build is only ever partial, never live`() {
        // Even with everything wired, the capability is not in this installed APK.
        val f = facts(githubConfigured = true, workflowRegistered = true)
        assertEquals(CapabilityAudit.Status.PARTIAL, statusOf(f, CapabilityAudit.Name.SELF_BUILD))
        val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.SELF_BUILD }
        assertTrue("it must state that a new build must be installed", cap.missing.contains("تثبيت"))
    }

    @Test
    fun `the honesty note appears exactly when a build is possible`() {
        assertNull(
            "nothing to warn about when no build can happen",
            CapabilityAudit.honestyNote(facts(githubConfigured = false)),
        )
        val note = CapabilityAudit.honestyNote(facts())
        assertTrue(note != null && note.contains("بعد تثبيت"))
    }

    // --- voice ------------------------------------------------------------------

    @Test
    fun `voice with a denied microphone is blocked and names it as the user's choice`() {
        val f = facts(microphoneGranted = false)
        assertEquals(CapabilityAudit.Status.BLOCKED, statusOf(f, CapabilityAudit.Name.VOICE))
        val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.VOICE }
        assertTrue("the agent must not act as if it could grant this", cap.missing.contains("قرارك"))
    }

    @Test
    fun `no recogniser on the device is blocked and points at typing`() {
        val cap = CapabilityAudit.audit(facts(hasRecognizer = false))
            .first { it.name == CapabilityAudit.Name.VOICE }
        assertEquals(CapabilityAudit.Status.BLOCKED, cap.status)
        assertTrue(cap.missing.contains("الكتابة"))
    }

    @Test
    fun `listening without speaking is live, and says which half works`() {
        val cap = CapabilityAudit.audit(facts(speakEnabled = false))
            .first { it.name == CapabilityAudit.Name.VOICE }
        assertEquals(CapabilityAudit.Status.LIVE, cap.status)
        assertTrue(cap.works.contains("مطفأة"))
    }

    // --- the report -------------------------------------------------------------

    @Test
    fun `the report counts what is ready and names what is blocked`() {
        val f = facts(providerConfigured = false, accessibilityOn = false, adbPaired = false)
        val report = CapabilityAudit.report(f)
        assertTrue(report.contains("جاهز الآن"))
        assertTrue(report.contains("محجوب"))
        assertTrue(report.contains(CapabilityAudit.Name.BRAIN.label))
    }

    @Test
    fun `a healthy device still reports the night shift as blocked until enabled`() {
        // Deliberate: the night shift is off by default, so a fully configured phone is
        // still not "nothing blocked". Saying otherwise would hide the one capability the
        // owner must consciously switch on.
        val report = CapabilityAudit.report(facts())
        assertTrue(report.contains("محجوب"))
        assertTrue(report.contains(CapabilityAudit.Name.NIGHT_SHIFT.label))
    }

    @Test
    fun `a report says nothing is blocked only when the night shift is on too`() {
        val report = CapabilityAudit.report(
            facts(
                backgroundEnabled = true, backgroundRunning = true,
                nightShiftEnabled = true, nightShiftMode = NightShift.Mode.PROPOSE,
                pupilLessons = 12, pupilPhase = Mentorship.Phase.INDEPENDENT,
                localModelChosen = true, localModelVerified = true, localEngineInstalled = true,
            )
        )
        assertTrue("with every capability enabled, nothing should be blocked: $report",
            report.contains("لا شيء محجوب"))
    }

    @Test
    fun `every blocked capability names a next step, never just a refusal`() {
        // A bare "no" teaches the user nothing and invites the same question again.
        val everythingOff = facts(
            providerConfigured = false, accessibilityOn = false, shellAvailable = false,
            githubConfigured = false, hasRecognizer = false,
        )
        val blocked = CapabilityAudit.audit(everythingOff)
            .filter { it.status == CapabilityAudit.Status.BLOCKED }
        assertTrue("this scenario should block several capabilities", blocked.size >= 4)
        blocked.forEach {
            assertTrue("'${it.name.label}' must explain the missing step", it.missing.isNotBlank())
        }
    }

    @Test
    fun `mentorship is blocked when the pupil is switched off`() {
        val f = facts(pupilEnabled = false, pupilLessons = 50, pupilPhase = Mentorship.Phase.MATURE)
        val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.MENTORSHIP }
        assertEquals(CapabilityAudit.Status.BLOCKED, cap.status)
        assertTrue("a blocked pupil must not claim it learns", cap.works.isBlank())
    }

    @Test
    fun `a full memory alone never reads as independence`() {
        // The whole point of the ladder: stored volume is not evidence. Four hundred
        // lessons and a student phase still means the teacher answers.
        val f = facts(pupilLessons = 400, pupilPhase = Mentorship.Phase.STUDENT)
        val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.MENTORSHIP }
        assertEquals(CapabilityAudit.Status.PARTIAL, cap.status)
        assertTrue("must say what still stands in the way", cap.missing.isNotBlank())
    }

    @Test
    fun `mentorship is live only once a phase was actually reached`() {
        listOf(Mentorship.Phase.INDEPENDENT, Mentorship.Phase.MATURE).forEach { phase ->
            val f = facts(pupilLessons = 30, pupilPhase = phase)
            val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.MENTORSHIP }
            assertEquals("at $phase the pupil answers alone", CapabilityAudit.Status.LIVE, cap.status)
        }
        listOf(Mentorship.Phase.STUDENT, Mentorship.Phase.APPRENTICE).forEach { phase ->
            val f = facts(pupilLessons = 30, pupilPhase = phase)
            val cap = CapabilityAudit.audit(f).first { it.name == CapabilityAudit.Name.MENTORSHIP }
            assertEquals("at $phase the pupil is still learning", CapabilityAudit.Status.PARTIAL, cap.status)
        }
    }

    @Test
    fun `a trained model with no engine reads as partial, never live`() {
        // The most misleading state: weights present, verified, and nothing to run them.
        // Saying "live" here would claim an answer the phone cannot produce.
        val cap = CapabilityAudit.audit(
            facts(localModelChosen = true, localModelVerified = true, localEngineInstalled = false)
        ).first { it.name == CapabilityAudit.Name.LOCAL_MODEL }
        assertEquals(CapabilityAudit.Status.PARTIAL, cap.status)
        assertTrue("must name the missing engine", cap.missing.contains("محرّك"))
    }

    @Test
    fun `an engine without verified weights is blocked`() {
        // Downloads fail, hashes mismatch, and a file that is not the one asked for must
        // never be reported as a working capability.
        val cap = CapabilityAudit.audit(
            facts(localModelChosen = true, localModelVerified = false, localEngineInstalled = true)
        ).first { it.name == CapabilityAudit.Name.LOCAL_MODEL }
        assertEquals(CapabilityAudit.Status.BLOCKED, cap.status)
        assertTrue(cap.works.isBlank())
        assertTrue("the fix is a checksum, so it must be named", cap.missing.contains("SHA-256"))
    }

    @Test
    fun `the local model is live only when all three things are true`() {
        val cap = CapabilityAudit.audit(
            facts(localModelChosen = true, localModelVerified = true, localEngineInstalled = true)
        ).first { it.name == CapabilityAudit.Name.LOCAL_MODEL }
        assertEquals(CapabilityAudit.Status.LIVE, cap.status)
    }

    @Test
    fun `no chosen model says where training actually happens`() {
        val cap = CapabilityAudit.audit(facts()).first { it.name == CapabilityAudit.Name.LOCAL_MODEL }
        assertEquals(CapabilityAudit.Status.BLOCKED, cap.status)
        assertTrue("must not imply the phone trains", cap.missing.contains("GPU"))
    }

    @Test
    fun `a blocked capability never claims anything works`() {
        val everythingOff = facts(
            providerConfigured = false, accessibilityOn = false, adbPaired = false,
            shellAvailable = false, githubConfigured = false, hasRecognizer = false,
        )
        CapabilityAudit.audit(everythingOff)
            .filter { it.status == CapabilityAudit.Status.BLOCKED }
            .forEach { assertFalse("${it.name} claims '$it.works' while blocked", it.works.isNotBlank()) }
    }
}
