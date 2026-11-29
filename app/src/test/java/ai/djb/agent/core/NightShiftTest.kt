package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards autonomous night-time self-development.
 *
 * This is the most dangerous thing in the project, and the reason is simple: every other
 * feature acts on the phone, while this one acts on **the code that acts on the phone**.
 * If these rules are wrong, the agent can rewrite itself at 3 a.m. with nobody watching,
 * and the failure is discovered as a broken app in the morning — or worse, as a subtly
 * wrong one that still builds.
 *
 * So every guard is pinned here, and the most important one is the last: APPLY is not a
 * setting, it is earned.
 */
class NightShiftTest {

    private fun state(
        enabled: Boolean = true,
        nowMinutes: Int = 3 * 60,
        screenOff: Boolean = true,
        deviceIdle: Boolean = true,
        idleForMinutes: Int = 30,
        batteryPercent: Int = 80,
        charging: Boolean = true,
        runsRecorded: Int = 0,
        successRate: Double = 0.0,
        sessionMinutesSoFar: Int = 0,
        alreadyRanTonight: Boolean = false,
    ) = NightShift.State(
        enabled, nowMinutes, screenOff, deviceIdle, idleForMinutes, batteryPercent,
        charging, Autonomy.ASK, runsRecorded, successRate, sessionMinutesSoFar, alreadyRanTonight,
    )

    private fun isRun(d: NightShift.Decision) = d is NightShift.Decision.Run

    // --- the switch -------------------------------------------------------------

    @Test
    fun `nothing happens unless the owner turned it on`() {
        val d = NightShift.decide(state(enabled = false))
        assertFalse("starting itself is the one unforgivable case", isRun(d))
        assertTrue((d as NightShift.Decision.Wait).reason.contains("من تلقاء نفسي"))
    }

    @Test
    fun `one shift per night is the rule`() {
        val d = NightShift.decide(state(alreadyRanTonight = true))
        assertFalse(isRun(d))
        assertTrue((d as NightShift.Decision.Wait).reason.contains("الليلة"))
    }

    // --- the night window -------------------------------------------------------

    @Test
    fun `three in the morning is inside the default window`() {
        val d = NightShift.decide(state(nowMinutes = 3 * 60))
        assertTrue("with everything satisfied, 03:00 should run", isRun(d))
    }

    @Test
    fun `noon is outside the default window`() {
        val d = NightShift.decide(state(nowMinutes = 12 * 60))
        assertFalse(isRun(d))
        assertTrue((d as NightShift.Decision.Wait).reason.contains("نافذة"))
    }

    @Test
    fun `a window that crosses midnight works`() {
        val w = NightShift.Window(startHour = 23, endHour = 4)
        assertTrue("23:30 is inside", NightShift.inWindow(23 * 60 + 30, w))
        assertTrue("00:30 is inside", NightShift.inWindow(30, w))
        assertTrue("03:59 is inside", NightShift.inWindow(3 * 60 + 59, w))
        assertFalse("04:00 is the boundary, excluded", NightShift.inWindow(4 * 60, w))
        assertFalse("noon is outside", NightShift.inWindow(12 * 60, w))
    }

    @Test
    fun `a normal window excludes its end hour and includes its start`() {
        val w = NightShift.Window(startHour = 1, endHour = 5)
        assertTrue(NightShift.inWindow(60, w))
        assertFalse(NightShift.inWindow(0, w))
        assertFalse(NightShift.inWindow(5 * 60, w))
    }

    @Test
    fun `minutes are normalised so a day rollover cannot break the window`() {
        val w = NightShift.Window(startHour = 1, endHour = 5)
        assertTrue("1440+180 is still 03:00", NightShift.inWindow(1440 + 180, w))
    }

    // --- idleness: the part the user asked for ---------------------------------

    @Test
    fun `fifteen minutes of disuse is the threshold, and fourteen is not`() {
        assertFalse(
            "the user said fifteen minutes; fourteen is not fifteen",
            isRun(NightShift.decide(state(idleForMinutes = 14, deviceIdle = false))),
        )
        assertTrue(isRun(NightShift.decide(state(idleForMinutes = 15, deviceIdle = false))))
    }

    @Test
    fun `a lit screen blocks the shift even at 3am`() {
        val d = NightShift.decide(state(screenOff = false, idleForMinutes = 60))
        assertFalse("a screen on means someone is looking", isRun(d))
        assertTrue((d as NightShift.Decision.Wait).reason.contains("الشاشة"))
    }

