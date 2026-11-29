package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules that decide whether a 1GB executable file is allowed onto someone's phone.
 *
 * Every one of these is a refusal path, which is why they are tested rather than reviewed:
 * a refusal that quietly allows is invisible until the day it matters.
 */
class LocalModelTest {

    private val gb = 1024L * 1024 * 1024

    // --- what can run here ------------------------------------------------------

    @Test
    fun `a mid-range phone can hold a small model but not a large one`() {
        // 8GB total, 20GB free: the phone this was built for.
        val picked = LocalModel.bestFor(totalRamBytes = 8 * gb, freeDiskBytes = 20 * gb)
        assertNotNull("an 8GB phone must fit at least one model", picked)
        assertTrue("and not the 3B one", picked!!.params < 3_000_000_000L)
    }

    @Test
    fun `an 8GB phone is not offered a model that will get the app killed`() {
        // The exact phone this build targets. A 3B model at ~4.8GB peak on a device where
        // the app can realistically hold ~3.6GB looks fine if you count total RAM and dies
        // in the background if you don't.
        val picked = LocalModel.bestFor(totalRamBytes = 8 * gb, freeDiskBytes = 20 * gb)!!
        assertTrue(
            "picked ${picked.label} at ${picked.peakRamBytes / gb}GB peak",
            picked.peakRamBytes <= LocalModel.usableRam(8 * gb),
        )
        assertTrue("and the 3B model must be refused outright", !LocalModel.fits(
            LocalModel.byId("llama-3.2-3b-instruct-q4")!!,
            totalRamBytes = 8 * gb,
            freeDiskBytes = 20 * gb,
        ))
    }

    @Test
    fun `a phone that cannot hold even the smallest model gets nothing`() {
        assertNull(LocalModel.bestFor(totalRamBytes = 1 * gb, freeDiskBytes = 20 * gb))
    }

    @Test
    fun `memory and disk are separate walls`() {
        val big = LocalModel.byId("llama-3.2-3b-instruct-q4")!!

        // Plenty of RAM, no disk: fails, and for the disk reason.
        assertFalse(LocalModel.fits(big, totalRamBytes = 12 * gb, freeDiskBytes = 1 * gb))
        // Plenty of disk, no RAM: also fails, and the reason is memory.
        assertFalse(LocalModel.fits(big, totalRamBytes = 2 * gb, freeDiskBytes = 100 * gb))
    }

    @Test
    fun `the refusal names the wall the owner can address`() {
        val big = LocalModel.byId("llama-3.2-3b-instruct-q4")!!

        val ramShort = LocalModel.whyNot(big, totalRamBytes = 2 * gb, freeDiskBytes = 100 * gb)
        assertTrue("must talk about memory: $ramShort", ramShort.contains("ذاكرة"))

        val diskShort = LocalModel.whyNot(big, totalRamBytes = 12 * gb, freeDiskBytes = 1 * gb)
        assertTrue("must talk about space: $diskShort", diskShort.contains("مساحة"))
    }

    @Test
    fun `an app never gets the whole phone's memory`() {
        // Android kills the app long before total RAM is exhausted, so a model that needs
        // more than a fraction of the total must be refused even though the number "fits".
        val model = LocalModel.Size("test", "t", bytes = 100, peakRamBytes = 5 * gb)
        assertFalse(
            "5GB peak on an 8GB phone is a kill waiting to happen",
            LocalModel.fits(model, totalRamBytes = 8 * gb, freeDiskBytes = 100 * gb),
        )
    }

    @Test
    fun `the biggest model that fits is chosen, not the first`() {
        val small = LocalModel.byId("gemma-3-1b-it-q4")!!
        val llama = LocalModel.byId("llama-3.2-3b-instruct-q4")!!
        assertTrue("the catalog must actually span sizes", llama.params > small.params)

        val onBigPhone = LocalModel.bestFor(totalRamBytes = 16 * gb, freeDiskBytes = 100 * gb)
        assertEquals(llama.id, onBigPhone!!.id)
    }

    @Test
    fun `a download must leave room for the merge, not just the file`() {
        val model = LocalModel.catalog.first()
        assertTrue(
            "required space must exceed the file: a partial download must not fill the disk",
            LocalModel.requiredDisk(model) > model.bytes,
        )
    }

    // --- where a model may come from --------------------------------------------

    @Test
    fun `plain http is refused even from an acceptable host`() {
        // The file is parsed by native code. On-path replacement is the whole attack.
        assertEquals(
            LocalModel.Origin.UNKNOWN,
            LocalModel.originOf("http://huggingface.co/model.gguf"),
        )
    }

    @Test
    fun `a bare address or an unknown host is refused`() {
        listOf(
            "https://192.168.1.10/model.gguf",
            "https://localhost:8080/model.gguf",
            "https://my-models.freehost.example/model.gguf",
            "https://bit.ly/abc",
            "",
        ).forEach {
            assertEquals("$it must be refused", LocalModel.Origin.UNKNOWN, LocalModel.originOf(it))
        }
    }

