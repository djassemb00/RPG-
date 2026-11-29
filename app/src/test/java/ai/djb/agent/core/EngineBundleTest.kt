package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules guarding a downloaded native library — code that runs with the app's own
 * permissions. Every case here is a refusal, which is why none of them is left to review.
 */
class EngineBundleTest {

    private val arm64 = listOf("arm64-v8a", "armeabi-v7a")
    private val validHash = "a".repeat(64)

    private fun manifest(
        version: String = "1.0.0",
        abi: String = "arm64-v8a",
        files: Map<String, String> = mapOf("lib/arm64-v8a/libllama.so" to validHash),
    ) = EngineBundle.Manifest(version, abi, files)

    // --- where it may come from -------------------------------------------------

    @Test
    fun `only github releases are accepted`() {
        assertNull(EngineBundle.originAllowed("https://github.com/o/r/releases/download/v1/e.zip"))
        assertNull(
            EngineBundle.originAllowed("https://objects.githubusercontent.com/x/y.zip"),
        )
        listOf(
            "https://evil.example/e.zip",
            "http://github.com/o/r/e.zip",
            "",
            "https://github.com.evil.example/e.zip",
        ).forEach {
            assertNotNull("$it must be refused", EngineBundle.originAllowed(it))
        }
    }

    @Test
    fun `a nearby domain is not github`() {
        // The bypass people actually try: prefixing the real name.
        listOf(
            "https://mygithub.com/x.zip",
            "https://github.com.evil.io/x.zip",
        ).forEach {
            assertNotNull("$it is not GitHub", EngineBundle.originAllowed(it))
        }
    }

    // --- architecture -----------------------------------------------------------

    @Test
    fun `a bundle for another architecture is refused before downloading`() {
        assertFalse(EngineBundle.abiMatches("x86_64", arm64))
        assertFalse(EngineBundle.abiMatches("mips", arm64))
        assertFalse(EngineBundle.abiMatches("", arm64))
        assertTrue(EngineBundle.abiMatches("arm64-v8a", arm64))
    }

    @Test
    fun `an abi the device does not report is refused even if plausible`() {
        // armeabi-v7a is supported by the app but this particular phone does not report it.
        assertFalse(EngineBundle.abiMatches("armeabi-v7a", listOf("arm64-v8a")))
    }

    // --- zip entries ------------------------------------------------------------

    @Test
    fun `a library entry is allowed`() {
        assertNull(EngineBundle.entryAllowed("lib/arm64-v8a/libllama.so"))
        assertNull(EngineBundle.entryAllowed(EngineBundle.MANIFEST))
    }

    @Test
    fun `path traversal is refused in every form it takes`() {
        listOf(
            "../libllama.so",
            "lib/../../etc/passwd",
            "lib/arm64-v8a/../../../x.so",
            "/lib/arm64-v8a/lib.so",
            "\\lib\\x.so",
            "lib\\..\\x.so",
            "C:/lib/x.so",
            "lib/./x.so",
        ).forEach {
            assertNotNull("$it must be refused", EngineBundle.entryAllowed(it))
        }
    }

    @Test
    fun `anything that is not a library or the manifest is refused`() {
        listOf(
            "lib/arm64-v8a/libllama.so.txt",
            "assets/model.gguf",
            "classes.dex",
            "lib/arm64-v8a/libllama.a",
            "manifest.json.bak",
            "",
        ).forEach {
            assertNotNull("$it has no business in an engine bundle", EngineBundle.entryAllowed(it))
        }
    }

    @Test
    fun `a nul byte in a name is refused`() {
        // Truncation attack: the check sees one name, the filesystem sees another.
        assertNotNull(EngineBundle.entryAllowed("lib/x.so\u0000.png"))
    }

    // --- the manifest -----------------------------------------------------------

    @Test
    fun `a valid manifest passes`() {
        assertNull(EngineBundle.manifestProblem(manifest(), arm64))
    }

    @Test
    fun `a missing or unreadable manifest is refused`() {
        assertNotNull(EngineBundle.manifestProblem(null, arm64))
    }

