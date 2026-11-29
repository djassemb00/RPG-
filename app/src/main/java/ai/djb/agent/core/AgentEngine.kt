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

    /**
     * What the pupil learned, and how it is doing. Lazy for the same reason as [metrics]:
     * the constructor stays stable, and nothing is read from disk until a run needs it.
     */
    private val pupil by lazy { PupilStore(store) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runLock = Mutex()

    /**
     * How many solo answers the pupil has given.
     *
     * Not persisted, and that is deliberate: sampling restarts with the process, so a
     * pupil cannot arrange to be reviewed only on the tasks it finds easy. A fresh count
     * means the first answers after every restart are reviewed.
     */
    private var reviewCounter = 0

    /** A lesson the pupil used to answer, plus why it was allowed to. */
    private data class SoloAnswer(
        val text: String,
        val lesson: Mentorship.Lesson,
        val source: Mentorship.Source,
        val phase: Mentorship.Phase,
    )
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

            // --- the pupil answers first, when it has earned the right to -------------
            // Only on the opening step: a remembered plan is a plan, it cannot produce
            // tool results. Answering a tool turn from memory would fabricate them.
            if (step == 1) {
                soloAnswer(task)?.let { solo ->
                    bus.emit(AgentEvent.Log(solo.source.label))
                    bus.emit(AgentEvent.Answer(solo.text))
                    messages += ChatMessage.assistant(solo.text)
                    persistTurn(task, solo.text, messages)
                    recordRun(
                        startedAt, RunMetrics.Outcome.ANSWERED, step,
                        toolCalls, toolErrors, denials, messages, modelMs,
                    )
                    // Review is booked after delivery: a slow or failed grading costs a
                    // log line, never the user's answer.
                    maybeReview(task, solo, step)
                    return
                }
            }

            // --- the local model, when one is installed and has earned the task ---------
            // Ranked above the distilled memory because it can generalise over a lesson
            // rather than replay it verbatim. Ranked below nothing else: if it is not
            // ready, the pupil and then the provider answer exactly as before.
            if (step == 1) {
                localAnswer(task)?.let { answer ->
                    bus.emit(AgentEvent.Log("من نموذج الهاتف"))
                    bus.emit(AgentEvent.Answer(answer))
                    messages += ChatMessage.assistant(answer)
                    persistTurn(task, answer, messages)
                    recordRun(
                        startedAt, RunMetrics.Outcome.ANSWERED, step,
                        toolCalls, toolErrors, denials, messages, modelMs,
                    )
                    // Graded by the same supervisor as the pupil: the local model gets no
                    // easier standard than the memory it replaced.
                    superviseLocal(task, answer)
                    return
                }
            }

            // A student cannot answer aloud yet, but it must still be gradable: it drafts
            // in the background and the supervisor marks the draft. Without this the ladder
            // is unreachable — no answers means no grades means no promotion, ever.
            if (step == 1) rehearseIfStudent(task, allLessonMatch(task))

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
                // The teacher just answered: that pair is a lesson, if it was worth
                // reaching. A one-step answer that used no tool teaches a plan only if
                // there was a plan, so the threshold is the same as the lesson learner's.
                learnFromTeacher(task, response.content, steps = step, tools = recentTools.toList())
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
    // --- mentorship ---------------------------------------------------------------
    // The pupil answers from its own memory, the supervisor grades the result, and the
    // ladder between them is climbed on grades alone. See [Mentorship] for the policy;
    // this is only the wiring.

    /**
     * The pupil's attempt at a task, or null when the teacher must answer.
     *
     * Returns null in every case where answering alone would be worse than asking: no
     * match, a lesson with a losing record, or the pupil switched off. Silence means
     * "call the teacher", never "guess".
     */
    private fun soloAnswer(task: String): SoloAnswer? {
        if (!settings.pupilEnabled) return null
        // No provider means nothing to fall back on: a wrong solo answer would be the
        // last word, with no teacher left to correct it.
        if (!client.hasUsableProvider()) return null

        val lessons = runCatching { pupil.lessons() }.getOrElse { return null }
        if (lessons.isEmpty()) return null

        val match = Mentorship.bestMatch(lessons, task) ?: return null
        // A lesson that has failed more often than it worked is not knowledge.
        val reliability = match.reliability
        if (reliability != null && reliability < 0.5) return null
        // And a merely similar lesson is not enough to answer with. A plan learned for
        // "send Ahmed a message" still names Ahmed; reusing it for Sara scores well and
        // is simply wrong. Similar tasks are rehearsal material, not answers.
        if (!Mentorship.safeToAnswer(match, task)) return null

        val phase = runCatching { pupil.phase() }.getOrDefault(Mentorship.Phase.STUDENT)
        val source = Mentorship.chooseSource(phase, hasMatch = true)
        // A student is still a student: it rehearses, but the user's answer comes from the
        // teacher. Answering aloud before the first grade would be a guess shown as a plan.
        if (source == Mentorship.Source.TEACHER) return null

        return SoloAnswer(
            text = match.plan,
            lesson = match,
            source = source,
            phase = phase,
        )
    }

    /**
     * The on-device model's attempt, or null when the provider should answer.
     *
     * Four gates, each of which has failed in real use somewhere: the owner switched it on,
     * a file is present, that file still hashes to what the notebook printed, and an engine
     * exists to load it. Only then does the ladder get a vote — and a model cannot buy
     * independence with weights alone, so the phase check is the same one the memory obeys.
     */
    private suspend fun localAnswer(task: String): String? {
        if (!settings.localModelEnabled) return null
        // The engine belongs to the Application, not to this class: one runtime per process,
        // so a second engine is never loaded beside the first and doubling the memory.
        val runtime = runCatching { ai.djb.agent.AgentApp.get(app).localRuntime }.getOrNull()
            ?: return null
        if (!runtime.available()) return null

        val model = runtime.loaded() ?: return null
        val match = allLessonMatch(task) ?: return null
        val phase = runCatching { pupil.phase() }.getOrDefault(Mentorship.Phase.STUDENT)
        val mayAnswer = LocalModel.shouldAnswerLocally(
            enabled = settings.localModelEnabled,
            modelReady = true,
            phase = phase,
            hasMatch = Mentorship.safeToAnswer(match, task),
        )
        if (!mayAnswer) return null

        // Generation takes seconds. This is already a suspend context, so it yields properly
        // instead of pinning a thread while the owner waits.
        val answer = runCatching {
            runtime.generate(promptFor(task, match), maxTokens = 300).getOrNull()
        }.getOrNull()?.takeIf { it.isNotBlank() }

        // A model that loads but produces nothing is a bug, not a fallback: log it, then let
        // the pupil and the provider take the turn as if it were not installed.
        if (answer == null) store.appendLog(logLine("local_model_miss", model.id))
        return answer
    }

    /** The prompt handed to the local model: the lesson it must stay anchored to. */
    private fun promptFor(task: String, lesson: Mentorship.Lesson): String = buildString {
        appendLine("أنت وكيل أندرويد. لديك خطة نجحت سابقًا في مهمة قريبة من هذه.")
        appendLine("استعن بها ولا تخترع أدوات غير موجودة.")
        appendLine()
        appendLine("خطة سابقة: ${lesson.plan.take(600)}")
        appendLine()
        append("المهمة الآن: $task")
    }

    /**
     * Has the supervisor grade a local answer.
     *
     * Deliberately the same call site as pupil review: a local model graded by a lenient
     * standard would climb the ladder on its own say-so, which is precisely the failure
     * the ladder exists to prevent.
     */
    private fun superviseLocal(task: String, answer: String) {
        if (!settings.pupilReview || !client.hasUsableProvider()) return
        scope.launch {
            runCatching { grade(task, answer, lesson = null, kind = "local") }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    store.appendLog(logLine("local_review_error", e.message.orEmpty()))
                }
        }
    }

    /** Records the teacher's answer as a lesson — no grading, just the plan that worked. */
    private fun learnFromTeacher(task: String, answer: String, steps: Int, tools: List<String>) {
        if (!settings.pupilEnabled) return
        if (steps < 3) return              // a one-shot reply is not a reusable plan
        if (answer.isBlank()) return

        scope.launch {
            runCatching {
                pupil.learn(
                    Mentorship.Lesson(
                        task = task,
                        plan = answer,
                        tools = tools,
                        createdAt = System.currentTimeMillis(),
                        successes = 1,
                    )
                )
                store.appendLog(logLine("pupil_learn", task.take(120)))
            }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                store.appendLog(logLine("pupil_learn_error", e.message.orEmpty()))
            }
        }
    }

    /**
     * Asks the supervisor to grade a solo answer, after the user already has it.
     *
     * Runs on the engine scope, and reviews only a sample once the pupil is independent:
     * reviewing every answer would make independence decorative, and reviewing none
     * would make it unchecked. A verdict that is not clearly affirmative counts as an
     * error — a false "correct" is worse than a false "wrong", because it inflates the
     * very number the ladder is built on.
     */
    private fun maybeReview(task: String, solo: SoloAnswer, step: Int) {
        if (!settings.pupilReview) return
        if (!client.hasUsableProvider()) return

        reviewCounter += 1
        if (!Mentorship.needsReview(solo.phase, reviewCounter)) {
            // Not sampled: the answer still counts as applied, so its lesson keeps a record.
            scope.launch {
                runCatching { pupil.recordApplication(solo.lesson, ok = true) }
            }
            return
        }

        scope.launch {
            runCatching { grade(task, solo.text, solo.lesson, kind = "review") }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    store.appendLog(logLine("pupil_review_error", e.message.orEmpty()))
                }
        }
    }

    /**
     * The pupil drafts an answer it will never show, so the supervisor can grade it.
     *
     * Nothing here reaches the user: the draft is thrown away the moment it is marked. Its
     * only product is evidence, which is exactly what a student lacks.
     */
    private fun rehearseIfStudent(task: String, match: Mentorship.Lesson?) {
        if (!settings.pupilEnabled || !settings.pupilReview) return
        if (!client.hasUsableProvider()) return

        val phase = runCatching { pupil.phase() }.getOrDefault(Mentorship.Phase.STUDENT)
        reviewCounter += 1
        if (!Mentorship.needsRehearsal(phase, reviewCounter)) return

        // With no close lesson the pupil has nothing to draft from. Making one up would
        // produce a graded answer to a question it was never taught, and a "correct" on a
        // guess is the one grade that must never be recorded.
        val lesson = match ?: return

        scope.launch {
            runCatching {
                val draft = client.chat(
                    listOf(
                        ChatMessage.system(REHEARSE_PROMPT),
                        ChatMessage.user(
                            "المهمة: $task\n\nالخطة التي نجحت سابقًا في مهمة مشابهة:\n${lesson.plan}"
                        ),
                    ),
                    emptyList(),
                    AgentPhase.PLAN,
                ).content
                if (draft.isBlank()) return@runCatching
                grade(task, draft, lesson, kind = "rehearsal")
            }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                store.appendLog(logLine("pupil_rehearsal_error", e.message.orEmpty()))
            }
        }
    }

    /**
     * Has the supervisor mark one answer, and books the verdict as evidence.
     *
     * Shared by review and rehearsal so a draft and a delivered answer are judged by the
     * same standard — otherwise the pupil could learn to pass the easier of the two.
     */
    private suspend fun grade(
        task: String,
        answer: String,
        lesson: Mentorship.Lesson?,
        kind: String,
    ) {
        val verdict = client.chat(
            listOf(
                ChatMessage.system(REVIEW_PROMPT),
                ChatMessage.user("المهمة: $task\n\nالإجابة:\n$answer"),
            ),
            emptyList(),
            AgentPhase.PLAN,
        ).content.trim()

        val correct = verdict.startsWith("صحيح") || verdict.lowercase().startsWith("correct")
        pupil.recordGrading(correct)
        lesson?.let { pupil.recordApplication(it, ok = correct) }
        store.appendLog(
            logLine("pupil_$kind", (if (correct) "confirmed" else "corrected") + ": " + verdict.take(200))
        )
        emitPhase(pupil.phase())
    }

    /** The closest lesson covering this task, if any clears the match threshold. */
    private fun allLessonMatch(task: String): Mentorship.Lesson? =
        runCatching { Mentorship.bestMatch(pupil.lessons(), task) }.getOrNull()

    /** Tells the user when a grade moved the ladder, in the same voice as everything else. */
    private fun emitPhase(phase: Mentorship.Phase) {
        val p = runCatching { pupil.progress() }.getOrNull() ?: return
        bus.emit(AgentEvent.Log(Mentorship.report(phase, p).lineSequence().first()))
    }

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

    private companion object {
        /**
         * The supervisor's instruction. Asks for a verdict first, because the parser
         * reads the first word, and demands a reason so a lazy "correct" is visible in
         * the log when it happens.
         */
        /**
         * The rehearsal instruction. Asks for an attempt, not for the final answer: the
         * draft exists to be wrong in private rather than wrong in public.
         */
        const val REHEARSE_PROMPT =
            "أنت تلميذ تدرّب على مهمة تشبه مهمة نجحت سابقًا. استعن بالخطة السابقة وأعد صياغة " +
                "خطة تصلح للمهمة الجديدة. كن مختصرًا ومحددًا في خطوات قابلة للتنفيذ."

        const val REVIEW_PROMPT =
            "أنت مشرف صارم. أمامك مهمة وإجابة أعطاها تلميذ من ذاكرته دون استشارتك. " +
                "أجب في سطرين: ابدأ بكلمة «صحيح» إن كانت الإجابة تُنجز المهمة فعلًا، أو «خطأ» إن كان فيها نقص أو خطأ. " +
                "ثم اذكر السبب بإيجاز. لا تجامل: الإجابة الناقصة خطأ."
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
