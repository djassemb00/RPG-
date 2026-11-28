package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the agent's own scoreboard.
 *
 * The stakes here are the user's autonomy rule: "a promotion needs 20 runs at ≥80%".
 * Before this existed, nothing counted a run, so the rule was decorative. A bug in
 * this file does not crash anything — it quietly grants autonomy that wasn't earned,
 * which is the failure the whole rule was written to prevent.
 */
class RunMetricsTest {

    private fun run(
        outcome: RunMetrics.Outcome = RunMetrics.Outcome.ANSWERED,
        steps: Int = 4,
        toolCalls: Int = 3,
        toolErrors: Int = 0,
        denials: Int = 0,
        tokensIn: Int = 1000,
        tokensOut: Int = 200,
        durationMs: Long = 5000,
        at: Long = 0,
    ) = RunMetrics.RunRecord(
        at, outcome, steps, toolCalls, toolErrors, denials, tokensIn, tokensOut, durationMs,
    )

    // --- summary arithmetic -------------------------------------------------------

    @Test
    fun `an empty history reports no rates rather than zero`() {
        val s = RunMetrics.summarize(emptyList())
        assertEquals(0, s.runs)
        // null means "no evidence", 0.0 would mean "measured and failed" — different facts.
        assertNull(s.successRate)
        assertNull(s.averageSteps)
        assertNull(s.toolFailureRate)
    }

    @Test
    fun `success rate counts only answered runs`() {
        val records = listOf(
            run(RunMetrics.Outcome.ANSWERED),
            run(RunMetrics.Outcome.ANSWERED),
            run(RunMetrics.Outcome.STEP_CEILING),
            run(RunMetrics.Outcome.PROVIDER_ERROR),
        )
        val s = RunMetrics.summarize(records)
        assertEquals(4, s.runs)
        assertEquals(2, s.answered)
        assertEquals(0.5, s.successRate!!, 0.0001)
    }

    @Test
    fun `tool failure rate uses tool calls not run count`() {
        val records = listOf(
            run(toolCalls = 10, toolErrors = 5),
            run(toolCalls = 10, toolErrors = 0),
        )
        assertEquals(0.25, RunMetrics.summarize(records).toolFailureRate!!, 0.0001)
    }

    @Test
    fun `a run with no tool calls does not produce a divide by zero`() {
        val s = RunMetrics.summarize(listOf(run(toolCalls = 0, toolErrors = 0)))
        assertNull(s.toolFailureRate)
        assertNull(s.denialRate)
    }

    @Test
    fun `averages sum correctly`() {
        val records = listOf(run(steps = 2), run(steps = 8), run(steps = 5))
        assertEquals(5.0, RunMetrics.summarize(records).averageSteps!!, 0.0001)
    }

    // --- promotion: the rule that was previously unenforceable -------------------

    @Test
    fun `promotion is refused on an empty history`() {
        val p = RunMetrics.promotionReadiness(emptyList())
        assertFalse(p.eligible)
        assertTrue(p.reason.contains("تشغيلات"))
    }

    @Test
    fun `nineteen perfect runs are still not enough`() {
        val records = List(19) { run(RunMetrics.Outcome.ANSWERED) }
        val p = RunMetrics.promotionReadiness(records)
        assertFalse("small samples prove nothing, even at 100%", p.eligible)
        assertTrue(p.reason.contains("19"))
    }

    @Test
    fun `twenty runs at exactly eighty percent qualifies`() {
        val records = List(16) { run(RunMetrics.Outcome.ANSWERED) } +
            List(4) { run(RunMetrics.Outcome.STEP_CEILING) }
        val p = RunMetrics.promotionReadiness(records)
        assertTrue("80% is the stated threshold, not just above it: ${p.reason}", p.eligible)
    }

