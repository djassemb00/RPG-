package ai.djb.agent.core

import org.json.JSONObject

/**
 * Startup self-check. Evaluates the conditions that would make the agent silently
 * useless, and gives the safety valve a real signal to act on.
 *
 * The distinction matters: "no API key yet" is a configuration state, not a fault —
 * rolling back because a user hasn't pasted a key would undo their work for no reason.
 * A fault is something the *app* got wrong, so those are the only triggers.
 */
class HealthCheck(
    private val store: JsonStore,
    private val settings: SettingsStore,
    private val providers: ProviderRegistry,
) {

    data class Report(
        val ok: Boolean,
        val faults: List<String>,
        val notes: List<String>,
    ) {
        fun summary(): String = buildString {
            append(if (ok) "سليم" else "به خلل (${faults.size})")
            if (notes.isNotEmpty()) {
                append(" · ملاحظات: ")
                append(notes.joinToString(" | "))
            }
            if (faults.isNotEmpty()) {
                append(" · الأخطاء: ")
                append(faults.joinToString(" | "))
            }
        }
    }

    /**
     * Runs the checks and records the outcome in the audit log. Called once at startup
     * and whenever the user asks for a check from the UI.
     */
    /**
     * Gathers the facts the capability audit needs.
     *
     * Every value here is something we can observe, never something we assume: the
     * honesty of the audit is exactly the honesty of this method.
     */
    fun capabilities(): CapabilityAudit.Facts {
        val registry = ToolRegistryHolder.tools()
        val slots = providers.load()
        return CapabilityAudit.Facts(
            providerConfigured = settings.isConfigured,
            providerEnabled = slots.any { it.enabled },
            // A provider that failed on the last run is not "broken forever": this only
            // downgrades the capability to partial, which is what the evidence supports.
            providerFailing = store.readLog(60).any { it.contains("\"kind\":\"llm_error\"") },
            accessibilityOn = ai.djb.agent.services.AgentAccessibilityService.instance() != null,
            // Shell support is probed lazily elsewhere; the registry's presence of the
            // tool is the observable fact this check can rely on without spawning work.
            shellAvailable = registry?.has("run_shell") == true && shellProviderAvailable(),
            // ADB pairing lives in the bridge, which needs a Context this class does not
            // hold; the app fills it in through [withDeviceFacts] before reporting.
            adbPaired = false,
            githubConfigured = settings.githubToken.isNotBlank() && settings.githubRepo.contains('/'),
            workflowRegistered = false,
            // Voice availability is an Android fact too; likewise filled in by the app.
            hasRecognizer = false,
            microphoneGranted = false,
            speakEnabled = settings.speakReplies,
        )
    }

    /**
     * Overlays the facts only the Application can observe.
     *
     * Kept separate so the pure judgement in [CapabilityAudit] stays testable and this
     * class never has to pretend a device fact it cannot see.
     */
    fun withDeviceFacts(
        facts: CapabilityAudit.Facts,
        adbPaired: Boolean = facts.adbPaired,
        workflowRegistered: Boolean = facts.workflowRegistered,
        hasRecognizer: Boolean = facts.hasRecognizer,
        microphoneGranted: Boolean = facts.microphoneGranted,
    ): CapabilityAudit.Facts = facts.copy(
        adbPaired = adbPaired,
        workflowRegistered = workflowRegistered,
        hasRecognizer = hasRecognizer,
        microphoneGranted = microphoneGranted,
    )

    /** Probes the shell without constructing a bridge that needs a Context. */
    private fun shellProviderAvailable(): Boolean = runCatching {
        ProcessBuilder("sh", "-c", "echo ok").start()
            .apply { waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }
            .inputStream.bufferedReader().readText().trim() == "ok"
    }.getOrDefault(false)

    fun run(): Report {
        val faults = ArrayList<String>()
        val notes = ArrayList<String>()

        // 1. State files must parse. A corrupt skills.json means the agent's learned
        //    behaviour is gone and every skill run will fail — that is a fault.
        for (name in listOf("skills.json", "rules.json", "memory.json", "settings.json")) {
            val raw = runCatching { java.io.File(store.privateDir(), name) }.getOrNull()
            if (raw != null && raw.exists() && raw.length() > 0) {
                val parsed = runCatching { JSONObject(raw.readText()) }.isSuccess ||
                    runCatching {
                        org.json.JSONArray(raw.readText())
                    }.isSuccess
                if (!parsed) faults.add("$name تالف — تعذّر تحليله")
            }
        }

        // 2. Skills must reference tools that still exist. After a patch removes or
        //    renames a tool, every skill using it breaks — better caught at startup.
        val registry = ToolRegistryHolder.tools()
        if (registry != null) {
            val known = registry.specs().map { it.name }.toSet()
            val broken = store.readSkills().filter { skill ->
                skill.steps.any { it.tool !in known }
            }
            if (broken.isNotEmpty()) {
                faults.add("${broken.size} مهارة تشير إلى أدوات غير موجودة: " +
                    broken.take(3).joinToString { it.name })
            }
        } else {
            faults.add("سجل الأدوات لم يُهيّأ")
        }

        // 3. Settings must be coherent. Not a fault if unconfigured, but a model name
        //    with spaces or an empty base URL will 404 on every call.
        if (settings.model.contains(' ')) notes.add("اسم الموديل يحتوي مسافة")
        if (settings.apiBaseUrl.isBlank()) notes.add("عنوان الـ API فارغ")
        if (!settings.isConfigured) notes.add("لم يُضبط مزوّد بعد")

        // 4. Provider chain must not be all-disabled while keys exist.
        val slots = providers.load()
        if (slots.isNotEmpty() && slots.none { it.enabled }) {
            faults.add("كل المزوّدين معطّلون — لن يعمل أي طلب")
        }

        // 5. Capabilities: report what is live and what one step stands in the way.
        //    Deliberately *notes*, not faults: an unmounted mic or an unregistered repo
        //    is the normal state of a fresh install, and treating it as a fault would
        //    cry wolf until the user learned to ignore the health line entirely.
        val facts = capabilities()
        val blocked = CapabilityAudit.audit(facts).filter { it.status == CapabilityAudit.Status.BLOCKED }
        if (blocked.isNotEmpty()) {
            notes.add("محجوب: " + blocked.joinToString("، ") { it.name.label })
        }
        CapabilityAudit.honestyNote(facts)?.let { notes.add(it) }

        val report = Report(faults.isEmpty(), faults, notes)
        store.appendLog(
            JSONObject().apply {
                put("at", System.currentTimeMillis())
                put("kind", "health")
                put("text", report.summary().take(400))
            }.toString()
        )
        return report
    }
}
