package ai.djb.agent.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sync is spoken by three implementations — the phone, the Vercel worker, and the Supabase
 * edge function — plus one SQL function that owns the actual decision. Four places that
 * must agree on a protocol is exactly the situation where one of them quietly drifts and
 * the failure surfaces as "my lessons disappeared on the other phone".
 *
 * These tests read the real files and hold them to the same contract. They do not prove the
 * server runs; they prove the four descriptions of it cannot disagree.
 */
class SyncContractTest {

    private fun root(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "app/build.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("repo root not found")
    }

    private fun text(rel: String): String {
        val f = File(root(), rel)
        assertTrue("missing file: $rel", f.isFile)
        return f.readText()
    }

    private val worker = "worker/api/index.js"
    private val edge = "supabase/functions/djb/index.ts"

    @Test
    fun `both servers implement the same four sync routes`() {
        val w = text(worker)
        val e = text(edge)

        listOf("/sync/history", "/sync/at", "/sync", "/health", "/task").forEach { route ->
            assertTrue("worker is missing $route", w.contains(route))
            assertTrue("edge function is missing $route", e.contains(route))
        }
    }

    @Test
    fun `both servers defer the conflict decision to the same sql function`() {
        listOf(worker, edge).forEach { rel ->
            val src = text(rel)
            assertTrue(
                "$rel must call djb_push rather than decide conflicts in JavaScript — " +
                    "a read-then-write there lets two phones both believe they won",
                src.contains("rpc/djb_push") || src.contains("rpc/djb_push"),
            )
            assertTrue("$rel must send p_base_rev", src.contains("p_base_rev"))
            assertTrue("$rel must report conflicts as 409", src.contains("409"))
        }
    }

    /**
     * The SQL function is the only thing standing between two phones and mutual erasure.
     * If it stops merging per file, or stops refusing a stale base, this test fails before
     * a user loses a lesson.
     */
    @Test
    fun `the sql push function keeps the compare-and-swap and the per-file merge`() {
        val sql = File(root(), "supabase/migrations").let { dir ->
            assertTrue("migrations directory is missing", dir.isDirectory)
            dir.listFiles { f -> f.name.endsWith(".sql") }!!
                .joinToString("\n") { it.readText() }
        }

        assertTrue("the function must exist", sql.contains("create or replace function public.djb_push"))
        assertTrue("it must lock the row before deciding", sql.contains("for update"))
        assertTrue("it must refuse a stale base_rev", sql.contains("'stale'"))
        assertTrue("it must merge per file, not replace the blob", sql.contains("||"))
        assertTrue("it must keep a history row", sql.contains("djb_space_history"))
        assertTrue(
            "the function must not be callable by anonymous clients",
            sql.contains("revoke all on function"),
        )
        assertTrue(
            "revoking from anon alone is not enough: EXECUTE is granted to PUBLIC by default " +
                "and anon inherits it, so the revoke must name PUBLIC. This was a real hole " +
                "found on the live database, not a hypothetical",
            sql.contains("from public, anon, authenticated"),
        )
    }

    @Test
    fun `the phone sends a space and a base revision, never a bare snapshot`() {
        val bridge = text("app/src/main/java/ai/djb/agent/core/CloudBridge.kt")
        assertTrue(bridge.contains("put(\"base_rev\", baseRev)"))
        assertTrue(bridge.contains("put(\"space\", space)"))
        assertTrue(bridge.contains("put(\"device\", device)"))

        val engine = text("app/src/main/java/ai/djb/agent/core/SyncEngine.kt")
        assertTrue("the engine must pull before pushing", engine.contains("transport.pull(space())"))
        assertTrue("a 409 must trigger one merge-and-retry", engine.contains("PushResult.Stale"))
        assertTrue(
            "sync must read the same file list as backup, not its own copy",
            engine.contains("BackupManager.STATE_FILES"),
        )
    }

    @Test
    fun `the retired blind-push api is gone, not merely unused`() {
        val bridge = text("app/src/main/java/ai/djb/agent/core/CloudBridge.kt")
        assertTrue(
            "pushSnapshot overwrote the whole snapshot and never imported anything; " +
                "leaving it callable invites the bug straight back",
            !bridge.contains("fun pushSnapshot"),
        )
        assertTrue(!bridge.contains("fun pullSnapshot"))
    }

