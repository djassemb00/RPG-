package ai.djb.agent.tools

import ai.djb.agent.core.AgentTool
import ai.djb.agent.core.Mentorship
import ai.djb.agent.core.PupilStore
import ai.djb.agent.core.Risk
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.ToolSpec
import org.json.JSONObject

/**
 * How the agent reports on its own learning — and how the user audits it.
 *
 * Exists because "I am learning" is unfalsifiable on its own. This tool answers in numbers
 * the user can check: how many lessons, how accurate when graded, which phase, and what it
 * still cannot do.
 */
class MentorshipTools {

    class PupilStatus : AgentTool {
        override val spec = ToolSpec(
            name = "pupil_status",
            description = """
                اقرأ حالتك في التعلّم من المزوّدين: كم درسًا حفظت، وما دقّتك حين راجعك المشرف،
                وفي أي مرحلة أنت، وما الفجوات المتبقية. استخدمها قبل أن تدّعي تعلّمًا.
            """.trimIndent(),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val pupil = PupilStore(ctx.store)
            val lessons = pupil.lessons()
            val progress = pupil.progress()
            val phase = pupil.phase()
            return buildString {
                appendLine(Mentorship.report(phase, progress))
                appendLine()
                appendLine("الفجوات:")
                Mentorship.gaps(progress, lessons).forEach { appendLine("• $it") }
                appendLine()
                append(Mentorship.honestyNote)
            }.trim()
        }
    }

    /**
     * Lets the user inspect what the pupil actually learned.
     *
     * Transparency matters more than neatness: a plan the user cannot read is a plan they
     * cannot correct, and correcting it is how the pupil gets better.
     */
    class PupilLessons : AgentTool {
        override val spec = ToolSpec(
            name = "pupil_lessons",
            description = "اعرض خطة متعلَّمة واحدة أو أكثر مع عدد نجاحها وفشلها، لتُراجعها بنفسك.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("limit", ai.djb.agent.core.prop("integer", "كم درسًا تعرض؟ افتراضيًا ٥"))
                    .put("query", ai.djb.agent.core.prop("string", "ابحث عن دروس تشبه هذا النص")))
                .put("required", org.json.JSONArray()),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val pupil = PupilStore(ctx.store)
            val limit = args.optInt("limit", 5).coerceIn(1, 20)
            val query = args.optString("query").trim()

            val all = pupil.lessons()
            if (all.isEmpty()) {
                return "لا دروس بعد. كل مهمة ينجزها المزوّد تصبح درسًا — نفّذ مهمة أولًا."
            }
            val shown = if (query.isBlank()) {
                all.sortedByDescending { it.createdAt }.take(limit)
            } else {
                all.sortedByDescending { Mentorship.matchScore(it, query) }.take(limit)
            }
            return shown.joinToString("\n\n") { lesson ->
                buildString {
                    append("• المهمة: ${lesson.task.take(90)}\n")
                    append("  نجاح ${lesson.successes} · فشل ${lesson.failures}")
                    lesson.reliability?.let { append(" · موثوقية ${(it * 100).toInt()}%") }
                    append('\n')
                    append("  الخطة: ${lesson.plan.take(240)}")
                }
            }
        }
    }
}
