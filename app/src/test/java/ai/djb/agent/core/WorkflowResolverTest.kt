package ai.djb.agent.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the self-build door's addressing.
 *
 * The bug this prevents cost real time: the app asked GitHub for
 * `/actions/workflows/self-build.yml/dispatches` and got 404 for every attempt, because
 * the repository's default branch had no workflows directory, so nothing was registered.
 * The error said "not found" and nothing else, which is a riddle, not a diagnosis.
 */
class WorkflowResolverTest {

    private fun entry(id: Long, name: String, path: String, state: String = "active") =
        WorkflowResolver.Entry(id, name, path, state)

    private fun json(vararg e: WorkflowResolver.Entry): String = JSONObject().apply {
        put("total_count", e.size)
        put("workflows", JSONArray().apply {
            e.forEach {
                put(JSONObject().apply {
                    put("id", it.id)
                    put("name", it.name)
                    put("path", it.path)
                    put("state", it.state)
                })
            }
        })
    }.toString()

    @Test
    fun `the api payload is parsed without losing ids`() {
        val entries = WorkflowResolver.parse(
            json(
                entry(432967945, "build", ".github/workflows/build.yml"),
                entry(99, "self-build", ".github/workflows/self-build.yml"),
            )
        )
        assertEquals(2, entries.size)
        assertEquals(432967945L, entries[0].id)
        assertEquals(".github/workflows/self-build.yml", entries[1].path)
    }

    @Test
    fun `malformed json yields an empty list rather than throwing`() {
        assertTrue(WorkflowResolver.parse("not json").isEmpty())
        assertTrue(WorkflowResolver.parse("""{"workflows": null}""").isEmpty())
    }

    @Test
    fun `a bare filename resolves to the registered workflow`() {
        // This is the ordinary case: settings hold "self-build.yml".
        val entries = listOf(
            entry(1, "build-apk", ".github/workflows/build.yml"),
            entry(2, "self-build", ".github/workflows/self-build.yml"),
        )
        val r = WorkflowResolver.resolve(entries, "self-build.yml")
        assertTrue("expected Found, got $r", r is WorkflowResolver.Resolution.Found)
        assertEquals(2L, (r as WorkflowResolver.Resolution.Found).id)
    }

    @Test
    fun `a stale display name does not send the dispatch to the wrong workflow`() {
        // GitHub keeps whatever `name:` the file had when first seen. Here the entry
        // called "build" is build.yml, and dispatching to it with self-build inputs
        // would be exactly the wrong job.
        val entries = listOf(
            entry(10, "build", ".github/workflows/build.yml"),
            entry(20, "Apply and build", ".github/workflows/self-build.yml"),
        )
        val r = WorkflowResolver.resolve(entries, "self-build.yml")
        assertEquals(20L, (r as WorkflowResolver.Resolution.Found).id)
        assertEquals(".github/workflows/self-build.yml", r.path)
    }

    @Test
    fun `an explicit numeric id is used directly`() {
        val entries = listOf(entry(7, "anything", ".github/workflows/x.yml"))
        val r = WorkflowResolver.resolve(entries, "7")
        assertEquals(7L, (r as WorkflowResolver.Resolution.Found).id)
    }

    @Test
    fun `a missing workflow reports what does exist`() {
        // The real situation: the default branch has no workflows at all.
        val r = WorkflowResolver.resolve(emptyList(), "self-build.yml")
        assertTrue(r is WorkflowResolver.Resolution.NotRegistered)
        val message = WorkflowResolver.explain(r as WorkflowResolver.Resolution.NotRegistered)
        assertTrue("must say the default branch has no workflows", message.contains("الفرع الافتراضي"))
    }

    @Test
    fun `the diagnosis names the workflows that are registered`() {
        val entries = listOf(
            entry(1, "Build Android APK", ".github/workflows/build-apk.yml"),
            entry(2, "build", ".github/workflows/build.yml"),
        )
        val r = WorkflowResolver.resolve(entries, "self-build.yml") as WorkflowResolver.Resolution.NotRegistered
        val message = WorkflowResolver.explain(r)
        assertTrue("a listing turns a riddle into a diagnosis", message.contains("build-apk.yml"))
        assertTrue(message.contains("build.yml"))
    }

    @Test
    fun `the diagnosis states the rule that actually caused the failure`() {
        val r = WorkflowResolver.Resolution.NotRegistered(emptyList())
        val message = WorkflowResolver.explain(r)
        assertTrue(
            "the actionable fact is that GitHub only registers workflows from the default branch",
            message.contains("لا يسجّل workflow إلا بعد وصول"),
        )
    }

    @Test
    fun `a disabled workflow is distinguished from a missing one`() {
        val entries = listOf(
            entry(5, "self-build", ".github/workflows/self-build.yml", state = "disabled_manually"),
        )
        val r = WorkflowResolver.resolve(entries, "self-build.yml")
        assertTrue("retrying a disabled workflow loops forever", r is WorkflowResolver.Resolution.Disabled)
        val message = WorkflowResolver.explain(r)
        assertTrue(message.contains("معطّل"))
    }

    @Test
    fun `as a last resort the single self-build workflow is found by name`() {
        // Configured value no longer matches anything, but only one workflow looks right.
        val entries = listOf(
            entry(1, "build-apk", ".github/workflows/build.yml"),
            entry(2, "self-build", ".github/workflows/self-build.yml"),
        )
        val r = WorkflowResolver.resolve(entries, "renamed-workflow.yml")
        assertTrue("expected a fallback match, got $r", r is WorkflowResolver.Resolution.Found)
        assertEquals(2L, (r as WorkflowResolver.Resolution.Found).id)
    }

    @Test
    fun `the fallback refuses when several workflows could match`() {
        // Ambiguity must not be guessed: picking the wrong one runs the wrong job.
        val entries = listOf(
            entry(1, "self-build", ".github/workflows/self-build.yml"),
            entry(2, "self-build-v2", ".github/workflows/self-build-v2.yml"),
        )
        val r = WorkflowResolver.resolve(entries, "unknown.yml")
        assertTrue("guessing between two self-builds is unsafe, got $r",
            r is WorkflowResolver.Resolution.NotRegistered)
    }

    @Test
    fun `paths match even when the configured value includes the directory`() {
        val entries = listOf(entry(3, "self-build", ".github/workflows/self-build.yml"))
        val r = WorkflowResolver.resolve(entries, ".github/workflows/self-build.yml")
        assertEquals(3L, (r as WorkflowResolver.Resolution.Found).id)
    }

    @Test
    fun `matching is case insensitive, because users type freely`() {
        val entries = listOf(entry(4, "Self-Build", ".github/workflows/self-build.yml"))
        val r = WorkflowResolver.resolve(entries, "SELF-BUILD.YML")
        assertTrue(r is WorkflowResolver.Resolution.Found)
    }

    @Test
    fun `an empty configuration never resolves to an arbitrary workflow`() {
        val entries = listOf(entry(1, "build-apk", ".github/workflows/build.yml"))
        val r = WorkflowResolver.resolve(entries, "   ")
        assertTrue(r is WorkflowResolver.Resolution.NotRegistered)
    }
}
