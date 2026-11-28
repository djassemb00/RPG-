package ai.djb.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the conversation budget.
 *
 * The subtle failure this file exists to prevent: trimming an assistant message but
 * leaving its tool replies behind produces an *orphan* tool message, and every major
 * provider rejects the entire request with HTTP 400. That is the same class of bug as
 * `enum` without `type` — a payload the model never sees, failing before it runs.
 */
class ContextBudgetTest {

    private fun system(text: String = "أنت وكيل.") = ChatMessage.system(text)
    private fun user(text: String) = ChatMessage.user(text)
    private fun assistantCalls(vararg ids: String) =
        ChatMessage.assistant(
            "سأتابع",
            ids.map { ToolCall(id = it, name = "read_screen", arguments = org.json.JSONObject()) },
        )
    private fun toolReply(id: String, body: String) =
        ChatMessage.tool(id, "read_screen", body)

    private fun assertNoOrphanToolReplies(messages: List<ChatMessage>) {
        val known = HashSet<String>()
        for (m in messages) {
            if (m.role == Role.ASSISTANT) m.toolCalls.forEach { known += it.id }
            if (m.role == Role.TOOL) {
                assertNotNull("a tool reply lost its call id", m.toolCallId)
                assertTrue(
                    "tool reply ${m.toolCallId} has no assistant turn asking for it",
                    known.contains(m.toolCallId),
                )
            }
        }
    }

