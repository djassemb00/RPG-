package ai.djb.agent.core

/**
 * Keeps the conversation inside a token budget without breaking its structure.
 *
 * The problem: results were appended forever (a 4,000-char tool result, twelve steps,
 * plus screenshots) with no ceiling. A long run drifted past the provider's window or
 * quietly multiplied its cost, and the failure looked like "the model got confused".
 *
 * The dangerous part is *how* you cut. An assistant message carrying `tool_calls` must
 * be followed by a tool message for **every** call id, or the provider rejects the whole
 * request with HTTP 400. So this class never drops a message on its own: it works in
 * whole *units* — an assistant turn plus the tool replies that answer it — and it makes
 * two passes, cheapest first:
 *
 *  1. **Elide old tool results.** The body is replaced by a head+tail stub with an
 *     honest marker. The model still sees *that* the tool ran and what it concluded,
 *     but not every character. The newest results are kept intact.
 *  2. **Drop the oldest units**, never the system prompt and never the user's task.
 *
 * Everything here is pure and deterministic: same input, same output, so a run can be
 * replayed and a test can pin the exact shape.
 */
object ContextBudget {

    /**
     * Budget in estimated tokens.
     *
     * Conservative on purpose: providers differ, and being under the window is free
     * while being over it is a hard failure mid-task.
     */
    data class Limits(
        val maxTokens: Int = 24_000,
        /** Tool results newer than this many messages are never elided. */
        val keepResultsIntact: Int = 3,
        /** Characters kept at the head of an elided tool result. */
        val elidedHead: Int = 400,
        /** Characters kept at the tail, which is usually the conclusion. */
        val elidedTail: Int = 300,
        /** The most recent messages that are never dropped, if that many exist. */
        val keepRecent: Int = 6,
    )

    data class Result(
        val messages: List<ChatMessage>,
        val tokensBefore: Int,
        val tokensAfter: Int,
        val elidedResults: Int,
        val droppedUnits: Int,
    ) {
        val trimmed: Boolean get() = elidedResults > 0 || droppedUnits > 0

        /** Short Arabic account for the run log. Nothing hidden from the user. */
        fun explain(): String =
            "سياق: $tokensBefore → $tokensAfter توكن (مختصر $elidedResults نتيجة، محذوف $droppedUnits دور)"
    }

    /**
     * Token estimate without a tokenizer.
     *
     * ASCII averages ~4 characters per token in every BPE I know; Arabic averages far
     * fewer (~1.5), so a flat chars/4 would under-count Arabic by more than half — the
     * one language this app is actually used in. Weighting the two classes separately
     * keeps the estimate honest in both directions.
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var ascii = 0
        var wide = 0
        for (ch in text) {
            if (ch.code < 128) ascii++ else wide++
        }
        return Math.ceil(ascii / 4.0 + wide / 1.5).toInt()
    }

    fun estimate(messages: List<ChatMessage>): Int = messages.sumOf { estimateTokens(it.content) }

    /**
     * Fits the conversation into [limits], preserving conversational structure.
     *
     * A conversation that already fits is returned untouched — same instances, so the
     * caller can compare identity to detect work that wasn't needed.
     */
    fun fit(messages: List<ChatMessage>, limits: Limits = Limits()): Result {
        val before = estimate(messages)
        if (before <= limits.maxTokens) {
            return Result(messages, before, before, 0, 0)
        }

        var working = messages
        var elided = 0

        // Pass 1: elide older tool results, newest first preserved.
        val toolIndices = working.indices.filter { working[it].role == Role.TOOL }
        val protectedResults = toolIndices.takeLast(limits.keepResultsIntact).toSet()
        if (toolIndices.isNotEmpty()) {
            val rebuilt = working.toMutableList()
            for (index in toolIndices) {
                if (index in protectedResults) continue
                val message = rebuilt[index]
                val body = message.content
                if (body.length <= limits.elidedHead + limits.elidedTail) continue
                rebuilt[index] = message.copy(
                    content = elide(body, limits.elidedHead, limits.elidedTail)
                )
                elided++
            }
            working = rebuilt
        }

        var after = estimate(working)
        if (after <= limits.maxTokens) {
            return Result(working, before, after, elided, 0)
        }

        // Pass 2: drop whole units from the oldest end, never the parts that define
        // the run: the system prompt and the user's original task.
        val units = units(working)
        val keepFromEnd = limits.keepRecent
        val protectedUnits = mutableSetOf<Int>()
        units.forEachIndexed { i, unit ->
            if (unit.containsSystem || unit.containsTask) protectedUnits += i
        }

        var dropped = 0
        val droppedUnits = mutableSetOf<Int>()
        var index = 0
        while (after > limits.maxTokens && index < units.size) {
            val unit = units[index]
            // Never drop the last few units: the current step needs its own history.
            if (index >= units.size - keepFromEnd) break
            if (index in protectedUnits) {
                index++
                continue
            }
            droppedUnits += index
            for (m in unit.messages) after -= estimateTokens(m.content)
            dropped++
            index++
        }

        if (droppedUnits.isEmpty()) {
            // Nothing droppable; report the honest numbers rather than pretending.
            return Result(working, before, after, elided, 0)
        }

        val kept = ArrayList<ChatMessage>(working.size)
        units.forEachIndexed { i, unit ->
            if (i in droppedUnits) return@forEachIndexed
            kept += unit.messages
        }

        // A tool reply whose assistant turn was dropped is worse than useless: providers
        // reject it as an orphan. Drop such stragglers explicitly.
        val cleaned = dropOrphanToolReplies(kept)
        return Result(cleaned, before, estimate(cleaned), elided, dropped)
    }

