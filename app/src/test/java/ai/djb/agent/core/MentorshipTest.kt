package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the teacher→pupil relationship.
 *
 * The failure mode this file exists to prevent is the most tempting one in the whole
 * project: an app that *sounds* like it learned. Accumulating lessons is easy; accumulating
 * **correct** lessons is the only thing that earns independence. So every rung here is
 * gated on graded evidence, and the tests are written to try to promote the pupil without
 * any.
 */
class MentorshipTest {

    private fun lesson(
        task: String = "أرسل رسالة إلى أحمد",
        plan: String = "افتح الرسائل، اكتب إلى أحمد، أرسل",
        tools: List<String> = listOf("launch_app", "write_text"),
        successes: Int = 0,
        failures: Int = 0,
        createdAt: Long = 0,
    ) = Mentorship.Lesson(task, plan, tools, createdAt, successes, failures)

    private fun progress(
        lessons: Int = 0,
        answeredAlone: Int = 0,
        confirmed: Int = 0,
        corrected: Int = 0,
        failedApplications: Int = 0,
    ) = Mentorship.Progress(lessons, answeredAlone, confirmed, corrected, failedApplications)

    // --- honesty about what "learning" means -----------------------------------

    @Test
    fun `the honesty note refuses to claim on-device training`() {
        val note = Mentorship.honestyNote
        assertTrue("it must say what it is not", note.contains("ليس تدريبًا عصبيًا"))
        assertTrue("it must say what it is instead", note.contains("خطة قابلة لإعادة الاستخدام"))
        assertTrue("it must admit the limit", note.contains("محدود"))
    }

    // --- normalisation: real Arabic typing -------------------------------------

    @Test
    fun `diacritics and tatweel do not break matching`() {
        val a = Mentorship.normalise("أرسِل رسالةً إلى أحمد")
        val b = Mentorship.normalise("ارسل رسالة الى احمد")
        // Alef variants are not stripped here, so the comparison is about diacritics only.
        assertFalse("diacritics must vanish", a.contains("\u064E"))
        assertFalse(a.contains("\u0640"))
        assertTrue("the words must survive", a.contains("رسالة"))
        assertTrue(b.contains("رسالة"))
    }

    @Test
    fun `punctuation and casing are neutralised`() {
        assertEquals("open the app now", Mentorship.normalise("Open, the APP — now!"))
    }

    // --- matching ---------------------------------------------------------------

    @Test
    fun `an identical task scores full marks`() {
        val score = Mentorship.matchScore(lesson(task = "أرسل رسالة إلى أحمد"), "أرسل رسالة إلى أحمد")
        assertEquals(100, score)
    }

    @Test
    fun `an unrelated task scores zero`() {
        assertEquals(0, Mentorship.matchScore(lesson(task = "أرسل رسالة إلى أحمد"), "كم نسبة البطارية"))
    }

    @Test
    fun `a partial overlap scores in between`() {
        val score = Mentorship.matchScore(
            lesson(task = "أرسل رسالة إلى أحمد"),
            "أرسل رسالة إلى سارة",
        )
        assertTrue("expected a middle score, got $score", score in 1..99)
    }

    @Test
    fun `a lesson that failed is trusted less but not forgotten`() {
        val good = lesson(successes = 3)
        val bad = lesson(successes = 3, failures = 1)
        val task = "أرسل رسالة إلى أحمد"
        assertTrue(
            "a failure must lower the match score",
            Mentorship.matchScore(bad, task) < Mentorship.matchScore(good, task),
        )
        assertTrue("but it must not be discarded outright", Mentorship.matchScore(bad, task) > 0)
    }

    @Test
    fun `the best match is chosen, not the first`() {
        val lessons = listOf(
            lesson(task = "افتح الكاميرا"),
            lesson(task = "أرسل رسالة إلى أحمد"),
        )
        val best = Mentorship.bestMatch(lessons, "أرسل رسالة إلى أحمد")
        assertEquals("أرسل رسالة إلى أحمد", best?.task)
    }

    @Test
    fun `no match is returned rather than a bad one`() {
        val lessons = listOf(lesson(task = "افتح الكاميرا"))
        assertNull(Mentorship.bestMatch(lessons, "كم نسبة البطارية"))
    }

    // --- the ladder: independence must be earned ------------------------------

    @Test
    fun `a fresh pupil is a student`() {
        assertEquals(Mentorship.Phase.STUDENT, Mentorship.phaseFor(progress()))
    }

    @Test
    fun `lessons alone never promote`() {
        // The tempting shortcut: counting what it stored instead of what it got right.
        val p = progress(lessons = 100, confirmed = 0, corrected = 0)
        assertEquals(
            "volume without grading is not evidence",
            Mentorship.Phase.STUDENT, Mentorship.phaseFor(p),
        )
    }