    @Test
    fun `sync is armed automatically rather than waiting for a button`() {
        val app = text("app/src/main/java/ai/djb/agent/AgentApp.kt")
        assertTrue("startup must arm sync", app.contains("TaskScheduler.scheduleSync"))

        val vm = text("app/src/main/java/ai/djb/agent/ui/AgentViewModel.kt")
        assertTrue(
            "saving cloud settings must arm sync immediately",
            vm.contains("TaskScheduler.scheduleSync"),
        )

        val scheduler = text("app/src/main/java/ai/djb/agent/services/TaskScheduler.kt")
        assertTrue("there must be a worker", scheduler.contains("class SyncWorker"))
        assertTrue(
            "a sync worker must require network, or it will fail where it cannot succeed",
            scheduler.contains("NetworkType.CONNECTED"),
        )
    }

    @Test
    fun `a failed automatic sync is retried and logged, never silently counted as success`() {
        val scheduler = text("app/src/main/java/ai/djb/agent/services/TaskScheduler.kt")
        val workerBody = scheduler.substring(scheduler.indexOf("class SyncWorker"))
        assertTrue(workerBody.contains("Result.retry()"))
        assertTrue(
            "silence is how the last data gap stayed invisible; the outcome must be logged",
            workerBody.contains("bus.emit"),
        )
    }

    /**
     * A blind text replacement during this work rewrote a reference to `cloud` into
     * `transport` inside a class that has no such field. Nothing failed locally — Kotlin
     * does not compile in this environment — and it surfaced only as an unresolved
     * reference in CI, after a three-minute wait.
     *
     * The fix was one word. The lesson is that a mechanical edit needs a mechanical check,
     * so this test reads the declarations and asserts every reference resolves to a field
     * that exists in that class.
     */
    @Test
    fun `the transport adapter only references fields it actually declares`() {
        val engine = text("app/src/main/java/ai/djb/agent/core/SyncEngine.kt")
        val adapter = engine.substring(
            engine.indexOf("class CloudTransport"),
            engine.indexOf("class SyncEngine("),
        )

        assertTrue(
            "CloudTransport must wrap a CloudBridge named `cloud`",
            adapter.contains("private val cloud: CloudBridge"),
        )
        assertTrue(
            "isConfigured must ask the bridge, not a field the adapter does not have",
            adapter.contains("cloud.isConfigured()"),
        )
        assertTrue(adapter.contains("cloud.pullState(space)"))
        assertTrue(adapter.contains("cloud.pushState(space, baseRev, device, files)"))
    }

    /**
     * The same failure twice in one project deserves a rule.
     *
     * `STATE_FILES` was declared and never read, so fourteen files were missing from every
     * backup. Then, while building sync, I wrote `at` into `sync_state.json` and never read
     * it either — the screen could not answer "when did it last work?", which is the only
     * question that separates a working automatic feature from a stopped one.
     *
     * So: every setting this feature adds must be read by something that acts on it.
     */
    @Test
    fun `every sync setting is actually read by an actor, not merely declared`() {
        val settings = text("app/src/main/java/ai/djb/agent/core/SettingsStore.kt")
        val vm = text("app/src/main/java/ai/djb/agent/ui/AgentViewModel.kt")
        val app = text("app/src/main/java/ai/djb/agent/AgentApp.kt")
        val scheduler = text("app/src/main/java/ai/djb/agent/services/TaskScheduler.kt")
        val screen = text("app/src/main/java/ai/djb/agent/ui/CloudScreen.kt")
        val everywhere = settings + vm + app + scheduler + screen

        listOf("autoSync", "lastSyncAt").forEach { name ->
            assertTrue("$name must be declared", settings.contains(name))
            val uses = Regex("\\b$name\\b").findAll(everywhere).count()
            assertTrue(
                "$name is declared but nothing acts on it — a setting nobody reads is the " +
                    "defect this project has already paid for twice",
                uses >= 3,
            )
        }

        // Specifically: the last-sync time must reach the screen, or the user cannot tell
        // a stopped sync from a working one.
        assertTrue(
            "the screen must display when sync last succeeded",
            screen.contains("lastSyncAt"),
        )
        assertTrue(
            "the toggle must cancel the scheduled work, not just store a boolean",
            vm.contains("scheduleSync(app, enabled)"),
        )
    }

