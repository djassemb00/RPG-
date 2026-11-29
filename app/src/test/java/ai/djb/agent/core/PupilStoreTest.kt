package ai.djb.agent.core

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The persisted half of the mentorship.
 *
 * [MentorshipTest] proves the policy; this proves the policy survives a restart. They are
 * separate on purpose: a correct ladder that forgets its grades on every launch would look
 * perfect in the first file and never promote in real use.
 */
class PupilStoreTest {

    private lateinit var dir: File
    private lateinit var store: PupilStore

    @Before
    fun setUp() {
        dir = File.createTempFile("pupil", "").let {
            it.delete()
            File(it, "state").apply { mkdirs() }
        }
        store = PupilStore(JsonStore(dir))
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun lesson(
        task: String = "أرسل رسالة إلى أحمد",
        plan: String = "افتح الرسائل واكتب إلى أحمد",
        successes: Int = 0,
        failures: Int = 0,
    ) = Mentorship.Lesson(task, plan, listOf("launch_app"), 1_000L, successes, failures)

    @Test
    fun `a fresh install is a student with nothing learned`() {
        assertEquals(Mentorship.Phase.STUDENT, store.phase())
        assertEquals(0, store.lessons().size)
        assertEquals(0, store.progress().lessons)
    }

    @Test
    fun `a lesson survives a restart`() {
        store.learn(lesson())
        // A new instance over the same directory is exactly what a relaunch looks like.
        val reopened = PupilStore(JsonStore(dir))
        assertEquals(1, reopened.lessons().size)
        assertEquals("أرسل رسالة إلى أحمد", reopened.lessons().first().task)
        assertEquals(1, reopened.progress().lessons)
    }

    @Test
    fun `the same task strengthens one lesson instead of piling up duplicates`() {
        store.learn(lesson(successes = 1))
        store.learn(lesson(successes = 1))
        store.learn(lesson(successes = 1))

        val lessons = store.lessons()
        assertEquals("duplicates would compete with each other for the same match", 1, lessons.size)
        assertEquals(3, lessons.first().successes)
    }

    @Test
    fun `a whitespace and diacritic variant of a task merges too`() {
        store.learn(lesson(task = "أرسِل رسالةً إلى أحمد"))
        store.learn(lesson(task = "ارسل رسالة الى احمد"))
        assertEquals("normalisation is what makes merging work on real typing", 1, store.lessons().size)
    }

    @Test
    fun `learning never promotes on its own`() {
        // The single most important property of the whole feature.
        repeat(30) { i -> store.learn(lesson(task = "مهمة رقم $i")) }
        assertEquals(Mentorship.Phase.STUDENT, store.phase())
    }

    @Test
    fun `grades accumulate and the phase follows the evidence`() {
        repeat(12) { i -> store.learn(lesson(task = "مهمة $i")) }
        repeat(8) { store.recordGrading(correct = true) }

        val p = store.progress()
        assertEquals(8, p.confirmed)
        assertTrue("independence should follow the grades", p.earnedIndependence())

        // One rung per *evaluation*, not per grade — and a grade is an evaluation. So the
        // evidence does not crawl the ladder one step per grade: once the bar is met the
        // pupil is at the rung the evidence supports, having passed through the one below
        // it. The no-skipping rule guards a *single* evaluation, which is a different
        // thing, and this test pins the difference so neither is quietly broken.
        assertEquals(Mentorship.Phase.INDEPENDENT, store.phase())

        // A regression detected in one evaluation drops it immediately, however far up it was.
        repeat(6) { store.recordGrading(correct = false) }
        assertEquals(Mentorship.Phase.STUDENT, store.phase())
    }

    @Test
    fun `a failed application is recorded against both the lesson and the pupil`() {
        store.learn(lesson(successes = 2))
        store.recordApplication(store.lessons().first(), ok = false)

        val lessons = store.lessons()
        assertEquals(1, lessons.first().failures)
        assertEquals(1, store.progress().failedApplications)
    }

    @Test
    fun `cap is respected and the weakest lessons are the ones dropped`() {
        // Fill past the cap with a mix: the strong ones must survive the pruning.
        repeat(PupilStore.MAX_LESSONS + 20) { i ->
            store.learn(lesson(task = "مهمة $i", successes = 1))
        }
        store.learn(lesson(task = "المهمة المفضلة", successes = 9))
        store.recordApplication(store.lessons().first { it.task == "المهمة المفضلة" }, ok = true)

        val lessons = store.lessons()
        assertEquals(PupilStore.MAX_LESSONS, lessons.size)
        assertNotNull(
            "the strongest lesson must never be the one pruned",
            lessons.firstOrNull { it.task == "المهمة المفضلة" },
        )
    }

    @Test
    fun `reset returns everything to the beginning`() {
        repeat(5) { i -> store.learn(lesson(task = "مهمة $i")) }
        repeat(10) { store.recordGrading(correct = true) }
        assertTrue(store.phase() != Mentorship.Phase.STUDENT)

        store.reset()

        assertEquals(Mentorship.Phase.STUDENT, store.phase())
        assertEquals(0, store.lessons().size)
        assertEquals(0, store.progress().confirmed)
    }

    @Test
    fun `an unreadable phase file falls back to student rather than crashing`() {
        // Storage can be truncated by a kill mid-write. Guessing "independent" here would
        // hand the pupil latitude it never earned.
        java.io.File(dir, "pupil_phase.json").writeText("{ not json at all")
        assertEquals(Mentorship.Phase.STUDENT, PupilStore(JsonStore(dir)).phase())
    }
}