    @Test
    fun `official and hub sources are recognised`() {
        assertEquals(
            LocalModel.Origin.HUB,
            LocalModel.originOf("https://huggingface.co/google/gemma-3-1b-it/resolve/main/x.gguf"),
        )
        assertEquals(
            LocalModel.Origin.OFFICIAL,
            LocalModel.originOf("https://storage.googleapis.com/ai-edge/gemma.task"),
        )
    }

    @Test
    fun `a lookalike domain does not pass as the real one`() {
        // The classic bypass: huggingface.co.evil.example and evil-huggingface.co.
        listOf(
            "https://huggingface.co.evil.example/model.gguf",
            "https://evil-huggingface.co/model.gguf",
            "https://notgoogleapis.com/model.gguf",
        ).forEach {
            assertEquals("$it is not Hugging Face", LocalModel.Origin.UNKNOWN, LocalModel.originOf(it))
        }
    }

    // --- whether a file may be loaded -------------------------------------------

    @Test
    fun `a correct checksum from an acceptable source is loaded`() {
        val hash = "a".repeat(64)
        assertTrue(LocalModel.acceptable(LocalModel.Origin.HUB, hash, hash))
        assertTrue(
            "case must not matter",
            LocalModel.acceptable(LocalModel.Origin.OFFICIAL, hash, hash.uppercase()),
        )
    }

    @Test
    fun `a different file is refused even when the download succeeded`() {
        // The failure mode is not truncation, it is a valid file that is not the one asked
        // for. "It downloaded completely" is not verification.
        assertFalse(
            LocalModel.acceptable(LocalModel.Origin.HUB, "a".repeat(64), "b".repeat(64)),
        )
    }

    @Test
    fun `an empty checksum is refused, never treated as no constraint`() {
        assertFalse(LocalModel.acceptable(LocalModel.Origin.HUB, "", ""))
        assertFalse(LocalModel.acceptable(LocalModel.Origin.HUB, "", "a".repeat(64)))
        assertFalse(
            "a short digest is not a digest",
            LocalModel.acceptable(LocalModel.Origin.HUB, "abc", "abc"),
        )
    }

    @Test
    fun `a perfect checksum cannot rescue an untrusted source`() {
        val hash = "c".repeat(64)
        assertFalse(LocalModel.acceptable(LocalModel.Origin.UNKNOWN, hash, hash))
    }

    // --- when it may answer -----------------------------------------------------

    @Test
    fun `a provider still answers for a student with a model installed`() {
        // Weights do not shortcut the ladder. A model that has not earned independence is
        // still a student, exactly like the distilled memory.
        listOf(Mentorship.Phase.STUDENT, Mentorship.Phase.APPRENTICE).forEach { phase ->
            assertFalse(
                "$phase must not answer locally",
                LocalModel.shouldAnswerLocally(
                    enabled = true, modelReady = true, phase = phase, hasMatch = true,
                ),
            )
        }
    }

    @Test
    fun `an independent pupil answers locally only for what it was taught`() {
        assertTrue(
            LocalModel.shouldAnswerLocally(
                enabled = true, modelReady = true,
                phase = Mentorship.Phase.INDEPENDENT, hasMatch = true,
            ),
        )
        assertFalse(
            "new weights are not a licence to guess",
            LocalModel.shouldAnswerLocally(
                enabled = true, modelReady = true,
                phase = Mentorship.Phase.INDEPENDENT, hasMatch = false,
            ),
        )
    }

    @Test
    fun `nothing answers locally when the switch is off or the model is missing`() {
        assertFalse(
            LocalModel.shouldAnswerLocally(
                enabled = false, modelReady = true,
                phase = Mentorship.Phase.MATURE, hasMatch = true,
            ),
        )
        assertFalse(
            LocalModel.shouldAnswerLocally(
                enabled = true, modelReady = false,
                phase = Mentorship.Phase.MATURE, hasMatch = true,
            ),
        )
    }

    // --- the runtime seam -------------------------------------------------------

    @Test
    fun `the absent runtime refuses honestly instead of pretending`() {
        val absent = LocalRuntime.Absent()
        assertFalse(absent.available())
        assertNull(absent.loaded())
        assertTrue(absent.load(LocalModel.catalog.first(), "/tmp/x.gguf").isFailure)
        assertTrue(LocalRuntime.Absent.notInstalledNote.contains("غير مثبّت"))
    }

    @Test
    fun `the honesty note says training does not happen on the phone`() {
        // If this sentence ever weakens, the whole claim becomes a lie.
        assertTrue(LocalModel.honestyNote.contains("لا يحدث على الهاتف"))
        assertTrue(LocalModel.honestyNote.contains("GPU"))
    }
}
