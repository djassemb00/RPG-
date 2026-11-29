package ai.djb.agent.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists what the pupil learned, and how well it is doing.
 *
 * Kept apart from [Mentorship] for the same reason metrics are apart from [RunMetrics]: the
 * arithmetic must be testable without a filesystem, and this is the only part that touches
 * disk.
 */
class PupilStore(private val store: JsonStore) {

    companion object {
        private const val LESSONS = "pupil_lessons.json"
        private const val PROGRESS = "pupil_progress.json"
        private const val PHASE = "pupil_phase.json"

        /**
         * Enough to cover a real repertoire without letting the file grow without bound.
         *
         * When full, the least useful lessons are dropped first: those with the worst
         * reliability and the oldest use, never simply the oldest.
         */
        const val MAX_LESSONS = 400
    }

    fun lessons(): List<Mentorship.Lesson> {
        val arr = store.readArray(LESSONS)
        val out = ArrayList<Mentorship.Lesson>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out += Mentorship.Lesson.fromJson(it) }
        }
        return out
    }

    fun progress(): Mentorship.Progress {
        val o = store.readObject(PROGRESS)
        return Mentorship.Progress(
            lessons = o.optInt("lessons", lessons().size),
            answeredAlone = o.optInt("answered_alone"),
            confirmed = o.optInt("confirmed"),
            corrected = o.optInt("corrected"),
            failedApplications = o.optInt("failed_applications"),
        )
    }

    fun saveProgress(p: Mentorship.Progress) {
        store.writeObject(PROGRESS, JSONObject().apply {
            put("lessons", p.lessons)
            put("answered_alone", p.answeredAlone)
            put("confirmed", p.confirmed)
            put("corrected", p.corrected)
            put("failed_applications", p.failedApplications)
        })
    }

    fun phase(): Mentorship.Phase =
        runCatching { Mentorship.Phase.valueOf(store.readObject(PHASE).optString("phase", "STUDENT")) }
            .getOrDefault(Mentorship.Phase.STUDENT)

    fun savePhase(phase: Mentorship.Phase) {
        store.writeObject(PHASE, JSONObject().put("phase", phase.name))
    }

    /**
     * Records a lesson, merging with an existing one when the task is the same.
     *
     * Merging rather than appending is what keeps the file meaningful: ten identical
     * successes should strengthen one lesson, not bury it under nine duplicates that all
     * compete for the same match.
     */
    fun learn(lesson: Mentorship.Lesson) {
        val existing = lessons()
        val key = Mentorship.normalise(lesson.task)
        val index = existing.indexOfFirst { Mentorship.normalise(it.task) == key }
        val updated = if (index >= 0) {
            val old = existing[index]
            existing.toMutableList().also {
                it[index] = old.copy(
                    plan = lesson.plan.ifBlank { old.plan },
                    tools = if (lesson.tools.isEmpty()) old.tools else lesson.tools,
                    createdAt = lesson.createdAt,
                    successes = old.successes + lesson.successes,
                    failures = old.failures + lesson.failures,
                )
            }
        } else {
            (existing + lesson).toMutableList()
        }

        val pruned = if (updated.size > MAX_LESSONS) prune(updated) else updated
        store.writeArray(LESSONS, JSONArray().apply { pruned.forEach { put(it.toJson()) } })
        saveProgress(progress().copy(lessons = pruned.size))
    }

    /** Drops the weakest lessons first: worst reliability, then least used. */
    private fun prune(lessons: List<Mentorship.Lesson>): List<Mentorship.Lesson> =
        lessons.sortedWith(
            compareByDescending<Mentorship.Lesson> { it.reliability ?: 0.5 }
                .thenByDescending { it.successes }
                .thenByDescending { it.createdAt }
        ).take(MAX_LESSONS)

    /** A lesson was applied and the task succeeded / failed. */
    fun recordApplication(lesson: Mentorship.Lesson, ok: Boolean) {
        val all = lessons().toMutableList()
        val key = Mentorship.normalise(lesson.task)
        val index = all.indexOfFirst { Mentorship.normalise(it.task) == key }
        if (index >= 0) {
            val old = all[index]
            all[index] = if (ok) old.copy(successes = old.successes + 1)
            else old.copy(failures = old.failures + 1)
            store.writeArray(LESSONS, JSONArray().apply { all.forEach { put(it.toJson()) } })
        }
        val p = progress()
        saveProgress(
            if (ok) p.copy(answeredAlone = p.answeredAlone + 1)
            else p.copy(answeredAlone = p.answeredAlone + 1, failedApplications = p.failedApplications + 1)
        )
    }

    /** The supervisor graded a solo answer. This is the evidence independence is built on. */
    fun recordGrading(correct: Boolean) {
        val p = progress()
        saveProgress(
            if (correct) p.copy(confirmed = p.confirmed + 1) else p.copy(corrected = p.corrected + 1)
        )
        // Recompute the phase after every grade: the ladder moves on evidence, not on a timer.
        savePhase(Mentorship.phaseFor(progress(), phase()))
    }

    fun reset() {
        store.writeArray(LESSONS, JSONArray())
        store.writeObject(PROGRESS, JSONObject())
        savePhase(Mentorship.Phase.STUDENT)
    }
}
