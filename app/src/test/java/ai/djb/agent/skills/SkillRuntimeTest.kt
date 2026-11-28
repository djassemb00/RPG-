package ai.djb.agent.skills

import ai.djb.agent.core.Skill
import ai.djb.agent.core.SkillBranch
import ai.djb.agent.core.SkillStep
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The runner decides whether a saved plan survives a real phone. Each test below is a
 * failure mode that would otherwise only appear at 2 a.m. on a device.
 */
class SkillRuntimeTest {

    private val runtime = SkillRuntime()

    private fun skill(vararg steps: SkillStep) =
        Skill(name = "test", description = "d", steps = steps.toList())

    @Test
    fun `a failing step stops the plan by default`() = runBlocking {
        var calls = 0
        val outcome = runtime.run(
            skill(
                SkillStep(tool = "a"),
                SkillStep(tool = "b"),
            ),
            JSONObject(),
        ) { step ->
            calls++
            if (step.tool == "a") "ERROR: boom" else "ok"
        }

        assertEquals(0, outcome.failedAt)
        assertEquals(1, calls) // b must never run
        assertNotNull(outcome.error)
    }

    @Test
    fun `retry re-runs a flaky step and succeeds on the second attempt`() = runBlocking {
        var attempts = 0
        val outcome = runtime.run(
            skill(SkillStep(tool = "net", retry = 1)),
            JSONObject(),
        ) {
            attempts++
            if (attempts == 1) "ERROR: timeout" else "ok"
        }

        assertNull(outcome.failedAt)
        assertEquals(2, attempts)
    }

    @Test
    fun `retry is bounded and reported honestly`() = runBlocking {
        var attempts = 0
        val outcome = runtime.run(
            skill(SkillStep(tool = "net", retry = 2)),
            JSONObject(),
        ) {
            attempts++
            "ERROR: always"
        }

        assertNotNull(outcome.failedAt)
        assertEquals(3, attempts) // first attempt + 2 retries, never more
    }

    @Test
    fun `stop_on_error false lets the plan continue`() = runBlocking {
        val executed = ArrayList<String>()
        val outcome = runtime.run(
            skill(
                SkillStep(tool = "cosmetic", stopOnError = false),
                SkillStep(tool = "important"),
            ),
            JSONObject(),
        ) { step ->
            executed.add(step.tool)
            if (step.tool == "cosmetic") "ERROR: harmless" else "ok"
        }

        assertNull(outcome.failedAt)
        assertEquals(listOf("cosmetic", "important"), executed)
    }

    @Test
    fun `a branch runs only when the result matches`() = runBlocking {
        val executed = ArrayList<String>()
        val plan = skill(
            SkillStep(
                tool = "read",
                branches = listOf(
                    SkillBranch(when_ = "not found", then = listOf(SkillStep(tool = "fallback"))),
                ),
            ),
        )

        runtime.run(plan, JSONObject()) { step ->
            executed.add(step.tool)
            if (step.tool == "read") "button not found" else "ok"
        }
        assertTrue("fallback should have run", executed.contains("fallback"))
    }

    @Test
    fun `a branch does not run when it should not`() = runBlocking {
        val executed = ArrayList<String>()
        val plan = skill(
            SkillStep(
                tool = "read",
                branches = listOf(
                    SkillBranch(when_ = "not found", then = listOf(SkillStep(tool = "fallback"))),
                ),
            ),
        )

        runtime.run(plan, JSONObject()) { step ->
            executed.add(step.tool)
            "found it"
        }
        assertEquals(listOf("read"), executed)
    }

    @Test
    fun `not_contains inverts the match`() = runBlocking {
        val executed = ArrayList<String>()
        val plan = skill(
            SkillStep(
                tool = "read",
                branches = listOf(
                    SkillBranch(when_ = "success", contains = false, then = listOf(SkillStep(tool = "recover"))),
                ),
            ),
        )
        runtime.run(plan, JSONObject()) { step -> executed.add(step.tool); "something else" }
        assertTrue(executed.contains("recover"))
    }

    @Test
    fun `placeholders are substituted from params and captured outputs`() = runBlocking {
        var seen = ""
        runtime.run(
            skill(
                SkillStep(tool = "first", saveAs = "raw"),
                SkillStep(tool = "second", args = JSONObject().put("text", "{{raw}}")),
            ),
            JSONObject().put("greeting", "hi"),
        ) { step ->
            if (step.tool == "first") {
                "captured-value"
            } else {
                seen = step.args.optString("text")
                "ok"
            }
            "ok"
        }

        assertEquals("captured-value", seen)
    }

    @Test
    fun `executed count includes branch steps so reports are not misleading`() = runBlocking {
        val plan = skill(
            SkillStep(
                tool = "read",
                branches = listOf(
                    SkillBranch(when_ = "x", then = listOf(SkillStep(tool = "a"), SkillStep(tool = "b"))),
                ),
            ),
        )
        val outcome = runtime.run(plan, JSONObject()) { "x" }
        assertEquals(3, outcome.executed) // read + a + b
    }

    @Test
    fun `an exception in a step becomes an error result, not a crash`() = runBlocking {
        val outcome = runtime.run(skill(SkillStep(tool = "boom")), JSONObject()) {
            throw IllegalStateException("device offline")
        }
        assertNotNull(outcome.failedAt)
        assertTrue(outcome.error.orEmpty().contains("device offline"))
    }
}
