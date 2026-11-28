package ai.djb.agent.tools

import ai.djb.agent.core.AgentTool
import ai.djb.agent.core.CapabilityAudit
import ai.djb.agent.core.CapabilityFactsHolder
import ai.djb.agent.core.Risk
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.ToolSpec
import org.json.JSONObject

/**
 * Lets the agent answer "can you actually do this?" from evidence instead of optimism.
 *
 * The rule this enforces is the one the user stated plainly: never claim a capability is
 * live when only a path to it exists. An agent that says "I can control your phone" while
 * Accessibility is off is not being helpful, it is wasting the user's time twice — once
 * on the promise and once on the failure.
 */
class CapabilityTools {

    class Capabilities : AgentTool {
        override val spec = ToolSpec(
            name = "capabilities",
            description = """
                افحص ما تستطيع فعله فعلًا الآن، وما الذي ينقص كل قدرة معطّلة.
                استخدمها قبل أن تعِد بقدرة، وقبل أن تعتذر عنها: الذهاب للفحص أصدق من التخمين.
            """.trimIndent(),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            // If the app has not published facts yet, say so instead of inventing them:
            // a fabricated capability list is worse than an honest "not measured".
            val facts = CapabilityFactsHolder.current()
                ?: return "لم تُقس قدراتي بعد. افتح التطبيق مرة واحدة ثم اسألني مجددًا."
            return CapabilityAudit.report(facts)
        }
    }
}
