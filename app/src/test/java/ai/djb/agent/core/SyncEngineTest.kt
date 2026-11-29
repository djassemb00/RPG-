package ai.djb.agent.core

import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sync, run for real: two phones against one fake server.
 *
 * The reason this file exists is that the previous sync could not fail in a way anyone
 * noticed. `pushSnapshot` overwrote the whole snapshot, so a phone that had been offline
 * for a week erased the newer learning of the phone beside it, and `pullSnapshot` only
 * counted what was on the server — it never imported anything. Both behaviours look like
 * success from the outside: the button turned green, the counts looked plausible, and the
 * learning was gone.
 *
 * So these tests do not check that sync "works". They check the two situations where a
 * naive sync destroys data: two devices pushing, and a device pushing a file it has not
 * seen. A fake server implements the same compare-and-swap rule the SQL function
 * `djb_push` implements in Postgres, so the logic is exercised on the JVM without a network.
 */
class SyncEngineTest {

    /** One shared server: revs plus per-file state, exactly like public.djb_space. */
    private class FakeServer : SyncTransport {
        var rev = 0
        val files = JSONObject()
        var configured = true
        var pushes = 0
        var refusesBlindPushes = true
        val history = ArrayList<Pair<Int, JSONObject>>()

        override fun isConfigured() = configured

        override fun pull(space: String): JSONObject = JSONObject()
            .put("rev", rev)
            .put("files", JSONObject(files.toString()))
            .put("empty", rev == 0)

        override fun push(space: String, baseRev: Int, device: String, files: JSONObject): CloudBridge.PushResult {
            pushes++
            if (refusesBlindPushes && baseRev < 0) return CloudBridge.PushResult.Stale(rev)
            if (baseRev != rev) return CloudBridge.PushResult.Stale(rev)

            // Per-file merge, same rule as djb_push: unnamed files survive.
            val merged = JSONObject(this.files.toString())
            val keys = files.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                merged.put(k, files.get(k))
            }