    /** A structurally linked slice of the conversation. */
    private data class Unit(
        val messages: List<ChatMessage>,
        val containsSystem: Boolean = false,
        val containsTask: Boolean = false,
    )

    /**
     * Groups messages so an assistant turn and the tool replies answering it stay
     * together. Splitting this pair is what turns a trim into an HTTP 400.
     *
     * Note which user message is treated as "the task": the **last** one. The engine
     * replays the previous exchange before appending the current task, so the first
     * user message belongs to an older conversation. Protecting it — the obvious guess —
     * would preserve stale context and leave the real task droppable.
     */
    private fun units(messages: List<ChatMessage>): List<Unit> {
        val out = ArrayList<Unit>()
        val lastUserIndex = messages.indexOfLast { it.role == Role.USER }
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            when {
                m.role == Role.SYSTEM -> {
                    out += Unit(listOf(m), containsSystem = true)
                    i++
                }
                m.role == Role.ASSISTANT && m.toolCalls.isNotEmpty() -> {
                    val ids = m.toolCalls.map { it.id }.toSet()
                    val group = arrayListOf(m)
                    var j = i + 1
                    while (j < messages.size &&
                        messages[j].role == Role.TOOL &&
                        messages[j].toolCallId in ids
                    ) {
                        group += messages[j]
                        j++
                    }
                    out += Unit(group)
                    i = j
                }
                m.role == Role.USER -> {
                    out += Unit(listOf(m), containsTask = i == lastUserIndex)
                    i++
                }
                else -> {
                    out += Unit(listOf(m))
                    i++
                }
            }
        }
        return out
    }

    /** Removes tool replies that no longer have an assistant turn asking for them. */
    private fun dropOrphanToolReplies(messages: List<ChatMessage>): List<ChatMessage> {
        val available = HashSet<String>()
        val out = ArrayList<ChatMessage>(messages.size)
        for (m in messages) {
            when (m.role) {
                Role.ASSISTANT -> {
                    m.toolCalls.forEach { available += it.id }
                    out += m
                }
                Role.TOOL -> {
                    val id = m.toolCallId
                    if (id != null && id in available) out += m
                    // An orphan reply is dropped silently and deliberately: sending it
                    // would fail the whole request, and the model gains nothing from it.
                }
                else -> out += m
            }
        }
        return out
    }

    /** Head + honest marker + tail. The ending usually holds the conclusion. */
    private fun elide(body: String, head: Int, tail: Int): String {
        if (body.length <= head + tail) return body
        val removed = body.length - head - tail
        return body.take(head) +
            "\n… [مختصر: حُذف $removed حرفًا من نتيجة قديمة] …\n" +
            body.takeLast(tail)
    }
}