    @Test
    fun `a conversation inside the budget is returned untouched`() {
        val messages = listOf(system(), user("مرحبا"), ChatMessage.assistant("أهلًا"))
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 10_000))
        assertSame("no work should be done on a conversation that fits", messages, result.messages)
        assertFalse(result.trimmed)
        assertEquals(0, result.elidedResults)
        assertEquals(0, result.droppedUnits)
    }

    @Test
    fun `arabic is estimated far more densely than the flat chars-over-four rule`() {
        // A flat chars/4 would call this ~25 tokens; Arabic BPE is closer to 1.5 chars.
        val arabic = "الوكيل يقرأ الشاشة ويكتب رسالة"
        val estimate = ContextBudget.estimateTokens(arabic)
        assertTrue("arabic was under-counted: $estimate for ${arabic.length} chars", estimate >= arabic.length / 2)
    }

    @Test
    fun `ascii is estimated near four characters per token`() {
        val text = "x".repeat(400)
        assertEquals(100, ContextBudget.estimateTokens(text))
    }

    @Test
    fun `old tool results are elided and the marker is honest`() {
        val huge = "ب".repeat(4000)
        val messages = buildList {
            add(system())
            add(user("مهمة"))
            for (i in 1..8) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", huge))
            }
        }
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 3000))

        assertTrue("something should have been elided", result.elidedResults > 0)
        assertTrue("the result must be smaller", result.tokensAfter < result.tokensBefore)
        val elided = result.messages.first { it.role == Role.TOOL && it.content.contains("مختصر") }
        // The stub states how much it hid instead of silently pretending to be whole.
        assertTrue(elided.content.contains("حُذف"))
        assertTrue("head kept", elided.content.startsWith("ببب"))
        assertNoOrphanToolReplies(result.messages)
    }

    @Test
    fun `the newest tool results are never elided`() {
        val huge = "ن".repeat(3000)
        val messages = buildList {
            add(system())
            add(user("مهمة"))
            for (i in 1..6) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", "result-$i-" + huge))
            }
        }
        val result = ContextBudget.fit(
            messages,
            ContextBudget.Limits(maxTokens = 4000, keepResultsIntact = 2),
        )
        val replies = result.messages.filter { it.role == Role.TOOL }
        val newest = replies.takeLast(2)
        for (m in newest) {
            assertFalse("the newest results must stay whole", m.content.contains("مختصر"))
        }
    }

    @Test
    fun `trimming never leaves an orphan tool reply`() {
        val messages = buildList {
            add(system())
            add(user("مهمة طويلة"))
            for (i in 1..30) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", "خ".repeat(2000)))
            }
        }
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 2500))
        assertTrue("units should have been dropped", result.droppedUnits > 0)
        assertNoOrphanToolReplies(result.messages)
    }

    @Test
    fun `every tool call in a kept assistant turn still has its reply`() {
        // Two calls in one turn: dropping only one reply would break the pair.
        val turn = ChatMessage.assistant(
            "خطوتان",
            listOf(
                ToolCall(id = "a", name = "read_screen", arguments = org.json.JSONObject()),
                ToolCall(id = "b", name = "device_info", arguments = org.json.JSONObject()),
            ),
        )
        val messages = buildList {
            add(system())
            add(user("مهمة"))
            add(turn)
            add(toolReply("a", "أ"))
            add(toolReply("b", "ب"))
        }
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 10))
        val keptTurn = result.messages.firstOrNull { it.role == Role.ASSISTANT && it.toolCalls.size == 2 }
        if (keptTurn != null) {
            val ids = result.messages.filter { it.role == Role.TOOL }.mapNotNull { it.toolCallId }.toSet()
            assertEquals("both replies must survive with their turn", setOf("a", "b"), ids)
        }
        assertNoOrphanToolReplies(result.messages)
    }

    @Test
    fun `the system prompt and the original task survive any trim`() {
        val messages = buildList {
            add(system("تعليمات لا تُحذف"))
            add(user("المهمة الأصلية"))
            for (i in 1..40) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", "ط".repeat(1500)))
            }
        }
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 1200))
        assertTrue(
            "the system prompt is the run's constitution and must never be dropped",
            result.messages.any { it.role == Role.SYSTEM && it.content.contains("تعليمات لا تُحذف") },
        )
        assertTrue(
            "the user's task must survive, or the agent forgets what it was asked",
            result.messages.any { it.role == Role.USER && it.content == "المهمة الأصلية" },
        )
    }

    @Test
    fun `the current task survives when an older conversation is replayed first`() {
        // This mirrors what the engine actually builds: system, then the previous
        // exchange from memory, THEN the current task. The naive rule — "the first
        // user message is the task" — protects the stale exchange and lets the real
        // task be dropped. That bug was live for one commit.
        val messages = buildList {
            add(system())
            // Replayed older exchange.
            add(user("سؤال قديم عن الطقس"))
            add(ChatMessage.assistant("كان الجو صحوًا."))
            // The real task.
            add(user("المهمة الحالية: أرسل رسالة إلى أحمد"))
            for (i in 1..30) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", "ك".repeat(1500)))
            }
        }
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 1200))

        assertTrue("units must have been dropped", result.droppedUnits > 0)
        assertTrue(
            "the CURRENT task must survive the trim",
            result.messages.any { it.role == Role.USER && it.content.contains("المهمة الحالية") },
        )
    }

    @Test
    fun `the most recent turns are kept even under a tiny budget`() {
        val messages = buildList {
            add(system())
            add(user("مهمة"))
            for (i in 1..20) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", "ص".repeat(1200)))
            }
        }
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 600, keepRecent = 4))
        val lastTool = messages.last { it.role == Role.TOOL }
        assertTrue(
            "the step in progress needs its own history",
            result.messages.any { it.toolCallId == lastTool.toolCallId },
        )
    }

    @Test
    fun `an impossible budget does not crash and reports honestly`() {
        val messages = listOf(system(), user("ه".repeat(50_000)))
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 10))
        assertTrue("it must still return something", result.messages.isNotEmpty())
        // The user's task is the one thing we refuse to silently delete.
        assertTrue(result.messages.any { it.role == Role.USER })
        assertTrue(result.tokensAfter > 0)
    }

    @Test
    fun `fitting is deterministic`() {
        val messages = buildList {
            add(system())
            add(user("مهمة"))
            for (i in 1..12) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", "ق".repeat(900)))
            }
        }
        val a = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 2000))
        val b = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 2000))
        assertEquals(a.messages.map { it.content }, b.messages.map { it.content })
        assertEquals(a.elidedResults, b.elidedResults)
        assertEquals(a.droppedUnits, b.droppedUnits)
    }

    @Test
    fun `the explanation says what was actually done`() {
        val messages = buildList {
            add(system())
            add(user("مهمة"))
            for (i in 1..10) {
                add(assistantCalls("c$i"))
                add(toolReply("c$i", "ر".repeat(2000)))
            }
        }
        val result = ContextBudget.fit(messages, ContextBudget.Limits(maxTokens = 1500))
        val text = result.explain()
        assertTrue("must mention tokens", text.contains("توكن"))
        assertTrue("must state the counts", text.contains("→"))
    }
}