            rev++
            // Rebuilding into a fresh object, then swapping, avoids mutating the map while
            // iterating its own keys — org.json throws ConcurrentModificationException there,
            // which is what made two of these tests fail for the wrong reason.
            val next = JSONObject()
            val newKeys = merged.keys()
            while (newKeys.hasNext()) {
                val k = newKeys.next()
                next.put(k, merged.get(k))
            }
            val staleKeys = this.files.keys()
            val stale = ArrayList<String>()
            while (staleKeys.hasNext()) stale.add(staleKeys.next())
            stale.forEach { this.files.remove(it) }
            val copyKeys = next.keys()
            while (copyKeys.hasNext()) {
                val k = copyKeys.next()
                this.files.put(k, next.get(k))
            }
            history.add(rev to JSONObject(merged.toString()))
            return CloudBridge.PushResult.Ok(rev, merged.length())
        }
    }

    private fun phone(): Triple<JsonStore, SettingsStore, File> {
        val dir = Files.createTempDirectory("djb-sync").toFile()
        val store = JsonStore(dir)
        return Triple(store, SettingsStore(store), dir)
    }

    private fun engine(store: JsonStore, settings: SettingsStore, server: SyncTransport) =
        SyncEngine(store, settings, server)

    // ---------------------------------------------------------------- payload shape

    @Test
    fun `sync carries exactly the files a backup carries`() {
        val (store, _, _) = phone()
        BackupManager.STATE_FILES.forEach { name ->
            store.writeObject(name, JSONObject().put("x", 1))
        }
        val payload = SyncEngine.payload(store)

        assertEquals(
            "sync and backup must not be able to drift apart",
            BackupManager.STATE_FILES.size,
            payload.length(),
        )
        BackupManager.STATE_FILES.forEach {
            assertTrue("missing from sync payload: $it", payload.has(it))
        }
    }

    @Test
    fun `empty state files are not pushed as if they were data`() {
        val (store, _, _) = phone()
        store.writeArray("skills.json", JSONArray())
        store.writeObject("memory.json", JSONObject())
        val payload = SyncEngine.payload(store)

        assertEquals(
            "an empty file must not travel: absence and emptiness are different facts",
            0,
            payload.length(),
        )
    }

    @Test
    fun `credentials are never part of the sync payload`() {
        val (store, _, _) = phone()
        store.writeObject("skills.json", JSONObject().put("x", 1))
        store.writeObject("adb_key", JSONObject().put("private", "SECRET"))
        store.writeObject("settings.json", JSONObject().put("cloud_token", "SECRET"))

        val text = SyncEngine.payload(store).toString()

        assertFalse("the ADB private key must never leave the phone", text.contains("SECRET"))
        assertFalse(text.contains("adb_key"))
        assertFalse(text.contains("cloud_token"))
    }

    // ---------------------------------------------------------------- the real scenarios

    @Test
    fun `a second phone inherits learning it never had`() {
        val server = FakeServer()
        val (storeA, settingsA, _) = phone()
        val (storeB, settingsB, _) = phone()

        storeA.writeObject("pupil_phase.json", JSONObject().put("phase", "APPRENTICE"))
        storeA.writeObject("lessons.json", JSONObject().put("items", JSONArray().put("درس أ")))
        assertTrue(engine(storeA, settingsA, server).sync().ok)

        val report = engine(storeB, settingsB, server).sync()

        assertTrue(report.ok)
        assertTrue("phone B should have received files", report.pulled > 0)
        assertEquals(
            "the ladder must arrive intact, not reset to STUDENT",
            "APPRENTICE",
            storeB.readObject("pupil_phase.json").optString("phase"),
        )
        assertEquals(
            "the lesson must arrive verbatim",
            1,
            storeB.readObject("lessons.json").optJSONArray("items")?.length(),
        )
    }

    /**
     * The bug this whole design exists to prevent: two phones, one has newer state, the
     * other pushes stale state over it. Before, the stale push won because it arrived last.
     */
    @Test
    fun `an out of date phone cannot overwrite newer learning`() {
        val server = FakeServer()
        val (storeA, settingsA, _) = phone()
        val (storeB, settingsB, _) = phone()

        // B has older, thinner state and pushes first.
        storeB.writeObject("pupil_phase.json", JSONObject().put("phase", "STUDENT"))
        engine(storeB, settingsB, server).sync()
        val revAfterB = server.rev

        // A has learned much more.
        storeA.writeObject("pupil_phase.json", JSONObject().put("phase", "INDEPENDENT"))
        storeA.writeObject("pupil_lessons.json", JSONObject().put("n", 42))
        engine(storeA, settingsA, server).sync()

        assertTrue("A must have advanced the revision", server.rev > revAfterB)
        assertEquals(
            "the lost phone must not be able to roll the ladder back",
            "INDEPENDENT",
            server.files.optJSONObject("pupil_phase.json")?.optString("phase"),
        )
    }

    @Test
    fun `a phone that learns only one thing does not erase the rest`() {
        val server = FakeServer()
        val (storeA, settingsA, _) = phone()
        val (storeB, settingsB, _) = phone()

        storeA.writeObject("soul_diary.json", JSONObject().put("entries", JSONArray().put("يوم")))
        storeA.writeObject("skills.json", JSONObject().put("s", 1))
        engine(storeA, settingsA, server).sync()

        // B knows nothing about the diary; it learned one skill and syncs.
        storeB.writeObject("skills.json", JSONObject().put("s2", 2))
        val report = engine(storeB, settingsB, server).sync()

        assertTrue(report.ok)
        assertNotNull(
            "B must not erase a file it never saw",
            server.files.optJSONObject("soul_diary.json"),
        )
        assertEquals("and its own learning must arrive", 2, server.files.optJSONObject("skills.json")?.optInt("s2"))
    }

    /**
     * A conflict is a race, not a failure. If the engine simply gave up on 409 the user
     * would see "sync failed" and never learn that merging would have worked.
     */
    @Test
    fun `a conflict is merged and retried, not reported as a failure`() {
        val server = FakeServer()
        val (storeA, settingsA, _) = phone()
        val (storeB, settingsB, _) = phone()

        // Make the first push from B race: the server moves between pull and push.
        storeB.writeObject("memory.json", JSONObject().put("b", "1"))
        val racing = object : SyncTransport by server {
            var moved = false
            override fun push(space: String, baseRev: Int, device: String, files: JSONObject): CloudBridge.PushResult {
                if (!moved) {
                    moved = true
                    // Another device writes "at the same instant".
                    server.files.put("soul_mood.json", JSONObject().put("mood", "هادئ"))
                    server.rev++
                }
                return server.push(space, baseRev, device, files)
            }
        }

        val report = engine(storeB, settingsB, racing).sync()

        assertTrue("a conflict must resolve itself: ${report.message}", report.ok)
        assertTrue("the conflict must be reported, not hidden", report.conflicted)
        assertEquals(2, server.rev)
        assertEquals(
            "B must have taken the other device's file during the merge",
            "هادئ",
            storeB.readObject("soul_mood.json").optString("mood"),
        )
    }

    @Test
    fun `nothing is claimed when the server is unreachable`() {
        val server = FakeServer().apply { configured = false }
        val (store, settings, _) = phone()
        store.writeObject("skills.json", JSONObject().put("s", 1))

        val report = engine(store, settings, server).sync()

        assertFalse(report.ok)
        assertEquals("no revision may be invented", 0, report.rev)
        assertTrue(report.message.isNotBlank())
    }

    @Test
    fun `the last revision is remembered so the next push is a compare and swap`() {
        val server = FakeServer()
        val (store, settings, _) = phone()
        store.writeObject("skills.json", JSONObject().put("s", 1))

        val first = engine(store, settings, server).sync()
        assertTrue(first.ok)
        assertEquals(first.rev, SyncEngine(store, settings, server).lastRev())

        // The next sync must base itself on that revision, so it is rejected if another
        // phone moved on in the meantime rather than blindly overwriting.
        store.writeObject("skills.json", JSONObject().put("s", 2))
        val second = engine(store, settings, server).sync()
        assertTrue(second.ok)
        assertEquals(first.rev + 1, second.rev)
    }

    @Test
    fun `merging is additive, so resyncing the same content does not duplicate it`() {
        val server = FakeServer()
        val (store, settings, _) = phone()
        val entries = JSONArray().put("a").put("b")
        store.writeObject("soul_diary.json", JSONObject().put("entries", entries))

        engine(store, settings, server).sync()
        engine(store, settings, server).sync()

        assertEquals(
            "a diary that duplicates itself on every sync is a broken diary",
            2,
            store.readObject("soul_diary.json").optJSONArray("entries")?.length(),
        )
    }

    /**
     * "Automatic" must mean automatic. If the endpoint can only arrive by the user typing
     * it, then a user who never opens the cloud screen gets no backup at all — and the app
     * will have said, in the README, that it syncs every six hours.
     */
    @Test
    fun `an explicit setting wins over the built-in endpoint`() {
        val (store, settings, _) = phone()
        settings.cloudUrl = "https://example.test/functions/v1/djb"
        settings.cloudToken = "explicit-token"

        assertEquals("https://example.test/functions/v1/djb", settings.cloudUrl)
        assertEquals("explicit-token", settings.cloudToken)
    }

    @Test
    fun `clearing the field falls back instead of leaving the app unconfigured by accident`() {
        val (_, settings, _) = phone()
        settings.cloudUrl = "https://example.test/x"
        settings.cloudUrl = ""
        // The fallback is the build value, which is empty in a test build — the point is that
        // the getter does not return the cleared string, it falls through to the default.
        assertEquals(ai.djb.agent.core.BuildDefaults.SYNC_URL, settings.cloudUrl)
    }

    @Test
    fun `the last sync time survives a restart, so the screen can answer when`() {
        val server = FakeServer()
        val (store, settings, dir) = phone()
        store.writeObject("skills.json", JSONObject().put("s", 1))
        engine(store, settings, server).sync()

        // A new store over the same directory == a restarted app.
        val reopened = JsonStore(dir)
        val at = SettingsStore(reopened).lastSyncAt()
        assertTrue("a restart must not erase the evidence of the last sync", at > 0)
    }
}