    @Test
    fun `the OS declaring the device idle is accepted on its own`() {
        // isDeviceIdleMode is stricter than our own timer, so it may stand alone.
        val d = NightShift.decide(state(deviceIdle = true, idleForMinutes = 0))
        assertTrue(isRun(d))
    }

    // --- battery and power ------------------------------------------------------

    @Test
    fun `a low battery stops everything`() {
        val d = NightShift.decide(state(batteryPercent = 20))
        assertFalse(isRun(d))
        assertTrue("it must say why, not just refuse", (d as NightShift.Decision.Wait).reason.contains("بطارية"))
    }

    @Test
    fun `the battery floor is inclusive`() {
        assertTrue(isRun(NightShift.decide(state(batteryPercent = NightShift.MIN_BATTERY_PERCENT))))
    }

    @Test
    fun `not charging means no night shift`() {
        val d = NightShift.decide(state(charging = false, batteryPercent = 95))
        assertFalse("draining a full battery all night still leaves it flat by morning", isRun(d))
        assertTrue((d as NightShift.Decision.Wait).reason.contains("الشاحن"))
    }

    // --- time box ---------------------------------------------------------------

    @Test
    fun `the session cap stops the shift`() {
        val d = NightShift.decide(state(sessionMinutesSoFar = NightShift.MAX_SESSION_MINUTES))
        assertFalse(isRun(d))
        assertTrue((d as NightShift.Decision.Wait).reason.contains("دقيقة"))
    }

    @Test
    fun `one minute below the cap still runs`() {
        assertTrue(isRun(NightShift.decide(state(sessionMinutesSoFar = NightShift.MAX_SESSION_MINUTES - 1))))
    }

    // --- the rule that matters most: APPLY is earned ---------------------------

    @Test
    fun `no track record means propose only`() {
        val d = NightShift.decide(state(runsRecorded = 0)) as NightShift.Decision.Run
        assertEquals(NightShift.Mode.PROPOSE, d.mode)
        assertTrue("it must say the mode is limited, not hide it", d.reason.contains("٢٠"))
    }

    @Test
    fun `nineteen perfect runs still only propose`() {
        val d = NightShift.decide(state(runsRecorded = 19, successRate = 1.0)) as NightShift.Decision.Run
        assertEquals(
            "a small sample must not unlock self-modification, exactly as the promotion rule says",
            NightShift.Mode.PROPOSE, d.mode,
        )
    }

    @Test
    fun `twenty runs at eighty percent unlocks apply`() {
        val d = NightShift.decide(state(runsRecorded = 20, successRate = 0.80)) as NightShift.Decision.Run
        assertEquals(NightShift.Mode.APPLY, d.mode)
    }

    @Test
    fun `a strong count with a weak rate still only proposes`() {
        val d = NightShift.decide(state(runsRecorded = 40, successRate = 0.55)) as NightShift.Decision.Run
        assertEquals(
            "volume without reliability is not evidence of readiness",
            NightShift.Mode.PROPOSE, d.mode,
        )
    }

    @Test
    fun `the mode decision never depends on the autonomy setting`() {
        // Autonomy governs how it acts on the *device*; it must never buy the right to
        // rewrite code. Evidence does, and only evidence.
        val base = state(runsRecorded = 2, successRate = 0.5)
        assertEquals(NightShift.Mode.PROPOSE, NightShift.modeFor(base.copy(autonomy = Autonomy.FULL)))
        assertEquals(NightShift.Mode.PROPOSE, NightShift.modeFor(base.copy(autonomy = Autonomy.ASK)))
    }

    // --- consent and limits -----------------------------------------------------

    @Test
    fun `the consent text discloses idle time, session cap and the earned threshold`() {
        val text = NightShift.consent
        assertTrue(text.contains("15"))
        assertTrue(text.contains("${NightShift.MAX_SESSION_MINUTES}"))
        assertTrue("the battery condition must be disclosed", text.contains("${NightShift.MIN_BATTERY_PERCENT}"))
        assertTrue("the earned-apply rule must be disclosed, not discovered", text.contains("٨٠%"))
    }

    @Test
    fun `the limits state that a failed build publishes nothing`() {
        assertTrue(NightShift.limits.any { it.contains("لا يُنشر") })
        assertTrue("protected files must be named", NightShift.limits.any { it.contains("محميّة") })
    }

    @Test
    fun `the shift cannot do device control, and says so`() {
        // Screen tools cannot work with the screen off; promising them would be a lie.
        assertTrue(NightShift.limits.any { it.contains("الشاشة") })
    }
}