    @Test
    fun `high accuracy on a tiny sample does not grant independence`() {
        val p = progress(lessons = 50, confirmed = 3, corrected = 0)
        assertFalse("three lucky answers prove nothing", p.earnedIndependence())
    }

    @Test
    fun `accuracy below the bar blocks independence even with volume`() {
        val p = progress(lessons = 40, confirmed = 10, corrected = 10)
        assertEquals(0.5, p.accuracy!!, 0.0001)
        assertFalse(p.earnedIndependence())
    }

    @Test
    fun `enough lessons at enough accuracy earns independence`() {
        val p = progress(lessons = 20, confirmed = 14, corrected = 1)
        assertTrue("expected independence, accuracy ${p.accuracy}", p.earnedIndependence())
    }

    @Test
    fun `promotion happens one rung at a time`() {
        // Even overwhelming evidence must not jump STUDENT → INDEPENDENT in one step.
        val p = progress(lessons = 40, confirmed = 39, corrected = 1)
        assertEquals(Mentorship.Phase.APPRENTICE, Mentorship.phaseFor(p, Mentorship.Phase.STUDENT))
    }

    @Test
    fun `a regression demotes immediately`() {
        // A pupil that was independent and started failing loses the latitude at once.
        val p = progress(lessons = 20, confirmed = 4, corrected = 6)
        assertEquals(
            "demotion must not wait for the next review cycle",
            Mentorship.Phase.STUDENT, Mentorship.phaseFor(p, Mentorship.Phase.INDEPENDENT),
        )
    }

    @Test
    fun `maturity needs far more evidence than independence`() {
        val justIndependent = progress(lessons = 20, confirmed = 14, corrected = 1)
        assertTrue(justIndependent.earnedIndependence())
        assertFalse("maturity is a different bar entirely", justIndependent.earnedMaturity())

        val mature = progress(lessons = 60, confirmed = 40, corrected = 2, failedApplications = 1)
        assertTrue(mature.earnedMaturity())
    }

    @Test
    fun `repeated application failures block maturity`() {
        val p = progress(lessons = 60, confirmed = 40, corrected = 2, failedApplications = 5)
        assertFalse(
            "a pupil whose plans keep failing in practice is not mature, whatever the reviews say",
            p.earnedMaturity(),
        )
    }

    // --- who answers ------------------------------------------------------------

    @Test
    fun `a student never answers alone`() {
        assertEquals(
            Mentorship.Source.TEACHER,
            Mentorship.chooseSource(Mentorship.Phase.STUDENT, hasMatch = true),
        )
    }

    @Test
    fun `an apprentice answers alone but is reviewed`() {
        assertEquals(
            Mentorship.Source.PUPIL_SUPERVISED,
            Mentorship.chooseSource(Mentorship.Phase.APPRENTICE, hasMatch = true),
        )
    }

    @Test
    fun `an independent pupil answers alone`() {
        assertEquals(
            Mentorship.Source.PUPIL,
            Mentorship.chooseSource(Mentorship.Phase.INDEPENDENT, hasMatch = true),
        )
    }

    @Test
    fun `no match always falls back to the teacher, whatever the phase`() {
        // Independence is per-task, not a blanket permission.
        Mentorship.Phase.values().forEach { phase ->
            assertEquals(
                "phase $phase must not invent an answer",
                Mentorship.Source.TEACHER,
                Mentorship.chooseSource(phase, hasMatch = false),
            )
        }
    }

    @Test
    fun `review frequency drops as the pupil matures`() {
        assertTrue("a student is always reviewed", Mentorship.needsReview(Mentorship.Phase.STUDENT, taskIndex = 1))
        assertTrue(Mentorship.needsReview(Mentorship.Phase.APPRENTICE, taskIndex = 3))
        // Independent: sampled, not every turn.
        val independent = (0 until 20).count { Mentorship.needsReview(Mentorship.Phase.INDEPENDENT, it) }
        val mature = (0 until 20).count { Mentorship.needsReview(Mentorship.Phase.MATURE, it) }
        assertTrue("sampling must be cheaper than constant review: $independent", independent < 10)
        assertTrue("maturity must review less than independence: $mature vs $independent", mature <= independent)
        assertTrue("but never zero oversight", mature > 0)
    }

    @Test
    fun `a student never answers the user aloud`() {
        // It rehearses in private instead. Showing a student's ungraded plan would be
        // presenting a guess with the same confidence as a checked answer.
        assertEquals(
            Mentorship.Source.TEACHER,
            Mentorship.chooseSource(Mentorship.Phase.STUDENT, hasMatch = true),
        )
    }

