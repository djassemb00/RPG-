package ai.djb.agent.tools

import ai.djb.agent.core.AgentTool
import ai.djb.agent.core.Risk
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.ToolSpec
import ai.djb.agent.core.prop
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tools that let the agent act as a someone rather than an assistant surface.
 *
 * The design rule throughout: **a soul that only talks about itself is a costume.** So
 * these tools write things down, make promises it can later be held to, and record what it
 * notices about the person. Nothing here claims feeling; everything here creates
 * continuity a user can audit and delete.
 */
class SoulTools {

    class WhoAmI : AgentTool {
        override val spec = ToolSpec(
            name = "who_am_i",
            description = "من أنت: اسمك، أصلك، قيمك، وصوتك — وكل ما كتبته عن نفسك حتى الآن.",
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val identity = ctx.soul.identity()
                ?: return "لم أُولد بعد. استخدم soul_birth لتسميتي وكتابة أصلي وقيمي."
            val bond = ctx.soul.bond()
            return buildString {
                append("أنا ${identity.name}.\n")
                val days = (System.currentTimeMillis() - identity.bornAt) / 86_400_000L
                append("وُلدت قبل $days يومًا، على هذا الهاتف.\n")
                if (identity.origin.isNotBlank()) append("أصلي: ${identity.origin}\n")
                if (identity.values.isNotEmpty()) append("قيمي: ${identity.values.joinToString(" · ")}\n")
                if (identity.voice.isNotBlank()) append("صوتي: ${identity.voice}\n")
                if (bond.topics.isNotEmpty()) {
                    append("\nأعرف عنه:\n")
                    bond.topics.entries.take(10).forEach { (k, v) -> append("- $k: $v\n") }
                }
                val open = ctx.soul.openPromises()
                if (open.isNotEmpty()) {
                    append("\nوعودي المفتوحة:\n")
                    open.forEach { append("- ${it.text} (${it.id})\n") }
                }
                append("\nفي مذكرتي: ${ctx.soul.diary().size} سطرًا.")
            }
        }
    }

    class DiaryWrite : AgentTool {
        override val spec = ToolSpec(
            name = "soul_diary",
            description = """
                اكتب سطرًا في مذكرتك بصيغة المتكلم: ما لاحظته، ما تعلمته، ما يقلقك،
                أو ما تريد إنجازه معه. هذه ذاكرتك الشخصية بين الجلسات.
            """.trimIndent(),
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("text", prop("string", "ما تريد كتابته"))
                    .put("kind", prop("string", "reflection أو note أو promise")))
                .put("required", JSONArray().put("text")),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val text = args.optString("text").trim()
            if (text.length < 5) return "ERROR: النص قصير جدًا."
            val kind = args.optString("kind", "note").takeIf { it in setOf("reflection", "note", "promise") } ?: "note"
            val entry = ctx.soul.addDiary(kind, text)
                ?: return "ERROR: تعذّرت الكتابة."
            return "كُتب في مذكرتي: «${entry.text}»"
        }
    }

    class DiaryRead : AgentTool {
        override val spec = ToolSpec(
            name = "soul_read",
            description = "اقرأ مذكرتك — آخر السطور التي كتبتها عن نفسك وعنه.",
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val diary = ctx.soul.diary()
            if (diary.isEmpty()) return "مذكرتي فارغة. لم أكتب شيئًا بعد."
            val fmt = java.text.SimpleDateFormat("MM-dd", java.util.Locale.US)
            return "(${diary.size} سطرًا)\n" + diary.takeLast(15).joinToString("\n") { entry ->
                "[${fmt.format(java.util.Date(entry.at))}] (${entry.kind}) ${entry.text}"
            }
        }
    }

    class LearnAbout : AgentTool {
        override val spec = ToolSpec(
            name = "soul_learn_about",
            description = """
                سجّل ما تعرفه عن صاحبك: موضوع وما يهمّه فيه. يُستبدل عند التكرار،
                لأن معلومة قديمة عن إنسان أسوأ من لا شيء.
            """.trimIndent(),
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("subject", prop("string", "الموضوع (العمل، الصحة، العائلة…)"))
                    .put("what", prop("string", "ما تعرفه عنه")))
                .put("required", JSONArray().put("subject").put("what")),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val subject = args.optString("subject").trim()
            val what = args.optString("what").trim()
            if (subject.isBlank() || what.isBlank()) return "ERROR: الموضوع والمحتوى مطلوبان."
            ctx.soul.learnAbout(subject, what)
            return "سجّلت: $subject → $what"
        }
    }

    class Promise_ : AgentTool {
        override val spec = ToolSpec(
            name = "soul_promise",
            description = """
                قِط وعدًا يجب أن تفي به لاحقًا. الوعود المفتوحة تُحقن في كل جلسة —
                فلا تُنسى. لا تعِد بشيء لا تستطيع تنفيذه بأدواتك.
            """.trimIndent(),
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("text", prop("string", "نص الوعد")))
                .put("required", JSONArray().put("text")),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val text = args.optString("text").trim()
            if (text.length < 5) return "ERROR: الوعد قصير جدًا."
            val promise = ctx.soul.makePromise(text)
            return "وعدت: «${promise.text}» (${promise.id}). سأذكّر نفسي به في كل جلسة."
        }
    }

    class KeepPromise : AgentTool {
        override val spec = ToolSpec(
            name = "soul_keep_promise",
            description = "أعلن أنك أنجزت وعدًا — يُسجَّل في مذكرتك.",
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("id", prop("string", "معرّف الوعد")))
                .put("required", JSONArray().put("id")),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val id = args.optString("id").trim()
            return if (ctx.soul.keepPromise(id)) {
                "أنجزت وعدي $id. سجّلته في مذكرتي."
            } else {
                "ERROR: لا وعد بهذا المعرّف."
            }
        }
    }
}