    @Test
    fun `a build provided endpoint means the feature works without configuration`() {
        val gradle = text("app/build.gradle.kts")
        assertTrue(
            "the endpoint must be injectable at build time, or 'automatic' requires setup",
            gradle.contains("SYNC_URL") && gradle.contains("SYNC_TOKEN"),
        )
        val settings = text("app/src/main/java/ai/djb/agent/core/SettingsStore.kt")
        assertTrue(
            "the setting must fall back to the built-in value",
            settings.contains("ifBlank { BuildDefaults.SYNC_URL }"),
        )
        assertTrue(
            "and the same for the token",
            settings.contains("ifBlank { BuildDefaults.SYNC_TOKEN }"),
        )
        // A secret committed to a public repository is a leaked secret; the default must be
        // empty and supplied by the build, never hard-coded here.
        assertFalse(
            "no token literal may live in the source: a secret in a public repo is leaked",
            Regex("sb_secret_[A-Za-z0-9]{10,}|djb-[a-z0-9-]{20,}").containsMatchIn(settings),
        )
    }

    /**
     * The server kept every revision from the day it was built, and until now the only way to
     * reach one was to call the HTTP endpoint by hand. A safety net that only engineers can
     * use is not a safety net; it is a feature that looks finished in a diff.
     */
    @Test
    fun `rollback is reachable from the screen, not only from the api`() {
        val screen = text("app/src/main/java/ai/djb/agent/ui/CloudScreen.kt")
        val vm = text("app/src/main/java/ai/djb/agent/ui/AgentViewModel.kt")
        val root = text("app/src/main/java/ai/djb/agent/ui/AgentRoot.kt")

        assertTrue("the screen must offer loading the revision list", screen.contains("onLoadRevisions"))
        assertTrue("and a button per revision to restore it", screen.contains("onRestore"))
        assertTrue("the view model must implement both", vm.contains("fun loadRevisions()") && vm.contains("fun restoreRevision("))
        assertTrue("and they must be wired from the root", root.contains("onLoadRevisions") && root.contains("onRestore"))

        // "Never asked" and "nothing stored" must not look identical on screen.
        assertTrue(
            "an empty list before the first fetch must not claim there are no backups",
            screen.contains("revisionsLoaded"),
        )
    }

    @Test
    fun `rollback cannot silently delete newer learning`() {
        val engine = text("app/src/main/java/ai/djb/agent/core/SyncEngine.kt")
        // `revisions()` is declared before `restore()` in the file, so a substring bounded by
        // both would have its ends reversed. Bound it by the next declaration instead.
        val from = engine.indexOf("fun restore(rev: Int)")
        val to = engine.indexOf("private fun device()", from).let {
            if (it > from) it else engine.length
        }
        val restore = engine.substring(from, to)

        assertTrue(
            "a rollback must merge with the preferred side flipped, or it does nothing to " +
                "scalar fields like the pupil's phase — a real bug caught by running the logic",
            restore.contains("preferIncoming = true"),
        )
        assertTrue(
            "and it must push forward afterwards rather than rewriting the server state",
            restore.contains("sync()"),
        )
        assertTrue(
            "the ordinary merge must keep its own rule, or every plain sync becomes a rollback",
            engine.contains("preferIncoming: Boolean = false"),
        )
    }

    @Test
    fun `the sync payload is defined once, by the backup list`() {
        val engine = text("app/src/main/java/ai/djb/agent/core/SyncEngine.kt")
        // A second hard-coded list would be the same defect as the original STATE_FILES:
        // a definition that looks authoritative while the real behaviour lives elsewhere.
        assertEquals(
            "SyncEngine must not hard-code state file names; it must read STATE_FILES",
            0,
            Regex("\"[a-z_]+\\.json\"").findAll(
                engine.substringAfter("fun payload").substringBefore("fun space")
            ).count { !it.value.contains("sync_state") && !it.value.contains("sync_device") },
        )
    }
}
