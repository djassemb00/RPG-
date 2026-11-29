package ai.djb.agent.core

import org.json.JSONObject

/**
 * The teacher, the pupil, and the supervisor — three roles in one relationship.
 *
 * The request: "make the providers a teacher for the app's own model, learning from them
 * until it becomes independent; after independence they act as supervisors until full
 * maturity."
 *
 * **What this is not, and will never claim to be:** on-device neural training. This app
 * cannot fine-tune weights on a phone, and pretending otherwise would be the most damaging
 * lie it could tell, because it would make every claim after it unreliable.
 *
 * **What it actually is:** a *distillation loop*. Every provider answer that worked is a
 * labelled example. The app builds its own local model out of those examples — an index of
 * successful plans, keyed by intent — and answers from it **without calling a provider**.
 * That is genuine independence for the subset of tasks it has already learned, and stub-
 * bornly honest about the rest: when it does not know, it says so and asks the teacher.
 *
 * The three phases are a ladder, not a switch, and each rung is measured:
 *
 *  - **STUDENT** — follows the teacher on everything. The teacher decides.
 *  - **APPRENTICE** — tries its own memory first, falls back to the teacher, and asks the
 *    teacher to grade what it produced on its own.
 *  - **INDEPENDENT** — answers confidently from its own learning, but the teacher still
 *    reviews a sample, because confidence and correctness are not the same thing.
 *  - **MATURE** — the supervisor only intervenes on regression or on high-risk actions.
 */
object Mentorship {

    /**
     * Where the pupil stands in the ladder. Ordered: never skip a rung.
     *
     * STUDENT does not answer the user: it rehearses drafts that the supervisor grades,
     * because that is the only way it can ever earn the next rung. From APPRENTICE on it
     * answers aloud and is graded afterwards.
     */
    enum class Phase {
        STUDENT,
        APPRENTICE,
        INDEPENDENT,
        MATURE,
    }

    /** Which role answers a given task, and why. */
    enum class Source(val label: String) {
        /** Answered from the local distilled memory. No provider call, no cost. */
        PUPIL("من ذاكرتي"),

        /** The provider answered. The pupil learned from it. */
        TEACHER("من المعلّم"),

        /** The pupil answered, and the teacher is asked to check it. */
        PUPIL_SUPERVISED("من ذاكرتي، ثم يراجعها المشرف"),
    }

    /**
     * A learned pair: what was asked, and the shape of what worked.
     *
     * Deliberately *not* storing the whole transcript: what generalises is the plan and the
     * tool sequence, while the specifics belong to the moment they were observed.
     */
    data class Lesson(
        val task: String,
        val plan: String,
        /** Tools used, in order. The part that transfers to a similar task. */
        val tools: List<String>,
        val createdAt: Long,
        /** How many times the pupil used it successfully. */
        val successes: Int = 0,
        /** Times it was applied and did not work. Evidence against trusting it. */
        val failures: Int = 0,
    ) {
        /** Reliability of this specific lesson, or null with no evidence either way. */
        val reliability: Double?
            get() {
                val total = successes + failures
                return if (total == 0) null else successes.toDouble() / total
            }

        fun toJson(): JSONObject = JSONObject().apply {
            put("task", task)
            put("plan", plan)
            put("tools", org.json.JSONArray(tools))
            put("created_at", createdAt)
            put("successes", successes)
            put("failures", failures)
        }

        companion object {
            fun fromJson(o: JSONObject): Lesson {
                val arr = o.optJSONArray("tools")
                val tools = ArrayList<String>()
                if (arr != null) for (i in 0 until arr.length()) tools += arr.optString(i)
                return Lesson(
                    task = o.optString("task"),
                    plan = o.optString("plan"),
                    tools = tools,
                    createdAt = o.optLong("created_at"),
                    successes = o.optInt("successes"),
                    failures = o.optInt("failures"),
                )
            }
        }
    }

    /**
     * The measured state of the pupil.
     *
     * Every field is something the app observed about itself; none is a hope.
     */
    data class Progress(
        val lessons: Int = 0,
        /** Tasks answered entirely from local memory. */
        val answeredAlone: Int = 0,
        /** Of those, the supervisor confirmed they were right. */
        val confirmed: Int = 0,
        /** Of those, the supervisor found a real error. */
        val corrected: Int = 0,
        /** Lessons that, when applied, failed. */
        val failedApplications: Int = 0,
    ) {
        /** Accuracy of solo answers. Null until there is evidence. */
        val accuracy: Double?
            get() {
                val graded = confirmed + corrected
                return if (graded == 0) null else confirmed.toDouble() / graded
            }

        /**
         * Whether the pupil may answer without the teacher.
         *
         * Three conditions, all needed. A single high number is not enough: volume without
         * accuracy is noise, accuracy without volume is luck, and a pupil that has never
         * been graded has no idea whether it is right.
         */
        fun earnedIndependence(minLessons: Int = 12, minGraded: Int = 8, minAccuracy: Double = 0.85): Boolean {
            val acc = accuracy ?: return false
            return lessons >= minLessons &&
                confirmed + corrected >= minGraded &&
                acc >= minAccuracy
        }

        /** Whether the supervisor may step back to spot-checks. */
        fun earnedMaturity(minGraded: Int = 30, minAccuracy: Double = 0.92, maxFailedApplications: Int = 2): Boolean {
            val acc = accuracy ?: return false
            return confirmed + corrected >= minGraded &&
                acc >= minAccuracy &&
                failedApplications <= maxFailedApplications
        }
    }

