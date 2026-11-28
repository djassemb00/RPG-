package ai.djb.agent.core

/**
 * Picks the few tools worth sending on a given step, instead of all of them.
 *
 * The problem this solves: every model call shipped all ~101 specs — roughly eleven
 * kilobytes, about 3,650 tokens — on *every* step, even when the task was "what's my
 * battery level". That is both a cost and an accuracy problem: a long menu makes a
 * model pick the wrong dish, and it eats the context window before the real work starts.
 *
 * The rules, in priority order:
 *  1. **Always include** the core set ([ALWAYS]) — the agent must never lose the ability
 *     to read the screen, talk to the user, or stop.
 *  2. **Never include** an escalated tool unless its gate is satisfied — `run_shell` is
 *     useless without shell capability, ADB tools are useless when nothing is paired.
 *     Offering a dead tool is worse than offering none: the model calls it, waits, and
 *     burns a step.
 *  3. **Stickiness**: a tool used in the previous step stays available for [STICKY_STEPS]
 *     steps. Work happens in little bursts (tap → type → read → tap); dropping the tool
 *     the model just used forces it to re-derive a path it already found.
 *  4. **Lexical relevance** for the rest, scored against the task text, the last tool
 *     results, and the previous step's tool names. Arabic and English aliases both count,
 *     because the user writes Arabic and the tool names/descriptions are English.
 *  5. **Floor and ceiling**: never fewer than [MIN] (a menu too short leaves the agent
 *     stranded), never more than [MAX] (the whole point).
 *
 * Deterministic by construction: the same task and history always yield the same menu,
 * so a run is reproducible and a test can assert on it.
 */
object ToolSelector {

    /** Tools the agent always gets: orientation, speech, memory, and the escape hatch. */
    val ALWAYS: Set<String> = setOf(
        "read_screen",   // see the current UI
        "device_info",   // know where it is running
        "who_am_i",      // its own identity and state
        "remember",      // save what matters
        "recall",        // read it back
        "wait",          // pacing between UI actions
    )

    /** How many steps a previously-used tool keeps its slot. */
    const val STICKY_STEPS = 3

    /** Below this many candidates we widen instead of starving the model. */
    const val MIN = 14

    /** Hard ceiling on tools per call. */
    const val MAX = 28

    /**
     * Escalated tools and the environment facts they need.
     *
     * Key = tool name, value = the capability flag required. When the flag is false the
     * tool is withheld entirely. This keeps the "never claim a capability is live" rule
     * honest in the other direction too: a capability that *isn't* live is never offered.
     */
    val GATED: Map<String, Gate> = mapOf(
        "run_shell" to Gate.Shell,
        "shell_capability" to Gate.Shell,
        "adb_shell" to Gate.Adb,
        "adb_tap" to Gate.Adb,
        "adb_swipe" to Gate.Adb,
        "adb_text" to Gate.Adb,
        "adb_key" to Gate.Adb,
        "adb_launch" to Gate.Adb,
        "adb_read_screen" to Gate.Adb,
        "adb_screenshot" to Gate.Adb,
        "adb_connect" to Gate.Adb,
        "adb_disconnect" to Gate.Adb,
        "adb_packages" to Gate.Adb,
        "adb_current_app" to Gate.Adb,
        "adb_screen_size" to Gate.Adb,
        "adb_click_text" to Gate.Adb,
        "adb_status" to Gate.Adb,
    )

    /** A capability the environment either has or doesn't. */
    enum class Gate { Shell, Adb }