    @Test
    fun `a student rehearses sometimes, so the ladder is reachable at all`() {
        // The deadlock this guards against: a student that never answers can never be
        // graded, and an ungraded pupil can never stop being a student. Rehearsal is the
        // only exit, so it must actually happen — and not on every task, because each
        // rehearsal is a provider call the owner pays for.
        val rehearsed = (0 until 30).count { Mentorship.needsRehearsal(Mentorship.Phase.STUDENT, it) }
        assertTrue("a student must rehearse at least occasionally: $rehearsed", rehearsed > 0)
        assertTrue("rehearsal must not be every task: $rehearsed", rehearsed < 15)
    }

    @Test
    fun `only students rehearse`() {
        // Once a pupil answers aloud, the answer itself is graded; a silent draft on top
        // would double the cost for evidence it already gets.
        listOf(
            Mentorship.Phase.APPRENTICE,
            Mentorship.Phase.INDEPENDENT,
            Mentorship.Phase.MATURE,
        ).forEach { phase ->
            assertFalse(
                "$phase should not rehearse",
                Mentorship.needsRehearsal(phase, taskIndex = 0),
            )
        }
    }

    @Test
    fun `a similar task is rehearsal material, never an answer`() {
        // The failure this prevents is silent and expensive: a plan saying "write to
        // Ahmed" reused for "write to Sara" looks like a good match by the numbers, is
        // delivered as a confident answer, and is wrong.
        val learned = lesson(task = "أرسل رسالة إلى أحمد")
        assertFalse(
            "a different recipient changes the plan, so the pupil may not answer aloud",
            Mentorship.safeToAnswer(learned, "أرسل رسالة إلى سارة"),
        )
        // A higher match than bestMatch would accept, and still not enough to answer.
        assertTrue("it is still close enough to rehearse on", Mentorship.matchScore(learned, "أرسل رسالة إلى سارة") > 0)
    }

    @Test
    fun `an effectively identical task may be answered aloud`() {
        val learned = lesson(task = "أرسل رسالة إلى أحمد")
        assertTrue(Mentorship.safeToAnswer(learned, "أرسل رسالة إلى أحمد"))
        assertTrue(
            "a filler word must not disqualify an otherwise identical task",
            Mentorship.safeToAnswer(learned, "أرسل رسالة إلى أحمد الآن"),
        )
    }

    @Test
    fun `the bar for answering is far above the bar for matching`() {
        // These two must never converge: matching decides whether a lesson is relevant,
        // answering decides whether the user sees it. Collapsing them would let a 60%
        // resemblance speak with the authority of a 100% one.
        assertTrue(Mentorship.soloThreshold > 45)
    }

    @Test
    fun `a failed lesson cannot be answered aloud even when the task is identical`() {
        val failed = lesson(task = "أرسل رسالة إلى أحمد", failures = 3)
        assertFalse(Mentorship.safeToAnswer(failed, "أرسل رسالة إلى أحمد"))
    }

    // --- gaps and reporting -----------------------------------------------------

    @Test
    fun `an empty pupil is told to learn first, not congratulated`() {
        val gaps = Mentorship.gaps(progress(), emptyList())
        assertEquals(1, gaps.size)
        assertTrue(gaps[0].contains("لا دروس"))
    }

    @Test
    fun `failing lessons are surfaced as a gap`() {
        val gaps = Mentorship.gaps(
            progress(lessons = 3),
            listOf(lesson(failures = 2), lesson(successes = 1), lesson(successes = 2)),
        )
        assertTrue(gaps.any { it.contains("فشل") })
    }

    @Test
    fun `untested lessons are admitted as unknown`() {
        val gaps = Mentorship.gaps(progress(lessons = 2), listOf(lesson(), lesson()))
        assertTrue(gaps.any { it.contains("لم يُختبر") })
    }

    @Test
    fun `a weak accuracy is stated as a number`() {
        val gaps = Mentorship.gaps(
            progress(lessons = 20, confirmed = 5, corrected = 5),
            listOf(lesson(successes = 5)),
        )
        assertTrue(gaps.any { it.contains("50") })
    }

    @Test
    fun `every phase has a label and a next step`() {
        Mentorship.Phase.values().forEach { phase ->
            assertTrue(Mentorship.phaseLabel(phase).isNotBlank())
            val report = Mentorship.report(phase, progress(lessons = 1))
            assertTrue("$phase report must state the next step", report.contains("التالية"))
            assertNotNull(Mentorship.phaseLabel(phase))
        }
    }

    @Test
    fun `a report with no grading says so instead of showing zero percent`() {
        // Zero would read as "measured and wrong"; the truth is "not measured yet".
        val report = Mentorship.report(Mentorship.Phase.STUDENT, progress(lessons = 3))
        assertTrue(report.contains("لا توجد إجابات مُقيَّمة"))
    }
}
