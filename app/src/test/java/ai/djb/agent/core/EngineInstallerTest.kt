package ai.djb.agent.core

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The installer against real zip files, not mocks.
 *
 * A mocked archive would test the mock's opinion of a zip. The attacks that matter here —
 * traversal entries, undeclared files, a swapped library — are all properties of real
 * bytes, so the test writes real zips and the code unpacks them.
 */
class EngineInstallerTest {

    private lateinit var dir: File
    private lateinit var json: JsonStore
    private lateinit var installer: EngineInstaller

    private val arm64 = listOf("arm64-v8a", "armeabi-v7a")
    private val libName = "lib/arm64-v8a/libllama.so"
    private val libBytes = "pretend native library".toByteArray()

    @Before
    fun setUp() {
        dir = File.createTempFile("engine", "").let {
            it.delete()
            File(it, "state").apply { mkdirs() }
        }
        json = JsonStore(dir)
        installer = EngineInstaller(json)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Builds a zip from name→bytes, with a manifest describing what the caller declares. */
    private fun makeZip(
        entries: Map<String, ByteArray>,
        manifest: JSONObject?,
    ): File {
        val zip = File(dir, "bundle-${System.nanoTime()}.zip")
        ZipOutputStream(zip.outputStream()).use { zos ->
            if (manifest != null) {
                zos.putNextEntry(ZipEntry(EngineBundle.MANIFEST))
                zos.write(manifest.toString().toByteArray())
                zos.closeEntry()
            }
            entries.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return zip
    }

    private fun manifestFor(
        entries: Map<String, ByteArray>,
        version: String = "1.0.0",
        abi: String = "arm64-v8a",
        declare: Map<String, String>? = null,
    ): JSONObject {
        val files = declare ?: entries.mapValues { sha256(it.value) }
        return JSONObject().apply {
            put("version", version)
            put("abi", abi)
            put("files", JSONObject(files as Map<*, *>))
        }
    }

    private fun goodBundle(
        version: String = "1.0.0",
        bytes: ByteArray = libBytes,
    ): File {
        val entries = mapOf(libName to bytes)
        return makeZip(entries, manifestFor(entries, version = version))
    }

    // --- the happy path ---------------------------------------------------------

    @Test
    fun `a valid bundle installs and its library becomes loadable`() {
        val result = installer.installFrom(goodBundle(), arm64)

        assertTrue("expected success: ${result.exceptionOrNull()?.message}", result.isSuccess)
        val state = installer.installed()
        assertEquals("1.0.0", state.version)
        assertNotNull("the live directory must resolve", installer.liveDir())
        assertNotNull("and the library must be there by path", installer.libraryPath(libName))
    }

    @Test
    fun `an upgrade keeps exactly one previous version for rollback`() {
        installer.installFrom(goodBundle(version = "1.0.0"), arm64)
        installer.installFrom(goodBundle(version = "1.1.0"), arm64)

        val state = installer.installed()
        assertEquals("1.1.0", state.version)
        assertEquals("1.0.0", state.previousVersion)
        assertTrue(EngineBundle.rollbackAvailable(state))

        val reverted = installer.rollback()
        assertTrue(reverted.isSuccess)
        assertEquals("1.0.0", installer.installed().version)
    }

    @Test
    fun `installing the same version twice does not make rollback point at itself`() {
        // The subtle bug: replacing a version, then "rolling back" to the same broken build.
        installer.installFrom(goodBundle(version = "1.0.0"), arm64)
        installer.installFrom(goodBundle(version = "1.1.0"), arm64)
        installer.installFrom(goodBundle(version = "1.1.0"), arm64)

        val state = installer.installed()
        assertEquals("1.1.0", state.version)
        assertFalse(
            "rolling back to itself would reinstall what just failed",
            state.previousVersion == state.version,
        )
    }

    @Test
    fun `rollback with nothing to go back to fails instead of pretending`() {
        val result = installer.rollback()
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("لا نسخة سابقة"))
    }

    // --- refusals that must leave the live engine untouched ---------------------

    @Test
    fun `a bundle for the wrong architecture is refused and nothing is installed`() {
        val entries = mapOf(libName to libBytes)
        val zip = makeZip(entries, manifestFor(entries, abi = "x86_64"))

        val result = installer.installFrom(zip, arm64)

        assertTrue(result.isFailure)
        assertNull("nothing may be installed after a refusal", installer.liveDir())
    }

    @Test
    fun `a traversal entry is refused and writes nothing outside`() {
        // The attack: an entry that escapes the install directory.
        val escaped = File(dir, "escaped.so")
        val zip = makeZip(mapOf("lib/../../escaped.so" to libBytes), null)

        val result = installer.installFrom(zip, arm64)

        assertTrue(result.isFailure)
        assertFalse("zip slip must not write outside the install dir", escaped.exists())
        assertNull(installer.liveDir())
    }

    @Test
    fun `a declared file whose bytes were swapped is refused`() {
        val entries = mapOf(libName to libBytes)
        // Declares one hash, ships another — the manifest lies about the contents.
        val manifest = manifestFor(entries, declare = mapOf(libName to sha256("different".toByteArray())))
        val zip = makeZip(entries, manifest)

        val result = installer.installFrom(zip, arm64)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("لا يطابق"))
        assertNull(installer.liveDir())
    }

    @Test
    fun `an undeclared extra library is refused`() {
        // Code the manifest does not mention is code nobody verified.
        val entries = mapOf(libName to libBytes)
        val manifest = manifestFor(entries)
        val zip = makeZip(
            entries + mapOf("lib/arm64-v8a/libextra.so" to "surprise".toByteArray()),
            manifest,
        )

        val result = installer.installFrom(zip, arm64)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("غير معلن"))
        assertNull(installer.liveDir())
    }

    @Test
    fun `a declared file missing from the archive is refused`() {
        val entries = mapOf(libName to libBytes)
        val manifest = manifestFor(
            entries,
            declare = mapOf(
                libName to sha256(libBytes),
                "lib/arm64-v8a/libmissing.so" to sha256("x".toByteArray()),
            ),
        )
        val zip = makeZip(entries, manifest)

        assertTrue(installer.installFrom(zip, arm64).isFailure)
        assertNull(installer.liveDir())
    }

    @Test
    fun `a bundle with no manifest is refused`() {
        val zip = makeZip(mapOf(libName to libBytes), null)
        assertTrue(installer.installFrom(zip, arm64).isFailure)
        assertNull(installer.liveDir())
    }

    @Test
    fun `a failed upgrade leaves the working engine exactly as it was`() {
        // The property that matters most: a bad update must not take down a good install.
        installer.installFrom(goodBundle(version = "1.0.0"), arm64)
        val before = installer.installed()
        val pathBefore = installer.libraryPath(libName)

        val entries = mapOf(libName to "broken".toByteArray())
        val badZip = makeZip(entries, manifestFor(entries, version = "2.0.0", declare = mapOf(libName to sha256("other".toByteArray()))))

        assertTrue(installer.installFrom(badZip, arm64).isFailure)

        assertEquals("the version must not move", before.version, installer.installed().version)
        assertEquals("and the library must still load", pathBefore, installer.libraryPath(libName))
    }

    @Test
    fun `uninstall removes everything and forgets the version`() {
        installer.installFrom(goodBundle(), arm64)
        installer.uninstall()

        assertNull(installer.liveDir())
        assertEquals("", installer.installed().version)
    }

    @Test
    fun `a non-existent file fails without throwing`() {
        val result = installer.installFrom(File(dir, "nope.zip"), arm64)
        assertTrue(result.isFailure)
    }
}
