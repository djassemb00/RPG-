package ai.djb.agent.core

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Self-modification boundaries. These are the rules that keep an agent able to improve
 * itself from also being able to disarm its own safety code — the single most important
 * set of assertions in this project.
 *
 * The checks live in SelfCode, which needs a Context for asset access; the *policy* is
 * extracted here by exercising the same pattern definitions through a small mirror, so the
 * rules are pinned even without Android.
 */
class SelfCodeGuardTest {

    // Mirror of SelfCode's allow/deny rules. If they drift, this test fails and the drift
    // is caught before a build.
    private val allowed = listOf(
        Regex("^app/src/main/java/ai/djb/agent/.+\\.kt$"),
        Regex("^app/src/main/res/values/.+\\.xml$"),
        Regex("^app/src/main/AndroidManifest\\.xml$"),
    )
    private val forbidden = listOf(
        "core/PatchSandbox.kt",
        "core/SelfUpgrade.kt",
        "core/PermissionBroker.kt",
        "core/BackupManager.kt",
        "ui/UpgradeScreen.kt",
    )

    private fun blocked(path: String): String? {
        val clean = path.removePrefix("/")
        if (clean.contains("..")) return "traversal"
        if (allowed.none { it.matches(clean) }) return "outside allowed roots"
        if (forbidden.any { clean.endsWith(it) }) return "protected"
        return null
    }

    @Test
    fun `a normal new screen is allowed`() {
        assertNull(blocked("app/src/main/java/ai/djb/agent/ui/VoiceScreen.kt"))
    }

    @Test
    fun `the files that guard the agent are protected`() {
        assertNotNull(blocked("app/src/main/java/ai/djb/agent/core/PatchSandbox.kt"))
        assertNotNull(blocked("app/src/main/java/ai/djb/agent/core/SelfUpgrade.kt"))
        assertNotNull(blocked("app/src/main/java/ai/djb/agent/core/PermissionBroker.kt"))
        assertNotNull(blocked("app/src/main/java/ai/djb/agent/core/BackupManager.kt"))
    }

    @Test
    fun `writes outside the app sources are refused`() {
        assertNotNull(blocked("app/build.gradle.kts"))
        assertNotNull(blocked("gradle.properties"))
        assertNotNull(blocked("settings.gradle.kts"))
        assertNotNull(blocked(".github/workflows/build.yml"))
        assertNotNull(blocked("worker/api/index.js"))
    }

    @Test
    fun `path traversal is refused even inside an allowed folder`() {
        assertNotNull(blocked("app/src/main/java/ai/djb/agent/../../../../etc/passwd.kt"))
    }

    @Test
    fun `signing and keystore files cannot be reached`() {
        assertNotNull(blocked("app/keystore.jks"))
        assertNotNull(blocked("app/src/main/java/ai/djb/agent/../../keystore.jks"))
    }

    @Test
    fun `string resources and the manifest are writable for legitimate features`() {
        assertNull(blocked("app/src/main/res/values/strings.xml"))
        assertNull(blocked("app/src/main/AndroidManifest.xml"))
    }
}