    @Test
    fun `twenty runs at seventy nine percent does not qualify`() {
        val records = List(15) { run(RunMetrics.Outcome.ANSWERED) } +
            List(5) { run(RunMetrics.Outcome.STEP_CEILING) }
        val p = RunMetrics.promotionReadiness(records)
        assertFalse(p.eligible)
        assertTrue(p.reason.contains("75"))
    }

    @Test
    fun `cancellations are excluded from the promotion denominator`() {
        // 20 successes and 30 cancellations: the user kept pressing stop, which says
        // nothing about whether the agent succeeds at what it is allowed to finish.
        val records = List(20) { run(RunMetrics.Outcome.ANSWERED) } +
            List(30) { run(RunMetrics.Outcome.CANCELLED) }
        val p = RunMetrics.promotionReadiness(records)
        assertTrue("cancelled runs must not block or pad the evidence: ${p.reason}", p.eligible)
    }

    @Test
    fun `cancellations count against the agent when explicitly included`() {
        val records = List(20) { run(RunMetrics.Outcome.ANSWERED) } +
            List(30) { run(RunMetrics.Outcome.CANCELLED) }
        val p = RunMetrics.promotionReadiness(records, excludeCancelled = false)
        assertFalse("20/50 is 40%, well below the bar", p.eligible)
    }

    // --- diagnosis: the part the user actually reads -----------------------------

    @Test
    fun `the ceiling is blamed first when it dominates`() {
        val records = List(4) { run(RunMetrics.Outcome.STEP_CEILING) } +
            List(6) { run(RunMetrics.Outcome.ANSWERED) }
        val lines = RunMetrics.diagnosis(records)
        assertTrue(lines.any { it.contains("حدّ الخطوات") })
        assertTrue("the ceiling is the agent's fault, and must be named as such",
            lines.any { it.contains("فشل تخطيط") })
    }

    @Test
    fun `provider errors are named as not the agent's fault`() {
        val records = List(7) { run(RunMetrics.Outcome.PROVIDER_ERROR) } +
            List(3) { run(RunMetrics.Outcome.ANSWERED) }
        val lines = RunMetrics.diagnosis(records)
        assertTrue(lines.any { it.contains("المزوّد") })
        assertTrue("blaming the agent for a network failure would misdirect the fix",
            lines.any { it.contains("لا في الوكيل") })
    }

    @Test
    fun `a healthy history says so instead of inventing a problem`() {
        val records = List(10) { run(RunMetrics.Outcome.ANSWERED) }
        val lines = RunMetrics.diagnosis(records)
        assertTrue(lines.any { it.contains("لا نمط فشل") })
    }

    @Test
    fun `an empty history asks for runs instead of guessing`() {
        val lines = RunMetrics.diagnosis(emptyList())
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("لا سجلّ"))
    }

    @Test
    fun `headline never throws on an empty history`() {
        assertTrue(RunMetrics.headline(emptyList()).contains("لا تشغيلات"))
    }

    // --- persistence shape -------------------------------------------------------

    @Test
    fun `a record survives a json round trip`() {
        val original = run(RunMetrics.Outcome.STEP_CEILING, steps = 12, toolCalls = 9, toolErrors = 2, denials = 1)
        val restored = RunMetrics.RunRecord.fromJson(original.toJson())
        assertEquals(original.outcome, restored.outcome)
        assertEquals(original.steps, restored.steps)
        assertEquals(original.toolCalls, restored.toolCalls)
        assertEquals(original.toolErrors, restored.toolErrors)
        assertEquals(original.denials, restored.denials)
        assertEquals(original.tokensIn, restored.tokensIn)
        assertEquals(original.durationMs, restored.durationMs)
    }

    @Test
    fun `an unknown outcome reads as a provider error, never as success`() {
        // Defaulting to ANSWERED would inflate the success rate after a schema change.
        val obj = org.json.JSONObject().put("outcome", "SOMETHING_NEW").put("steps", 3)
        assertEquals(RunMetrics.Outcome.PROVIDER_ERROR, RunMetrics.RunRecord.fromJson(obj).outcome)
    }
}