    /**
     * The rung the pupil is on. Strictly ordered — a regression demotes it.
     *
     * Demotion matters more than promotion: a pupil that was independent and started
     * failing must lose the latitude immediately, not at the next review.
     */
    fun phaseFor(p: Progress, current: Phase = Phase.STUDENT): Phase {
        val earned = when {
            p.earnedMaturity() -> Phase.MATURE
            p.earnedIndependence() -> Phase.INDEPENDENT
            p.confirmed + p.corrected >= 3 && (p.accuracy ?: 0.0) >= 0.6 -> Phase.APPRENTICE
            else -> Phase.STUDENT
        }
        // Never jump two rungs at once, and never fall below what the evidence supports.
        return when {
            earned.ordinal <= current.ordinal -> earned     // regression is immediate
            earned.ordinal == current.ordinal + 1 -> earned // normal promotion
            else -> Phase.values()[current.ordinal + 1]     // one step at a time
        }
    }

    /**
     * Who should answer this task.
     *
     * The interesting case is APPRENTICE: it answers alone *and* gets reviewed, which is how
     * it acquires graded evidence instead of only accumulating unverified lessons.
     */
    fun chooseSource(phase: Phase, hasMatch: Boolean): Source = when {
        !hasMatch -> Source.TEACHER
        phase == Phase.STUDENT -> Source.TEACHER
        phase == Phase.APPRENTICE -> Source.PUPIL_SUPERVISED
        else -> Source.PUPIL
    }

    /**
     * Whether a student should rehearse silently on this turn.
     *
     * This exists because of a deadlock that is invisible until you draw the loop: a
     * student never answers aloud, and only graded answers earn a promotion — so a student
     * that cannot be graded can never stop being a student. Rehearsal breaks it. The pupil
     * drafts from its lesson, the supervisor grades the draft, and nothing reaches the user
     * until the draft is good enough to answer for real.
     *
     * Sampled, because each rehearsal is a provider call and the pupil already costs the
     * owner enough: roughly one graded draft per [every] matching tasks.
     */
    fun needsRehearsal(phase: Phase, taskIndex: Int, every: Int = 3): Boolean =
        phase == Phase.STUDENT && taskIndex % every == 0

    /** Whether the supervisor should review this turn, given the phase. */
    fun needsReview(phase: Phase, taskIndex: Int, reviewEvery: Int = 5): Boolean = when (phase) {
        Phase.STUDENT -> true
        Phase.APPRENTICE -> true
        // Independent pupils are reviewed on a sample; maturity is spot-checks only.
        Phase.INDEPENDENT -> taskIndex % reviewEvery == 0
        Phase.MATURE -> taskIndex % (reviewEvery * 4) == 0
    }

    /**
     * How a match is judged.
     *
     * Deliberately lexical and explainable rather than a similarity model: the user can ask
     * "why did you think you knew this", and the answer must be a sentence, not a weight.
     */
    fun matchScore(lesson: Lesson, task: String): Int {
        val a = normalise(lesson.task)
        val b = normalise(task)
        if (a.isEmpty() || b.isEmpty()) return 0
        // The penalty applies even to an exact match. A task that was tried and failed is
        // not as trustworthy as one that worked, however identical the wording is — and
        // skipping the penalty here was a real hole: identical tasks are exactly where the
        // pupil is most likely to be asked again.
        val penalty = (lesson.failures * 15).coerceAtMost(45)
        if (a == b) return 100 - penalty
        val aWords = a.split(' ').filter { it.length > 1 }.toSet()
        val bWords = b.split(' ').filter { it.length > 1 }.toSet()
        if (aWords.isEmpty() || bWords.isEmpty()) return 0
        val shared = aWords.intersect(bWords).size
        val union = aWords.union(bWords).size
        val jaccard = (shared * 100) / union
        // Trusted less, but not discarded: one failure may have been the device, and the
        // second will settle it.
        return (jaccard - penalty).coerceAtLeast(0)
    }

    /** Strips Arabic diacritics, tatweel and punctuation so matching survives real typing. */
    fun normalise(text: String): String = text
        .replace(Regex("[\u064B-\u0652\u0670\u0640]"), "")
        // People type "ارسل" for "أرسل" and "الى" for "إلى" constantly. Folding the alef
        // and alef-maqsura forms is what makes a lesson learned from one spelling findable
        // when the user types another — without it, matching fails on the most ordinary
        // Arabic input, which is the only input that matters.
        .replace(Regex("[\u0623\u0625\u0622]"), "\u0627")
        .replace(Regex("\u0649"), "\u064A")
        .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .lowercase()

