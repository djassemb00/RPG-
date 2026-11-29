package ai.djb.agent.core

import org.json.JSONObject

enum class Autonomy {
    /** Every MEDIUM/HIGH risk action waits for a tap. */
    ASK,

    /** MEDIUM actions run freely, HIGH still asks. */
    BALANCED,

    /** Everything runs; only use while watching the screen. */
    FULL,
}

/**
 * User-facing configuration. The API key never leaves the app's private storage
 * and is excluded from logs and from the model's own view.
 */
class SettingsStore(private val store: JsonStore) {

    private val file = "settings.json"

    private fun json(): JSONObject = store.readObject(file)

    var apiBaseUrl: String
        get() = json().optString("api_base_url", "https://api.openai.com/v1")
        set(value) = put("api_base_url", value.trim().trimEnd('/'))

    var apiKey: String
        get() = json().optString("api_key")
        set(value) = put("api_key", value.trim())

    var model: String
        get() = json().optString("model", "gpt-4o-mini")
        set(value) = put("model", value.trim())

    var maxSteps: Int
        get() = json().optInt("max_steps", 12)
        set(value) = put("max_steps", value.coerceIn(1, 60))

    var temperature: Double
        get() = json().optDouble("temperature", 0.3)
        set(value) = put("temperature", value.coerceIn(0.0, 1.5))

    var autonomy: Autonomy
        get() = runCatching { Autonomy.valueOf(json().optString("autonomy", "ASK")) }
            .getOrDefault(Autonomy.ASK)
        set(value) = put("autonomy", value.name)

    var selfImprove: Boolean
        get() = json().optBoolean("self_improve", true)
        set(value) = put("self_improve", value)

    var agentName: String
        get() = json().optString("agent_name", "djb")
        set(value) = put("agent_name", value.trim().ifBlank { "djb" })

    /** Log which model served each phase — useful when tuning cost. */
    var showRouting: Boolean
        get() = json().optBoolean("show_routing", true)
        set(value) = put("show_routing", value)

    /**
     * Run continuously in the background, with a permanent notification.
     *
     * Off by default: this is the only setting that costs battery, and enabling it must be
     * a decision the owner took after reading what it costs — never a default.
     */
    var backgroundService: Boolean
        get() = json().optBoolean("background_service", false)
        set(value) = put("background_service", value)

    /**
     * Whether the foreground service currently claims to be running.
     *
     * Persisted only so a stale flag can be detected and cleared: the service itself is the
     * source of truth, and `onDestroy` resets this.
     */
    var foregroundRunning: Boolean
        get() = json().optBoolean("foreground_running", false)
        set(value) = put("foreground_running", value)

    /**
     * Let the pupil answer from what it has learned, instead of always calling a provider.
     *
     * On by default because it costs nothing to leave on: with an empty memory it never
     * matches anything, so every task still goes to the teacher. It only starts to matter
     * once real lessons accumulate. See [Mentorship].
     */
    var pupilEnabled: Boolean
        get() = json().optBoolean("pupil_enabled", true)
        set(value) = put("pupil_enabled", value)

    /**
     * Ask the provider to grade the pupil's solo answers.
     *
     * This is the only source of the evidence independence is earned on. Turning it off
     * stops the ladder entirely — the pupil keeps answering, but nothing is ever graded,
     * so nothing is ever earned.
     */
    var pupilReview: Boolean
        get() = json().optBoolean("pupil_review", true)
        set(value) = put("pupil_review", value)

    /**
     * Answer from an on-device model when one is installed and verified.
     *
     * Off by default, and independent of [pupilEnabled]: the distilled memory costs nothing
     * and cannot be wrong in the ways a small model can, so the two switches are separate
     * decisions rather than one.
     */
    var localModelEnabled: Boolean
        get() = json().optBoolean("local_model_enabled", false)
        set(value) = put("local_model_enabled", value)

    /**
     * Let the agent work on itself at night, when the phone is idle.
     *
     * Off by default, and the mode it runs in is decided by its own track record — never
     * by this flag. See [NightShift].
     */
    var nightShift: Boolean
        get() = json().optBoolean("night_shift", false)
        set(value) = put("night_shift", value)

    /** Local hour the night window opens (0-23). */
    var nightStartHour: Int
        get() = json().optInt("night_start_hour", 1)
        set(value) = put("night_start_hour", value.coerceIn(0, 23))

    /** Local hour the night window closes (0-23), exclusive. */
    var nightEndHour: Int
        get() = json().optInt("night_end_hour", 5)
        set(value) = put("night_end_hour", value.coerceIn(0, 23))

    /** Epoch millis of the last interaction, used to measure idleness honestly. */
    var lastUserInteractionAt: Long
        get() = json().optLong("last_interaction_at", 0)
        set(value) = put("last_interaction_at", value)

    /** Date (ISO) of the last night shift, so it runs at most once per night. */
    var nightRanOn: String
        get() = json().optString("night_ran_on", "")
        set(value) = put("night_ran_on", value)

    /** Minutes already spent in tonight's shift. */
    var nightSessionMinutes: Int
        get() = json().optInt("night_session_minutes", 0)
        set(value) = put("night_session_minutes", value)