    /**
     * Bilingual alias table. The user speaks Arabic; the tool catalogue is English.
     * A term absent from this table still matches through the tool's own description,
     * so the table is an accelerator, not a requirement.
     */
    private val ALIASES: Map<String, List<String>> = mapOf(
        "screen" to listOf("read_screen", "look", "screen_text_only", "click_text", "click_index", "scroll"),
        "شاشة" to listOf("read_screen", "look", "screen_text_only", "click_text", "click_index", "scroll"),
        "انقر" to listOf("click_text", "click_index", "tap", "adb_tap", "adb_click_text"),
        "اضغط" to listOf("click_text", "click_index", "tap", "adb_tap", "adb_click_text", "system_button"),
        "tap" to listOf("click_text", "click_index", "tap", "adb_tap"),
        "click" to listOf("click_text", "click_index", "adb_click_text"),
        "اكتب" to listOf("write_text", "adb_text"),
        "type" to listOf("write_text", "adb_text"),
        "نص" to listOf("write_text", "read_screen", "screen_text_only"),
        "مرر" to listOf("swipe", "scroll", "adb_swipe"),
        "scroll" to listOf("swipe", "scroll", "adb_swipe"),
        "تطبيق" to listOf("launch_app", "list_apps", "adb_launch"),
        "app" to listOf("launch_app", "list_apps", "adb_launch"),
        "افتح" to listOf("launch_app", "open_url", "open_settings", "open_contacts", "adb_launch"),
        "open" to listOf("launch_app", "open_url", "open_settings", "open_contacts"),
        "رابط" to listOf("open_url", "web_fetch", "http_get"),
        "url" to listOf("open_url", "web_fetch", "http_get"),
        "بحث" to listOf("web_search", "source_search"),
        "search" to listOf("web_search", "source_search"),
        "انترنت" to listOf("web_search", "web_fetch", "http_get"),
        "صورة" to listOf("look", "capture_photo", "adb_screenshot"),
        "screenshot" to listOf("look", "adb_screenshot"),
        "كاميرا" to listOf("capture_photo"),
        "camera" to listOf("capture_photo"),
        "صوت" to listOf("set_volume", "media_control"),
        "volume" to listOf("set_volume", "media_control"),
        "منبه" to listOf("set_alarm", "set_timer", "set_volume", "toggle_setting"),
        "alarm" to listOf("set_alarm", "set_timer"),
        "اعداد" to listOf("open_settings", "toggle_setting", "device_info"),
        "settings" to listOf("open_settings", "toggle_setting"),
        "بطارية" to listOf("device_info", "toggle_setting"),
        "battery" to listOf("device_info"),
        "مهام" to listOf("schedule_task", "list_scheduled_tasks", "cancel_scheduled_task"),
        "schedule" to listOf("schedule_task", "list_scheduled_tasks", "cancel_scheduled_task"),
        "مهارة" to listOf("create_skill", "save_skill", "run_skill", "list_skills", "inspect_skill", "delete_skill"),
        "skill" to listOf("create_skill", "save_skill", "run_skill", "list_skills", "inspect_skill", "delete_skill"),
        "كود" to listOf("source_read", "source_search", "source_list", "self_patch", "sandbox_verify"),
        "code" to listOf("source_read", "source_search", "source_list", "self_patch", "sandbox_verify"),
        "حدث" to listOf("check_update", "download_update", "install_update", "update_status"),
        "update" to listOf("check_update", "download_update", "install_update", "update_status"),
        "نسخة" to listOf("export_backup", "inspect_backup", "check_update"),
        "backup" to listOf("export_backup", "inspect_backup"),
        "درس" to listOf("learn_lesson", "list_lessons", "training_stats"),
        "lesson" to listOf("learn_lesson", "list_lessons", "training_stats"),
        "تدريب" to listOf("export_training", "training_stats"),
        "أداء" to listOf("run_report", "growth_report", "training_stats"),
        "بناء" to listOf("self_build", "self_build_check", "self_build_status"),
        "workflow" to listOf("self_build_check", "self_build", "self_build_status"),
        "performance" to listOf("run_report", "growth_report"),
        "نجاح" to listOf("run_report", "growth_report"),
        "training" to listOf("export_training", "training_stats"),
        "نمو" to listOf("growth_report", "growth_improve", "growth_graduate"),
        "growth" to listOf("growth_report", "growth_improve", "growth_graduate"),
        "ذاكرة" to listOf("remember", "recall"),
        "memory" to listOf("remember", "recall"),
        "رسالة" to listOf("compose_sms", "compose_email"),
        "sms" to listOf("compose_sms"),
        "ايميل" to listOf("compose_email"),
        "email" to listOf("compose_email"),
        "مكالمة" to listOf("dial", "open_contacts"),
        "call" to listOf("dial", "open_contacts"),
        "جهات" to listOf("open_contacts"),
        "contacts" to listOf("open_contacts"),
        "شل" to listOf("run_shell", "shell_capability"),
        "shell" to listOf("run_shell", "shell_capability"),
        "adb" to listOf("adb_status", "adb_connect", "adb_shell"),
    )