    @Test
    fun `a manifest for the wrong abi is refused with the phone's own abis named`() {
        val why = EngineBundle.manifestProblem(manifest(abi = "x86_64"), arm64).orEmpty()
        assertTrue("must name the mismatch: $why", why.contains("x86_64"))
        assertTrue("must name what the phone has: $why", why.contains("arm64-v8a"))
    }

    @Test
    fun `a manifest declaring an unsafe entry is refused`() {
        val bad = manifest(files = mapOf("../evil.so" to validHash))
        assertNotNull(EngineBundle.manifestProblem(bad, arm64))
    }

    @Test
    fun `a manifest with no files cannot be verified and is refused`() {
        assertNotNull(EngineBundle.manifestProblem(manifest(files = emptyMap()), arm64))
    }

    @Test
    fun `a manifest with an empty version is refused`() {
        assertNotNull(EngineBundle.manifestProblem(manifest(version = ""), arm64))
    }

    // --- hashes -----------------------------------------------------------------

    @Test
    fun `hashes must be real hashes, not placeholders`() {
        assertTrue(EngineBundle.hashesWellFormed(manifest()))
        assertFalse(
            "an empty hash would verify trivially",
            EngineBundle.hashesWellFormed(manifest(files = mapOf("lib/a.so" to ""))),
        )
        assertFalse(EngineBundle.hashesWellFormed(manifest(files = mapOf("lib/a.so" to "abc"))))
        assertFalse(
            "non-hex characters are not a digest",
            EngineBundle.hashesWellFormed(manifest(files = mapOf("lib/a.so" to "z".repeat(64)))),
        )
    }

    @Test
    fun `a mismatched entry is caught`() {
        assertTrue(EngineBundle.fileMatches(validHash, validHash.uppercase()))
        assertFalse(EngineBundle.fileMatches(validHash, "b".repeat(64)))
        assertFalse("an empty declaration matches nothing", EngineBundle.fileMatches("", ""))
    }

    // --- versions and rollback --------------------------------------------------

    @Test
    fun `version comparison is numeric, not alphabetical`() {
        // The classic way an update nobody receives: "1.10.0" < "1.9.0" as strings.
        assertTrue(EngineBundle.isNewer("1.10.0", "1.9.0"))
        assertTrue(EngineBundle.isNewer("2.0.0", "1.99.99"))
        assertFalse(EngineBundle.isNewer("1.9.0", "1.10.0"))
        assertFalse("same version is not newer", EngineBundle.isNewer("1.0.0", "1.0.0"))
        assertTrue("nothing installed means anything is newer", EngineBundle.isNewer("0.1.0", ""))
    }

    @Test
    fun `rollback exists only when a previous version was kept`() {
        assertFalse(EngineBundle.rollbackAvailable(EngineBundle.Installed()))
        assertFalse(
            EngineBundle.rollbackAvailable(EngineBundle.Installed(version = "1.0.0", dir = "v1"))
        )
        assertTrue(
            EngineBundle.rollbackAvailable(
                EngineBundle.Installed(
                    version = "1.1.0", dir = "v11",
                    previousVersion = "1.0.0", previousDir = "v10",
                )
            )
        )
    }

    @Test
    fun `installed state survives a round trip through json`() {
        val original = EngineBundle.Installed(
            version = "1.2.0", dir = "v120",
            previousVersion = "1.1.0", previousDir = "v110",
            installedAt = 42L,
        )
        assertEquals(original, EngineBundle.Installed.fromJson(original.toJson()))
    }

    @Test
    fun `manifest survives a round trip through json`() {
        val original = manifest()
        val restored = EngineBundle.Manifest.fromJson(original.toJson())
        assertEquals(original.version, restored?.version)
        assertEquals(original.abi, restored?.abi)
        assertEquals(original.files, restored?.files)
    }

    @Test
    fun `a corrupt manifest returns null instead of a half-built object`() {
        assertNull(EngineBundle.Manifest.fromJson(org.json.JSONObject()))
        assertNull(
            EngineBundle.Manifest.fromJson(
                org.json.JSONObject().put("version", "1").put("abi", "arm64-v8a")
            )
        )
    }
}