    /**
     * Read replies aloud.
     *
     * Off by default: a phone that starts talking in a pocket is alarming, and speech is
     * audible to everyone in the room in a way a screen is not.
     */
    var speakReplies: Boolean
        get() = json().optBoolean("speak_replies", false)
        set(value) = put("speak_replies", value)

    /** Whether the owner has already been shown the microphone explanation. */
    var voiceIntroSeen: Boolean
        get() = json().optBoolean("voice_intro_seen", false)
        set(value) = put("voice_intro_seen", value)

    /** Conversation budget in estimated tokens before older results are elided. */
    var contextBudget: Int
        get() = json().optInt("context_budget", 24000)
        set(value) = put("context_budget", value.coerceIn(4000, 200000))

    /**
     * Send only the tools relevant to the current step instead of all ~101.
     * Off restores the old behaviour (every tool, every call) for comparison.
     */
    var toolSelection: Boolean
        get() = json().optBoolean("tool_selection", true)
        set(value) = put("tool_selection", value)

    /** Allow sending screenshots to the model (costs image tokens). */
    var visionEnabled: Boolean
        get() = json().optBoolean("vision_enabled", true)
        set(value) = put("vision_enabled", value)

    /** Distil a lesson from each successful run without being asked. */
    var autoLearn: Boolean
        get() = json().optBoolean("auto_learn", true)
        set(value) = put("auto_learn", value)

    /**
     * Cloud worker base URL.
     *
     * Falls back to the endpoint compiled into the build, so a build that was given
     * SYNC_URL at build time syncs on first launch with nothing to configure. Falling back
     * (rather than writing a default into storage) matters: the user must still be able to
     * clear the field to turn sync off, and an explicit value always wins.
     */
    var cloudUrl: String
        get() = json().optString("cloud_url").ifBlank { BuildDefaults.SYNC_URL }
        set(value) = put("cloud_url", value.trim().trimEnd('/'))

    /**
     * Shared secret for the worker; never logged, never exported.
     *
     * Same fallback rule as the URL. This value is supplied at build time and must never be
     * committed: a token in a public repository is a token that has leaked.
     */
    var cloudToken: String
        get() = json().optString("cloud_token").ifBlank { BuildDefaults.SYNC_TOKEN }
        set(value) = put("cloud_token", value.trim())

    /**
     * Sync without being asked. On by default once the cloud is configured: the user asked
     * for "don't forget my data", which is a standing instruction, not a button press.
     */
    var autoSync: Boolean
        get() = json().optBoolean("auto_sync", true)
        set(value) = put("auto_sync", value)

    /**
     * An explicit "sync changed since last run" signal for the UI, so the screen can show
     * when it last happened instead of only when it last succeeded during this session.
     */
    fun lastSyncAt(): Long = store.readObject("sync_state.json").optLong("at", 0)

    /** Stable per-install id so several devices can share one cloud brain. */
    var cloudClientId: String
        get() = json().optString("cloud_client").ifBlank { "primary" }
        set(value) = put("cloud_client", value.trim().ifBlank { "primary" })

    /** Fine-grained GitHub token with Actions + Contents write. Never exported. */
    var githubToken: String
        get() = json().optString("github_token")
        set(value) = put("github_token", value.trim())

    /** owner/repo that holds this app's source. */
    var githubRepo: String
        get() = json().optString("github_repo")
        set(value) = put("github_repo", value.trim().removePrefix("https://github.com/").trimEnd('/'))

    var githubBranch: String
        get() = json().optString("github_branch", "main")
        set(value) = put("github_branch", value.trim().ifBlank { "main" })

    var githubWorkflow: String
        get() = json().optString("github_workflow", "self-build.yml")
        set(value) = put("github_workflow", value.trim().ifBlank { "self-build.yml" })

    /** Write a diary entry in its own voice after a successful run. */
    var soulReflect: Boolean
        get() = json().optBoolean("soul_reflect", true)
        set(value) = put("soul_reflect", value)

    var extraInstruction: String
        get() = json().optString("extra_instruction")
        set(value) = put("extra_instruction", value)

    val isConfigured: Boolean
        get() = apiKey.isNotBlank() && model.isNotBlank() && apiBaseUrl.isNotBlank()

    private fun put(key: String, value: Any) {
        val obj = json()
        obj.put(key, value)
        store.writeObject(file, obj)
    }

    /** Safe for logs / UI, never includes the key. */
    fun summary(): String =
        "model=$model base=$apiBaseUrl steps=$maxSteps autonomy=${autonomy.name} " +
            "selfImprove=$selfImprove cloud=${if (cloudUrl.isNotBlank()) "on" else "off"} " +
            "selfBuild=${if (githubToken.isNotBlank()) "on" else "off"}"
}

/**
 * Values compiled into the build, read in one place.
 *
 * Wrapped so a unit test can assert the fallback works without an Android runtime, and so
 * the "is this configured?" question is answered by one expression rather than three.
 */
object BuildDefaults {
    val SYNC_URL: String = runCatching { ai.djb.agent.BuildConfig.SYNC_URL }.getOrDefault("")
    val SYNC_TOKEN: String = runCatching { ai.djb.agent.BuildConfig.SYNC_TOKEN }.getOrDefault("")
}
