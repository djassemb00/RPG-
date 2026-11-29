package ai.djb.agent.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards continuous background operation — the most dangerous feature in the app.
 *
 * Everything here exists because a foreground service is indistinguishable, from the
 * outside, from spyware: a process that never sleeps, wakes the CPU, and touches the
 * network. The only things that separate the two are the rules below, so they are pinned
 * by tests rather than trusted to care in the UI.
 */
class ForegroundPolicyTest {

    // --- consent ----------------------------------------------------------------

    @Test
    fun `it never starts unless the owner enabled it`() {
        val blocker = ForegroundPolicy.startBlocker(
            enabledByUser = false, hasProvider = true, alreadyRunning = false,
        )
        assertNotNull("starting without consent is the one unacceptable case", blocker)
        assertTrue("the refusal must say it is the agent's own choice not to", blocker!!.contains("من تلقاء نفسي"))
    }

    @Test
    fun `it does not start with no brain configured`() {
        // A service with no provider burns battery to do nothing.
        val blocker = ForegroundPolicy.startBlocker(
            enabledByUser = true, hasProvider = false, alreadyRunning = false,
        )
        assertNotNull(blocker)
        assertTrue(blocker!!.contains("بطارية"))
    }

    @Test
    fun `it starts when consent and a provider both exist`() {
        assertNull(
            ForegroundPolicy.startBlocker(
                enabledByUser = true, hasProvider = true, alreadyRunning = false,
            )
        )
    }

    @Test
    fun `a double start is refused rather than silently starting twice`() {
        val blocker = ForegroundPolicy.startBlocker(
            enabledByUser = true, hasProvider = true, alreadyRunning = true,
        )
        assertNotNull("two services would fight over the same work", blocker)
    }

    // --- time box ---------------------------------------------------------------

    @Test
    fun `a fresh session keeps running`() {
        assertTrue(ForegroundPolicy.shouldKeepRunning(0))
        assertTrue(ForegroundPolicy.shouldKeepRunning(1))
    }

    @Test
    fun `the session ends at the cap, not after it`() {
        assertTrue(ForegroundPolicy.shouldKeepRunning(ForegroundPolicy.MAX_SESSION_MINUTES - 1))
        assertFalse(
            "exactly at the cap must already be stopped",
            ForegroundPolicy.shouldKeepRunning(ForegroundPolicy.MAX_SESSION_MINUTES),
        )
        assertFalse(ForegroundPolicy.shouldKeepRunning(ForegroundPolicy.MAX_SESSION_MINUTES + 60))
    }

    @Test
    fun `the warning fires only near the end`() {
        assertFalse("warning at minute zero would be noise", ForegroundPolicy.shouldWarn(0))
        assertFalse(ForegroundPolicy.shouldWarn(ForegroundPolicy.MAX_SESSION_MINUTES - 10))
        assertTrue(ForegroundPolicy.shouldWarn(ForegroundPolicy.MAX_SESSION_MINUTES - 5))
        assertTrue(ForegroundPolicy.shouldWarn(ForegroundPolicy.MAX_SESSION_MINUTES - 1))
        assertFalse("past the cap there is nothing to warn about", ForegroundPolicy.shouldWarn(ForegroundPolicy.MAX_SESSION_MINUTES))
    }

    // --- the notification is the contract --------------------------------------

    @Test
    fun `the notification says it will stop on its own`() {
        val text = ForegroundPolicy.notificationText(0, 0)
        assertTrue("an unbounded promise is what a user fears", text.contains("يتوقف"))
    }

    @Test
    fun `the notification states the remaining time when it matters`() {
        val text = ForegroundPolicy.notificationText(ForegroundPolicy.MAX_SESSION_MINUTES - 3, 1)
        assertTrue(text.contains("سيتوقف تلقائيًا"))
        assertTrue(text.contains("3"))
    }

    @Test
    fun `the notification reports active work when there is any`() {
        assertTrue(ForegroundPolicy.notificationText(1, 2).contains("مهمة"))
        assertTrue(ForegroundPolicy.notificationText(1, 0).contains("جاهز"))
    }

    @Test
    fun `remaining time is never negative`() {
        // Every minute in the warning window, including the last one, must read sanely.
        for (elapsed in (ForegroundPolicy.MAX_SESSION_MINUTES - 5) until ForegroundPolicy.MAX_SESSION_MINUTES) {
            val text = ForegroundPolicy.notificationText(elapsed, 0)
            assertTrue("a negative remaining time reads as a bug: '$text'", !text.contains("-"))
            val minutes = Regex("\\d+").findAll(text).map { it.value.toInt() }.toList()
            assertTrue("some minute count must appear in '$text'", minutes.isNotEmpty())
            assertTrue(
                "remaining minutes must stay within the session: $minutes in '$text'",
                minutes.all { it in 0..ForegroundPolicy.MAX_SESSION_MINUTES },
            )
        }
    }

    // --- consent text -----------------------------------------------------------

    @Test
    fun `the consent text names the real costs before the switch is flipped`() {
        val text = ForegroundPolicy.consent
        assertTrue("battery is the cost the user pays", text.contains("بطارية"))
        assertTrue("the notification must be disclosed up front", text.contains("إشعار"))
        assertTrue("the time box must be disclosed", text.contains("دقيقة"))
        assertTrue("it must be stoppable", text.contains("إيقافه"))
    }

    @Test
    fun `the stated limits match what the code can actually do`() {
        val limits = ForegroundPolicy.limits
        assertTrue(limits.any { it.contains("١٥") })
        // The HIGH-risk limit is a trust rule, not an implementation detail.
        assertTrue(limits.any { it.contains("HIGH") })
        assertTrue(limits.any { it.contains("قسري") || it.contains("إيقاف") })
    }
}
