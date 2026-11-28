package ai.djb.agent.core

import ai.djb.agent.services.AgentAccessibilityService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * The agent loop: prompt -> model -> tool calls -> results -> repeat.
 *
 * One run at a time (a Mutex), a hard step ceiling, and every decision logged so
 * the user can audit exactly what the agent did on their device.
 */
class AgentEngine(
    private val app: android.app.Application,
    private val store: JsonStore,
    private val settings: SettingsStore,
    private val bus: EventBus,
    private val registry: ToolRegistry,
    private val client: LlmClient,
    private val permissions: PermissionBroker,
    /** Lessons distilled from earlier successful runs, injected into the plan prompt. */
    private val lessons: LessonLearner,
    private val soul: Soul,
) {

    /**
     * Run records. Created lazily from the same store so the constructor signature — and
     * every call site — stays untouched.
     */
    private val metrics by lazy { MetricsStore(store) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runLock = Mutex()
    private val running = AtomicBoolean(false)
    private var job: Job? = null

    val isRunning: Boolean get() = running.get()

    fun submit(task: String) {
        job = scope.launch {
            runLock.withLock {
                running.set(true)
                bus.emit(AgentEvent.RunningChanged(true))
                try {
                    runInternal(task)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    bus.emit(AgentEvent.Log("تم إيقاف المهمة بناءً على طلبك.", LogLevel.WARN))
                    throw e
                } catch (e: Exception) {
                    val msg = e.message ?: e.javaClass.simpleName
                    bus.emit(AgentEvent.Log("توقف الوكيل: $msg", LogLevel.ERROR))
                    store.appendLog(logLine("error", msg))
                } finally {
                    running.set(false)
                    bus.emit(AgentEvent.RunningChanged(false))
                }
            }
        }
    }

    /**
     * Runs a task and suspends until it finishes. Used by the scheduler, which needs
     * to know when a job is done so it can record the outcome and re-arm itself.
     *
     * No UI is assumed: if the accessibility service isn't connected, screen tools
     * report that honestly instead of pretending, which keeps background runs safe.
     */
    suspend fun runBlockingTask(task: String): String {
        var answered = ""
        val collector = scope.launch {
            bus.events.collect { event ->
                if (event is AgentEvent.Answer) answered = event.text
            }
        }
        try {
            runLock.withLock {
                running.set(true)
                bus.emit(AgentEvent.RunningChanged(true))
                try {
                    runInternal(task)
                } finally {
                    running.set(false)
                    bus.emit(AgentEvent.RunningChanged(false))
                }
            }
        } finally {
            collector.cancel()
        }
        return answered
    }

    fun cancel() {
        permissions.cancelAll()
        AgentAccessibilityService.instance()?.clearConversation()
        job?.cancel()
        running.set(false)
    }

    private suspend fun runInternal(task: String) {
        if (!client.hasUsableProvider()) {
            bus.emit(
                AgentEvent.Log(
                    "لا يوجد مزوّد مضبوط: أضف مفتاحًا واحدًا على الأقل في الإعدادات ← المزوّدون.",
                    LogLevel.ERROR,
                )
            )
            bus.emit(AgentEvent.RunningChanged(false))
            return
        }

        val accessibilityOn = AgentAccessibilityService.instance() != null
        val skills = store.readSkills()

        // Identity first: who it is should colour everything that follows, not sit in
        // an appendix at the bottom of the prompt.
        val soulBlock = soul.promptBlock()
        val systemPrompt = (if (soulBlock.isNotBlank()) soulBlock + "\n" else "") + PromptBuilder.build(
            settings = settings,
            store = store,
            toolNames = registry.specs().map { it.name },
            installedSkillNames = skills.map { it.name },
            accessibilityOn = accessibilityOn,
            lessonBlock = lessons.promptBlock(),
        )

        val messages = ArrayList<ChatMessage>()
        messages += ChatMessage.system(systemPrompt)
        messages += restoreShortTermMemory()
        messages += ChatMessage.user(
            task + PromptBuilder.deviceContext(accessibilityOn, shellCapability())
        )

        bus.emit(AgentEvent.Log("المهمة: $task"))
        // Run delimiter: the pattern miner groups tool calls between task lines, so
        // repetition inside one task never looks like a habit.
        store.appendLog(logLine("task", task.take(300)))

        var step = 0
        val maxSteps = settings.maxSteps

        // --- run telemetry -------------------------------------------------------
        // Counted here rather than inferred later from the log: a metric reconstructed
        // from strings breaks the moment a message changes. The counters are cheap and
        // the record is written once, when the run ends for any reason.
        val startedAt = System.currentTimeMillis()
        var toolCalls = 0
        var toolErrors = 0
        var denials = 0
        // Time spent waiting on providers, accumulated per response.
        var modelMs = 0L

        // Tools actually used, newest first. Feeds the selector's stickiness rule so a
        // burst of UI actions keeps its own tools around without re-deriving them.
        val recentTools = ArrayList<String>()
        // Last tool output, used for topical continuity in the selector.
        var lastToolResult = ""
        // Environment gates, computed once per run: shell and ADB availability do not
        // change mid-task, and probing them per step would shell out on every loop.
        val shellOk = shellCapability() != "UNAVAILABLE"
        val adbOk = registry.adbConnected()
        val env = ToolSelector.Environment(shellAvailable = shellOk, adbPaired = adbOk)

        while (step < maxSteps) {
            if (job?.isCancelled == true) return
            step++

            // Phase routing: the opening decisions run on the cheap model, tool turns
            // on the strong one. On step 1 there is nothing to execute yet.
            val phase = if (step == 1) AgentPhase.PLAN else AgentPhase.ACT
            val allSpecs = registry.specs()
            val menu = if (settings.toolSelection) {
                ToolSelector.select(
                    specs = allSpecs,
                    task = task,
                    recent = recentTools.toList(),
                    lastResult = lastToolResult,
                    env = env,
                )
            } else {
                allSpecs
            }
            if (settings.showRouting) {
                val descChars = allSpecs.sumOf { it.description.length }
                store.appendLog(
                    logLine("menu", ToolSelector.explain(allSpecs.size, menu) + " (وصف $descChars حرف)")
                )
            }
            // Fit the conversation into the budget before sending. This never mutates
            // `messages` itself: the full transcript stays in memory for the log, and
            // each request gets a trimmed view.
            val fitted = ContextBudget.fit(
                messages,
                ContextBudget.Limits(maxTokens = settings.contextBudget),
            )
            if (fitted.trimmed) {
                store.appendLog(logLine("context", fitted.explain()))
            }
            val response = try {
                client.chat(fitted.messages, menu, phase)
            } catch (e: Exception) {
                bus.emit(AgentEvent.Log("فشل الاتصال بالموديل: ${e.message}", LogLevel.ERROR))
                store.appendLog(logLine("llm_error", e.message.orEmpty()))
                recordRun(
                    startedAt, RunMetrics.Outcome.PROVIDER_ERROR, step,
                    toolCalls, toolErrors, denials, messages, modelMs,
                )
                return
            }

            modelMs += response.elapsedMs
            if (response.content.isNotBlank()) {
                bus.emit(AgentEvent.Log(response.content))
            }
            if (settings.showRouting) {
                store.appendLog(logLine("route", "step=$step phase=${phase.name} via=${response.providerLabel}"))
            }

            if (response.toolCalls.isEmpty()) {
                bus.emit(AgentEvent.Answer(response.content))
                messages += ChatMessage.assistant(response.content)
                persistTurn(task, response.content, messages)
                recordRun(
                    startedAt, RunMetrics.Outcome.ANSWERED, step,
                    toolCalls, toolErrors, denials, messages, modelMs,
                )
                // The run finished with an answer rather than an error: this is exactly
                // the evidence the learning loop needs, so it books a lesson in the
                // background without making the user wait for it.
                scheduleLessonLearning(step)
                return
            }

            messages += ChatMessage.assistant(response.content, response.toolCalls)

            for (call in response.toolCalls) {
                if (job?.isCancelled == true) return
                bus.emit(AgentEvent.ToolStarted(call.name, call.arguments.toString()))
                store.appendLog(logLine("tool_start", "${call.name} ${call.arguments}"))

                toolCalls++
                val result = registry.invoke(call.name, call.arguments, settings.autonomy) { name, risk ->
                    permissions.approve(name, call.arguments.toString(), risk, settings.autonomy)
                }
                if (result.startsWith("DENIED")) denials++
                if (result.startsWith("ERROR")) toolErrors++

                bus.emit(AgentEvent.ToolFinished(call.name, result))
                store.appendLog(logLine("tool_end", "${call.name} -> ${result.take(300)}"))

                // Remember the most recently used tool first; the selector keeps these
                // around for a few steps so a burst of actions doesn't lose its tools.
                recentTools.remove(call.name)
                recentTools.add(0, call.name)
                while (recentTools.size > ToolSelector.STICKY_STEPS) {
                    recentTools.removeAt(recentTools.size - 1)
                }
                lastToolResult = result
                messages += ChatMessage.tool(call.id, call.name, result.take(4000))
            }

            // If a tool captured the screen, hand the picture to the model on its
            // very next step, as a multimodal user message.
            val vision = ai.djb.agent.tools.PendingVision.drain()
            if (vision != null && !settings.visionEnabled) {
                bus.emit(AgentEvent.Log("التُقطت صورة لكنها لم تُرسل: الرؤية معطّلة في الإعدادات.", LogLevel.WARN))
            }
            vision?.takeIf { settings.visionEnabled }?.let { (image, question) ->
                bus.emit(AgentEvent.Log("أرسل صورة الشاشة إلى الموديل (${image.size / 1024} كيلوبايت)."))
                messages += ChatMessage.userWithImage(
                    "هذه صورة الشاشة الحالية. $question",
                    image,
                )
            }
        }

        val note = "وصلت للحد الأقصى من الخطوات ($maxSteps). المهمة قد تكون غير مكتملة."
        bus.emit(AgentEvent.Log(note, LogLevel.WARN))
        bus.emit(AgentEvent.Answer(note))
        // Hitting the ceiling is the agent's own failure, not the user's or the network's,
        // so it gets its own outcome instead of being lumped in with "failed".
        recordRun(
            startedAt, RunMetrics.Outcome.STEP_CEILING, step,
            toolCalls, toolErrors, denials, messages, modelMs,
        )
    }

    /**
     * Writes one run record, and says in the log what it wrote.
     *
     * Token counts are **estimates** from the payloads actually sent, not the provider's
     * `usage` field: parsing that is provider-specific and fails silently, and a
     * confidently wrong number would poison the promotion arithmetic. The log line says
     * "تقديري" so nobody later mistakes it for billing.
     */
    private fun recordRun(
        startedAt: Long,
        outcome: RunMetrics.Outcome,
        steps: Int,
        toolCalls: Int,
        toolErrors: Int,
        denials: Int,
        messages: List<ChatMessage>,
        modelMs: Long = 0,
    ) {
        runCatching {
            // Input estimate: everything the model was shown. Output: what it produced.
            val inputTokens = messages.filter { it.role != Role.ASSISTANT }
                .sumOf { ContextBudget.estimateTokens(it.content) }
            val outputTokens = messages.filter { it.role == Role.ASSISTANT }
                .sumOf { ContextBudget.estimateTokens(it.content) }
            val record = RunMetrics.RunRecord(
                at = System.currentTimeMillis(),
                outcome = outcome,
                steps = steps,
                toolCalls = toolCalls,
                toolErrors = toolErrors,
                denials = denials,
                tokensIn = inputTokens,
                tokensOut = outputTokens,
                durationMs = System.currentTimeMillis() - startedAt,
                modelMs = modelMs,
            )
            metrics.append(record)
            val records = metrics.records()
            store.appendLog(
                logLine("metrics", "${outcome.name} steps=$steps tools=$toolCalls " +
                    "errors=$toolErrors tokens≈${inputTokens + outputTokens} model=${modelMs}ms")
            )
            bus.emit(AgentEvent.Log(RunMetrics.headline(records)))
        }.onFailure {
            // Telemetry must never be the reason a task fails.
            store.appendLog(logLine("metrics_error", it.message.orEmpty()))
        }
    }

    private fun shellCapability(): String = runCatching {
        ai.djb.agent.tools.ShellBridge(this.app).capability().name
    }.getOrDefault("UNKNOWN")

    private fun restoreShortTermMemory(): List<ChatMessage> {
        val arr = store.readArray("turns.json")
        if (arr.length() == 0) return emptyList()
        val out = ArrayList<ChatMessage>()
        // Keep the last two exchanges for continuity without blowing the context window.
        for (i in maxOf(0, arr.length() - 2) until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            obj.optString("user").takeIf { it.isNotBlank() }?.let { out += ChatMessage.user(it) }
            obj.optString("assistant").takeIf { it.isNotBlank() }?.let { out += ChatMessage.assistant(it) }
        }
        return out
    }

    private fun persistTurn(task: String, answer: String, messages: List<ChatMessage>) {
        val arr = store.readArray("turns.json")
        arr.put(JSONObject().apply {
            put("user", task)
            put("assistant", answer)
            put("at", System.currentTimeMillis())
            put("steps", messages.count { it.role == Role.TOOL })
        })
        store.writeArray("turns.json", JSONArray().apply {
            val start = maxOf(0, arr.length() - 20)
            for (i in start until arr.length()) put(arr.optJSONObject(i) ?: JSONObject())
        })
        store.writeObject("last_context.json", JSONObject().put("messages", messages.size))
    }

    /**
     * Learns a lesson from this run after it ends.
     *
     * Deliberately post-hoc and non-blocking: the answer is already delivered, and the
     * model call needed to distil a lesson must never delay or fail a user's task. It
     * runs on its own scope so cancelling the conversation does not cancel the learning,
     * and every failure is swallowed into a log line rather than surfaced as an error.
     */
    private fun scheduleLessonLearning(steps: Int) {
        if (!settings.selfImprove || !settings.autoLearn) return
        // A single tool call teaches nothing worth a model round-trip.
        if (steps < 3) return

        scope.launch {
            runCatching {
                val lesson = lessons.learnFromLastRun()
                if (lesson != null) {
                    bus.emit(AgentEvent.Log("تعلّمت درسًا: ${lesson.text}"))
                    store.appendLog(logLine("lesson", lesson.text.take(300)))
                }
                // After learning comes reflecting: a diary entry in its own voice. Runs
                // only when a soul exists, so an un-named install never pretends to one.
                if (soul.identity() != null && settings.soulReflect) {
                    lessons.reflect(soul)?.let { entry ->
                        bus.emit(AgentEvent.Log("كتبت في مذكرتي: ${entry.text.take(160)}"))
                        store.appendLog(logLine("diary", entry.text.take(300)))
                    }
                }
            }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                store.appendLog(logLine("lesson_error", e.message.orEmpty()))
            }
        }
    }

    private fun logLine(kind: String, text: String) = JSONObject().apply {
        put("at", System.currentTimeMillis())
        put("kind", kind)
        put("text", text)
    }.toString()

    fun shutdown() {
        scope.cancel()
    }
}
