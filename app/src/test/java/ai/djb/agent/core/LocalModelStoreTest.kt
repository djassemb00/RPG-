package ai.djb.agent.core

import java.io.File
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The file half of the local model: what is on disk, and whether it is what it claims.
 *
 * The interesting cases are all failure cases, because success is the one path a user
 * reports and every other path silently produces a broken model.
 */
class LocalModelStoreTest {

    private lateinit var dir: File
    private lateinit var json: JsonStore
    private lateinit var store: LocalModelStore

    @Before
    fun setUp() {
        dir = File.createTempFile("models", "").let {
            it.delete()
            File(it, "state").apply { mkdirs() }
        }
        json = JsonStore(dir)
        store = LocalModelStore(json)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Writes a fake weights file and returns its real hash. */
    private fun writeFile(id: String, content: String = "weights"): String {
        val f = LocalModelStore.fileFor(json, id)
        f.parentFile?.mkdirs()
        f.writeText(content)
        return sha256(content.toByteArray())
    }

    @Test
    fun `a fresh install has nothing and says so`() {
        assertEquals("", store.state().modelId)
        assertNull(store.installed())
        assertFalse(store.verify())

        val why = store.verifyDetailed().exceptionOrNull()?.message.orEmpty()
        assertTrue("must explain that nothing is chosen yet: $why", why.isNotBlank())
    }

    @Test
    fun `choosing a model records it without claiming it is installed`() {
        store.choose("gemma-3-1b-it-q4", "a".repeat(64))

        assertEquals("gemma-3-1b-it-q4", store.state().modelId)
        assertNull("a choice is not a download", store.installed())
        assertFalse(store.verify())
    }

    @Test
    fun `a file that matches its recorded hash verifies`() {
        store.choose("gemma-3-1b-it-q4", "")
        val hash = writeFile("gemma-3-1b-it-q4")
        store.choose("gemma-3-1b-it-q4", hash)

        assertTrue(store.verifyDetailed().isSuccess)
        assertNotNull(store.installed())
    }

    @Test
    fun `a file with no recorded hash is refused, not trusted`() {
        // The dangerous default: "no expected value" must never mean "no constraint".
        writeFile("gemma-3-1b-it-q4")
        store.choose("gemma-3-1b-it-q4", "")

        assertFalse(store.verify())
        val why = store.verifyDetailed().exceptionOrNull()?.message.orEmpty()
        assertTrue("must demand a fingerprint: $why", why.contains("بصمة"))
    }

    @Test
    fun `a file replaced after it was verified stops verifying`() {
        // The reason verification runs on every load rather than once at download: the bytes
        // on disk are not immutable, and a model that was good yesterday is not evidence
        // about the file sitting there today.
        store.choose("gemma-3-1b-it-q4", "")
        val good = writeFile("gemma-3-1b-it-q4", "the real weights")
        store.choose("gemma-3-1b-it-q4", good)
        assertTrue(store.verify())
        store.noteVerified()

        // Something replaced it.
        LocalModelStore.fileFor(json, "gemma-3-1b-it-q4").writeText("something else entirely")

        assertFalse("a recorded verification must not survive a changed file", store.verify())
    }

    @Test
    fun `a mismatched hash is reported as corruption, not as a missing download`() {
        store.choose("gemma-3-1b-it-q4", "b".repeat(64))
        writeFile("gemma-3-1b-it-q4", "not what was expected")

        val why = store.verifyDetailed().exceptionOrNull()?.message.orEmpty()
        assertTrue("must say the file does not match: $why", why.contains("لا يطابق"))
    }

    @Test
    fun `a short or malformed hash is refused even if it matches the file`() {
        store.choose("gemma-3-1b-it-q4", "")
        val hash = writeFile("gemma-3-1b-it-q4")
        store.choose("gemma-3-1b-it-q4", hash.take(10))

        assertFalse("ten characters is not a fingerprint", store.verify())
    }

    @Test
    fun `deleting the file keeps the choice so a re-download is not a re-decision`() {
        store.choose("gemma-3-1b-it-q4", "")
        val hash = writeFile("gemma-3-1b-it-q4")
        store.choose("gemma-3-1b-it-q4", hash)

        store.deleteFile()

        assertNull(store.installed())
        assertEquals("the choice survives, the bytes do not", "gemma-3-1b-it-q4", store.state().modelId)
        assertEquals("and the old verification is cleared", 0, store.state().verifiedAt)
    }

    @Test
    fun `an unknown model id never resolves to a file`() {
        store.choose("a-model-that-does-not-exist", "c".repeat(64))
        assertNull(store.installed())
        assertFalse(store.verify())
    }

    @Test
    fun `the last error is kept for the owner to read`() {
        store.noteError("انقطع التحميل عند 40%")
        assertEquals("انقطع التحميل عند 40%", store.state().lastError)

        // A successful verification does not erase history the owner might need.
        store.choose("gemma-3-1b-it-q4", "")
        assertTrue("choosing clears the stale error", store.state().lastError.isBlank())
    }
}
