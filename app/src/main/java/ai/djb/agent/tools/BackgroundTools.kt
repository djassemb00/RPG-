package ai.djb.agent.tools

import ai.djb.agent.core.AgentTool
import ai.djb.agent.core.ForegroundPolicy
import ai.djb.agent.core.Risk
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.ToolSpec
import org.json.JSONObject

/**
 * The agent's view of continuous operation — and the reason it exists as a *tool*.
 *
 * A service that runs forever is exactly the thing this project refuses to grant itself.
 * So the agent cannot start it: the tool reports state and limits, and the act of enabling
 * is a HIGH-risk action the owner performs in the UI. What the agent gets is the ability to
 * tell the truth about it.
 */
class BackgroundTools {

    class BackgroundStatus : AgentTool {
        override val spec = ToolSpec(
            name = "background_status",
            description = """
                اقرأ حالة التشغيل المستمر وحدوده الحقيقية.
                لن تشغّله — تشغيله قرار المستخدم من الإعدادات. استخدمها لتصف حالته بصدق.
            """.trimIndent(),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val enabled = ctx.settings.backgroundService
            val running = ctx.settings.foregroundRunning
            return buildString {
                appendLine(
                    when {
                        !enabled -> "التشغيل المستمر: مطفأ. أعمل عندما تفتح التطبيق، ومهامك المجدولة تعمل بلا واجهة."
                        running -> "التشغيل المستمر: يعمل الآن، حتى ${ForegroundPolicy.MAX_SESSION_MINUTES} دقيقة ثم يتوقف تلقائيًا."
                        else -> "التشغيل المستمر: مفعّل لكنه غير عامل حاليًا. سيعمل عند فتح التطبيق."
                    }
                )
                appendLine()
                appendLine("حدود يجب أن تعرفها وتقولها بصراحة:")
                ForegroundPolicy.limits.forEach { appendLine("• $it") }
            }.trim()
        }
    }
}