    /** Facts about the environment that decide which gates open. */
    data class Environment(
        val shellAvailable: Boolean = false,
        val adbPaired: Boolean = false,
        val screenReadable: Boolean = true,
    )

    /**
     * Chooses the menu for one step.
     *
     * @param specs     every registered tool spec
     * @param task      the user's task, in their own words
     * @param recent    tool names used in the last few steps, newest first
     * @param lastResult the previous step's tool output, used for topical continuity
     * @param env       which escalated capabilities actually exist right now
     */
    fun select(
        specs: List<ToolSpec>,
        task: String,
        recent: List<String> = emptyList(),
        lastResult: String = "",
        env: Environment = Environment(),
    ): List<ToolSpec> {
        if (specs.isEmpty()) return emptyList()

        val allowed = specs.filter { isAllowed(it.name, env) }
        if (allowed.isEmpty()) return specs

        val byName = allowed.associateBy { it.name }
        val picked = LinkedHashMap<String, ToolSpec>()

        // 1. The core set survives everything, when it exists.
        for (name in ALWAYS) byName[name]?.let { picked[name] = it }

        // 2. Escalated tools the environment can actually serve.
        for (name in GATED.keys) byName[name]?.let { picked[name] = it }

        // 3. Sticky: what we just used stays, newest wins the ordering.
        for (name in recent.take(STICKY_STEPS)) byName[name]?.let { picked[name] = it }

        // 4. Relevance, best first.
        val haystack = (task + " " + lastResult.take(600)).lowercase()
        val scored = allowed
            .filterNot { picked.containsKey(it.name) }
            .map { spec -> spec to score(spec, haystack, recent) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<ToolSpec, Int>> { it.second }.thenBy { it.first.name })

        for ((spec, _) in scored) {
            if (picked.size >= MAX) break
            picked[spec.name] = spec
        }

        // 5. A menu too short strands the agent; widen with the plainest tools first.
        //    Over-selecting on an unfamiliar task is cheaper than a run that dead-ends.
        if (picked.size < MIN) {
            for (spec in allowed.sortedBy { it.name }) {
                if (picked.size >= MIN) break
                picked.putIfAbsent(spec.name, spec)
            }
        }

        return picked.values.take(MAX)
    }

    /** Whether a tool may be offered at all, given what the device can do. */
    fun isAllowed(name: String, env: Environment): Boolean = when (GATED[name]) {
        Gate.Shell -> env.shellAvailable
        Gate.Adb -> env.adbPaired
        null -> true
    }

    /**
     * Relevance score for one tool.
     *
     * Deliberately simple and explainable: exact name mention beats a word of the name
     * appearing, which beats an Arabic/English alias hit, which beats a description hit.
     * A tool used in the previous step gets a small bonus, because runs move in bursts.
     */
    private fun score(spec: ToolSpec, haystack: String, recent: List<String>): Int {
        var s = 0
        val name = spec.name

        if (haystack.contains(name)) s += 60
        for (word in name.split('_')) {
            if (word.length >= 3 && haystack.contains(word)) s += 12
        }

        for ((term, targets) in ALIASES) {
            if (!haystack.contains(term)) continue
            if (targets.contains(name)) s += 30
        }

        val desc = spec.description.lowercase()
        for (word in haystack.split(' ', ',', '.', '،', '\n', '؟', '?', '!')) {
            if (word.length < 3) continue
            if (desc.contains(word)) s += 4
        }

        if (recent.isNotEmpty() && recent.first() == name) s += 25
        return s
    }

    /** A short, human-readable account of why the menu came out this way (for logs). */
    fun explain(total: Int, chosen: List<ToolSpec>): String =
        "أدوات: $total متاحة → ${chosen.size} في هذه الخطوة"
}
