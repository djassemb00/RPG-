package ai.djb.agent.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Why a new build sometimes refuses to install over the old one.
 *
 * The cause is never the APK being "newer"; it is the two builds not being the same app.
 * Android identifies an app by package name *and* signing certificate, and it compares
 * versionCode to decide whether a download is an upgrade at all. Both were wrong here, and
 * both failures look identical to a user: "uninstall the old version first".
 *
 * These tests read the real build files. A unit test that passed while the workflow quietly
 * went back to `assembleDebug` would be worse than no test, so the check is on the files
 * that decide the outcome.
 */
class AppIdentityTest {

    /** Walk up from the test working directory until the repo root is found. */
    private fun root(): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "app/build.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("repo root not found")
    }

    private fun gradle(): String = File(root(), "app/build.gradle.kts").readText()

    private fun workflow(): String = File(root(), ".github/workflows/build.yml").readText()

    /** Gradle source with `//` comments removed, so a comment cannot fail its own rule. */
    private fun gradleCode(): String =
        gradle().lineSequence()
            .filterNot { it.trim().startsWith("//") }
            .joinToString("\n")

    @Test
    fun `the debug and release builds are the same app`() {
        // applicationIdSuffix = ".debug" makes the debug build a DIFFERENT package. Two
        // icons, no upgrade path between them, and the installer is right to refuse.
        assertFalse(
            "a debug suffix splits the app in two; every build must share one package",
            gradleCode().contains("applicationIdSuffix"),
        )
        assertTrue("the package name must still be declared", gradleCode().contains("applicationId = \"ai.djb.agent\""))
    }

    @Test
    fun `both build types use the same stable signing key`() {
        val text = gradle()
        assertTrue("a sideload key must be defined", text.contains("signingConfigs"))
        assertTrue(
            "the release build must be signed with it",
            text.contains("signingConfig = signingConfigs.getByName(\"sideload\")"),
        )
        // Two occurrences: one in release, one in debug. Fewer means a build type fell back
        // to the default debug key, which is regenerated per machine.
        val uses = Regex("signingConfig = signingConfigs.getByName\\(\"sideload\"\\)")
            .findAll(text).count()
        assertEquals("both build types must be signed the same way", 2, uses)
    }

    @Test
    fun `the key is present and is the documented one`() {
        val key = File(root(), "keystore/djb-sideload.p12")
        assertTrue("the sideload keystore must be committed, or CI invents a new one", key.isFile)
        assertTrue("and it must not be an empty placeholder", key.length() > 1000)

        val readme = File(root(), "keystore/README.md").readText()
        assertTrue(
            "the fingerprint must be documented so a device can be checked against it",
            readme.contains("SHA-256"),
        )
    }

    @Test
    fun `no workflow publishes an APK that is not the signed release`() {
        // This is what produced "the package conflicts with an existing one" AFTER the key
        // was fixed: the self-build workflow still built the debug variant and uploaded it
        // to the same release the user downloads from, overwriting the signed APK with one
        // signed by a per-runner throwaway key. Two workflows, one download URL.
        val workflows = File(root(), ".github/workflows").listFiles()
            ?.filter { it.extension == "yml" } ?: emptyList()
        assertTrue("workflows must exist", workflows.isNotEmpty())

        workflows.forEach { file ->
            val text = file.readText()
            val publishes = text.contains("gh release upload") || text.contains("gh release create")
            if (!publishes) return@forEach

            assertFalse(
                "${file.name} publishes an APK but builds the debug variant — the published " +
                    "APK would carry a throwaway signature and no installed copy could be updated",
                text.contains("assembleDebug"),
            )
            assertFalse(
                "${file.name} uploads from the debug output directory",
                text.contains("outputs/apk/debug"),
            )
        }
    }

    @Test
    fun `the self-build workflow does not rewrite the version fields`() {
        // It used to bump versionCode/versionName as literals, fighting the environment
        // stamping. Two writers for one field means whichever runs last wins, and a
        // versionCode that goes backwards is unrecoverable for an installed app.
        val self = File(root(), ".github/workflows/self-build.yml").readText()
        assertFalse(
            "self-build must not write versionCode itself",
            self.contains("versionCode = \\d+") || self.contains("re.sub(r\"versionCode"),
        )
        assertTrue(
            "and it must be stamped by the environment like the main build",
            self.contains("VERSION_CODE:"),
        )
    }

    @Test
    fun `the keystore password in gradle is the one the keystore actually opens with`() {
        // This cost a CI run: the .p12 was created with one password and build.gradle named
        // another, so signing failed with "keystore password was incorrect" two minutes into
        // the build. The keystore is committed, so its password is knowable here — checking
        // it in a test is cheaper than checking it in CI.
        val text = gradleCode()
        val declared = Regex("""storePassword = "([^"]*)"""")
            .findAll(text)
            .map { it.groupValues[1] }
            // The env-var form resolves to empty in a plain JVM test; skip it.
            .filter { it.isNotBlank() }
            .toList()
        assertTrue("a local keystore password must be declared", declared.isNotEmpty())

        val key = File(root(), "keystore/djb-sideload.p12")
        assertTrue(key.isFile)

        try {
            val store = java.security.KeyStore.getInstance("PKCS12")
            key.inputStream().use { store.load(it, declared.first().toCharArray()) }
            assertNotNull(
                "the alias named in gradle must exist in the keystore",
                store.getKey("djb", declared.first().toCharArray()),
            )
        } catch (e: java.io.IOException) {
            throw AssertionError(
                "the keystore does not open with the password declared in build.gradle " +
                    "(${declared.first()}). Signing would fail with 'keystore password was " +
                    "incorrect'. Details: ${e.message}"
            )
        }
    }

    @Test
    fun `the version code is supplied, never hard-coded`() {
        val text = gradle()
        assertTrue(
            "a fixed versionCode makes every download the same build to Android",
            text.contains("System.getenv(\"VERSION_CODE\")"),
        )
        assertTrue(
            "and the name must move too, or the owner cannot tell builds apart",
            text.contains("System.getenv(\"VERSION_NAME\")"),
        )
    }

    @Test
    fun `CI stamps a version that always increases`() {
        val text = workflow()
        // The dollar is escaped: unescaped, Kotlin reads $CODE as a template for a
        // variable that does not exist here, and the test fails to compile rather than fail.
        assertTrue("the workflow must set a version code", text.contains("VERSION_CODE=\$CODE"))
        // The run number is monotonic across every run; a hand-edited number is not, and a
        // versionCode that goes backwards is the one failure Android cannot recover from.
        assertTrue(
            "the version must come from the run number, not a checked-in constant",
            text.contains("CODE=\"\${{ github.run_number }}\""),
        )
    }

    @Test
    fun `CI publishes a signed release, not a debug build`() {
        val text = workflow()
        assertTrue(
            "assembleDebug produces a throwaway signature; the published APK must be release",
            text.contains("assembleRelease"),
        )
        assertFalse(
            "the workflow must not build the debug variant any more",
            text.contains("assembleDebug"),
        )
        assertFalse(
            "and must not upload from the debug output directory",
            text.contains("outputs/apk/debug"),
        )
    }

    @Test
    fun `CI verifies the signature and fails loudly if it changed`() {
        val text = workflow()
        // The invocation spans two lines, so the check looks for flags rather than assuming
        // check looks for the flag rather than assuming the call fits on one line.
        assertTrue(
            "a silent reversion to a debug key is exactly the bug this guards",
            text.contains("--print-certs"),
        )
        assertTrue(
            "the signature tool must actually be located",
            text.contains("apksigner"),
        )
        // The digest may be written colon-separated or as bare lower-case hex; compare on
        // the hex only, so a formatting choice never fails the test that guards the key.
        val expected = "cea9f04ca68fcdd417a2e3a22f7c3549c3574eccf24901eb7fe86a9f6b391bb6"
        val normalised = text.lowercase().replace(":", "")
        assertTrue(
            "and the documented fingerprint must be checked, not just printed",
            normalised.contains(expected),
        )
    }
}
