package ai.djb.agent.core

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a backup must contain, checked against the files the app actually writes.
 *
 * This exists because of a specific, quiet failure: `STATE_FILES` was declared and never
 * read, so the pupil's learned lessons and the soul's rolling history were absent from
 * every backup taken while the feature existed — and nothing anywhere said so. The export
 * looked complete, the restore reported success, and the loss only surfaced as "my lessons
 * are gone" some time later.
 *
 * The test is deliberately written against file names on disk rather than a hard-coded
 * list, so adding a new state file without adding it to the backup fails here.
 */
class BackupCoverageTest {

    private fun root(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "app/build.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("repo root not found")
    }

    private fun source(): String =
        File(root(), "app/src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }

    private fun backupManager(): String =
        File(root(), "app/src/main/java/ai/djb/agent/core/BackupManager.kt").readText()

    /**
     * Files that hold personal state and must survive a reinstall.
     *
     * Excluded on purpose, and each for a stated reason:
     *  - providers.json / settings.json: exported as structured fields, not raw files.
     *  - adb.json: host and port travel, the private key never does.
     *  - log.jsonl / metrics.json / turns.json: rebuilt from use, and the log is noisy.
     *  - selfcode_log.json / last_build.json / update_meta.json / bundle.json / engine.json:
     *    build and install bookkeeping, meaningless on another phone.
     *  - local_model.json is included: it records which verified model the owner chose.
     */
    private val mustTravel = listOf(
        "skills.json", "memory.json", "rules.json", "tasks.json",
        "soul_identity.json", "soul_diary.json", "soul_bond.json",
        "soul_promises.json", "soul_mood.json",
        "lessons.json",
        "pupil_lessons.json", "pupil_progress.json", "pupil_phase.json",
        "local_model.json",
    )

    private val mayStayBehind = listOf(
        "providers.json", "settings.json", "adb.json",
        "log.jsonl", "metrics.json", "turns.json", "last_context.json",
        "selfcode_log.json", "last_build.json", "update_meta.json",
        "bundle.json", "engine.json", "manifest.json",
        // Build A/B bookkeeping: stable and candidate ids name builds of THIS install, so
        // restoring them onto another phone would point the safety valve at a build that
        // was never installed there.
        "selfupgrade.json",
        // Sync bookkeeping, not learning. `sync_state.json` holds the last server revision
        // this install saw; restoring it onto another phone would make that phone believe it
        // had already read a revision it never saw, and its next push would be refused
        // forever with no visible cause. `sync_device.json` names this device in the server's
        // history — two phones sharing one name would make a conflict look like a bug.
        "sync_state.json", "sync_device.json",
    )

    @Test
    fun `every personal state file is exported`() {
        val text = backupManager()
        val listBody = text.substringAfter("val STATE_FILES = listOf")
            .substringBefore(")")
        mustTravel.forEach { name ->
            assertTrue(
                "$name holds learned state but is not in STATE_FILES — it would be lost on " +
                    "reinstall with no warning to the owner",
                listBody.contains("\"$name\""),
            )
        }
    }

    @Test
    fun `the list is actually used, not merely declared`() {
        // The exact bug that caused the loss: a correct-looking list that nothing read.
        val text = backupManager()
        val uses = Regex("STATE_FILES\\.(forEach|map|filter|joinToString|size)")
            .findAll(text).count()
        assertTrue(
            "STATE_FILES must be consumed by the export and import paths, not just declared",
            uses >= 2,
        )
    }

    @Test
    fun `no state file is silently forgotten`() {
        // Every .json the app writes must be in one of the two lists. A new feature that
        // adds state without touching the backup should fail here, not in a user's report.
        val written = Regex("\"([a-z_0-9]+\\.json)\"")
            .findAll(source())
            .map { it.groupValues[1] }
            .toSet()
        val known = (mustTravel + mayStayBehind).toSet()

        val unaccounted = written - known
        assertTrue(
            "these state files are written by the app but no one decided whether they " +
                "belong in a backup: $unaccounted",
            unaccounted.isEmpty(),
        )
    }

    @Test
    fun `credentials are never carried in the backup`() {
        val text = backupManager()
        // The API keys are gated behind an explicit opt-in, and the ADB private key is
        // never exported under any circumstances.
        assertTrue(
            "provider keys must require an explicit choice",
            text.contains("if (!includeKeys) obj.put(\"key\", \"\")"),
        )
        assertTrue(
            "the ADB private key must be excluded even when keys are included",
            text.contains("the private key never leaves the device"),
        )
        mustTravel.forEach { name ->
            assertFalse("$name is a credential and must not travel", name.contains("key"))
        }
    }

    @Test
    fun `restoring an older backup does not erase newer learning`() {
        // Import must only write files the backup actually carries. A missing key is not an
        // instruction to delete what is on the phone.
        val text = backupManager()
        val importBlock = text.substringAfter("doc.optJSONObject(\"state\")")
            .substringBefore("if (notes.isEmpty())")
        assertTrue(
            "import must skip absent entries rather than overwrite with nothing",
            importBlock.contains("?: return@forEach"),
        )
    }
}