    /** The best lesson for a task, if any clears the bar. */
    fun bestMatch(lessons: List<Lesson>, task: String, threshold: Int = 45): Lesson? =
        lessons
            .map { it to matchScore(it, task) }
            .filter { (_, score) -> score >= threshold }
            .maxByOrNull { (lesson, score) -> score * 100 + (lesson.successes - lesson.failures) }
            ?.first

    /**
     * How close a task must be to its lesson before the pupil may answer *aloud*.
     *
     * Far higher than the match threshold, and for a reason the arithmetic makes concrete:
     * a plan learned for "أرسل رسالة إلى أحمد" still names Ahmed. Reusing it for
     * "أرسل رسالة إلى سارة" scores about 60 — a decent match, and a completely wrong
     * answer, delivered with full confidence to the user.
     *
     * So a middling match is rehearsal material only: the pupil drafts, the supervisor
     * marks, and the user still gets the teacher. A near-identical task — one extra filler
     * word, a different spelling — is safe to answer because the plan's content is
     * unaffected. The rule is not "similar", it is "nothing in the plan needs to change".
     */
    const val soloThreshold = 80

    /** Whether this lesson may answer the user directly, or only be rehearsed on. */
    fun safeToAnswer(lesson: Lesson, task: String): Boolean =
        matchScore(lesson, task) >= soloThreshold

    /**
     * What the pupil still cannot do, phrased as a lesson for the teacher to fill.
     *
     * This is how the loop closes: the app does not just accumulate answers, it identifies
     * the gaps and asks the teacher about them specifically.
     */
    fun gaps(progress: Progress, lessons: List<Lesson>): List<String> {
        val out = ArrayList<String>()
        if (lessons.isEmpty()) {
            out += "لا دروس بعد: كل مهمة ستُجاب من المعلّم حتى تتراكم أمثلة ناجحة."
            return out
        }
        val weak = lessons.filter { (it.reliability ?: 1.0) < 0.6 && it.failures > 0 }
        if (weak.isNotEmpty()) {
            out += "${weak.size} درسًا فشل عند التطبيق: " +
                weak.take(3).joinToString(" | ") { it.task.take(40) }
        }
        val untested = lessons.count { it.successes == 0 && it.failures == 0 }
        if (untested > 0) {
            out += "$untested درسًا لم يُختبر بعد — لا أعرف إن كان يصحّ."
        }
        val acc = progress.accuracy
        if (acc != null && acc < 0.85) {
            out += "دقّتي وحدي ${(acc * 100).toInt()}% — أقل من حدّ الاستقلال (٨٥%)."
        }
        if (out.isEmpty()) out += "لا فجوات بارزة: الدروس مختبرة ودقّتي فوق الحدّ."
        return out
    }

    /** A one-paragraph status the user can read without jargon. */
    fun report(phase: Phase, progress: Progress): String = buildString {
        appendLine("المرحلة: ${phaseLabel(phase)}")
        appendLine("الدروس المحفوظة: ${progress.lessons}")
        val acc = progress.accuracy
        appendLine(
            if (acc == null) "الدقّة: لا توجد إجابات مُقيَّمة بعد."
            else "الدقّة وحدي: ${(acc * 100).toInt()}% من ${progress.confirmed + progress.corrected} إجابة راجعها المشرف."
        )
        append("التالية: ")
        append(
            when (phase) {
                Phase.STUDENT -> "أحتاج دروسًا وأول تقييمات. المعلّم يجيب، وأنا أتدرّب على مسودّات لا تراها."
                Phase.APPRENTICE -> "أجيب من ذاكرتي ويصحّح المشرف — هذا ما يبني دقّتي."
                Phase.INDEPENDENT -> "أجيب وحدي مع مراجعة عيّنة. النضج يحتاج ${progress.confirmed + progress.corrected} تقييمًا بدقّة ٩٢%."
                Phase.MATURE -> "الإشراف على العيّنات فقط. أي تراجع يعيدني للتحت فورًا."
            }
        )
    }.trim()

    fun phaseLabel(phase: Phase): String = when (phase) {
        Phase.STUDENT -> "تلميذ: أتدرّب صامتًا، والمعلّم يجيب"
        Phase.APPRENTICE -> "متدرّب: أجيب أولًا ثم يراجع المعلّم"
        Phase.INDEPENDENT -> "مستقل: أجيب وحدي، مع مراجعة عيّنة"
        Phase.MATURE -> "ناضج: إشراف على العيّنات فقط"
    }

    /** The one honest sentence about what "learning" means here. */
    const val honestyNote: String =
        "ما يحدث ليس تدريبًا عصبيًا على الهاتف — هذا غير ممكن، ولن أدّعيه. " +
            "ما يحدث: كل إجابة ناجحة من المزوّد تُخزَّن كخطة قابلة لإعادة الاستخدام، " +
            "فأصبح قادرًا على إنجاز ما تعلّمته بلا استدعاء مزوّد — وهذا استقلال حقيقي، لكنه محدود بما تعلّمته."
}
