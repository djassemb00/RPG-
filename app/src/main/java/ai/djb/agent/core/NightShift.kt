package ai.djb.agent.core

/**
 * When the agent may work on itself without being watched.
 *
 * The request was: "use the phone's full capabilities to develop itself at night, fifteen
 * minutes after the phone stops being used". Every part of that sentence needs a guard,
 * because an agent that rewrites itself at 3 a.m. with nobody looking is the single most
 * dangerous thing this project could do — more than device control, more than shell.
 *
 * So the window is not "night". It is the intersection of seven conditions, and all of
 * them must hold before a single token is spent:
 *
 *  1. **The owner turned the shift on.** Off by default; nothing starts itself.
 *  2. **The screen is off and the phone is idle** for the stated grace period. A phone in
 *     a pocket at a party still counts as "not being used" to a naive sensor — so idle is
 *     measured from the last interaction, not from a clock.
 *  3. **It is actually night**, by a window the owner set, not by assumption.
 *  4. **The battery can pay for it.** A night spent flattening the phone means no alarm
 *     clock, no calls, and one very angry owner.
 *  5. **It is charging** (or the owner explicitly accepted otherwise).
 *  6. **Autonomy has been earned.** A weak track record means the shift runs in *propose*
 *     mode, which writes nothing to the app's code.
 *  7. **The session is time-boxed** and it stops on its own.
 *
 * The core decision is deliberately a pure function of plain values: it decides whether an
 * agent may rewrite its own source, and that must be testable without a phone.
 */
object NightShift {

    /** How long the phone must be untouched before the shift may begin. */
    const val IDLE_GRACE_MINUTES = 15

    /** The maximum a single night's session may run. */
    const val MAX_SESSION_MINUTES = 90

    /** Minimum battery to start. Below this, nothing is worth a dead phone. */
    const val MIN_BATTERY_PERCENT = 40

    /**
     * What the shift is allowed to *do*, which is the real safety decision.
     *
     * The distinction is not cosmetic: PROPOSE writes suggestions the owner reads in the
     * morning, while APPLY changes the app's own source and starts a build.
     */
    enum class Mode {
        /** Read its own code and record what it would change. Changes nothing. */
        PROPOSE,

        /** Generate patches, run them through the sandbox, and stage a build. */
        APPLY,
    }

    data class Window(
        /** Local hour when night begins, 0-23. */
        val startHour: Int = 1,
        /** Local hour when it must stop, 0-23. */
        val endHour: Int = 5,
        /** Idle minutes required before starting. */
        val idleMinutes: Int = IDLE_GRACE_MINUTES,
        val minBattery: Int = MIN_BATTERY_PERCENT,
        val requireCharging: Boolean = true,
    )

    /** Everything the decision needs. All observable facts, never assumptions. */
    data class State(
        val enabled: Boolean = false,
        val nowMinutes: Int = 0,
        val screenOff: Boolean = false,
        val deviceIdle: Boolean = false,
        val idleForMinutes: Int = 0,
        val batteryPercent: Int = 100,
        val charging: Boolean = false,
        val autonomy: Autonomy = Autonomy.ASK,
        val runsRecorded: Int = 0,
        val successRate: Double = 0.0,
        val sessionMinutesSoFar: Int = 0,
        /** A shift already ran tonight; one per night is enough. */
        val alreadyRanTonight: Boolean = false,
    )

    sealed class Decision {
        /** Not now, and the reason is worth showing rather than hiding. */
        data class Wait(val reason: String) : Decision()

        /** Run, in [mode]. */
        data class Run(val mode: Mode, val reason: String) : Decision()
    }

    /**
     * Chooses the mode, refusing to its default when evidence is thin.
     *
     * APPLY is only unlocked by the same arithmetic the promotion rule uses: 20 recorded
     * runs at 80%. Anything less runs PROPOSE, which cannot damage the app because it
     * writes suggestions, not source.
     */
    fun modeFor(state: State): Mode {
        val readiness = RunMetrics.promotionReadiness(
            syntheticRecords(state.runsRecorded, state.successRate)
        )
        return if (readiness.eligible) Mode.APPLY else Mode.PROPOSE
    }

    /**
     * Builds stand-in records so the existing promotion arithmetic can be reused.
     *
     * Deliberately reusing [RunMetrics.promotionReadiness] instead of re-deriving "20 runs
     * at 80%" here: a second copy of a safety threshold is a second copy that can drift.
     */
    private fun syntheticRecords(runs: Int, rate: Double): List<RunMetrics.RunRecord> {
        if (runs <= 0) return emptyList()
        val answered = (runs * rate).toInt().coerceIn(0, runs)
        return List(runs) { index ->
            RunMetrics.RunRecord(
                at = 0,
                outcome = if (index < answered) RunMetrics.Outcome.ANSWERED else RunMetrics.Outcome.STEP_CEILING,
                steps = 1, toolCalls = 1, toolErrors = 0, denials = 0,
                tokensIn = 0, tokensOut = 0,
            )
        }
    }

    /** Whether [nowMinutes] falls inside the night window, handling a window past midnight. */
    fun inWindow(nowMinutes: Int, window: Window): Boolean {
        val start = window.startHour * 60
        val end = window.endHour * 60
        val minute = ((nowMinutes % 1440) + 1440) % 1440
        return if (start <= end) {
            minute >= start && minute < end
        } else {
            // The normal case: 01:00 → 05:00 wraps nothing, but 23:00 → 04:00 does.
            minute >= start || minute < end
        }
    }

    /** The whole decision, in the order the guards matter. */
    fun decide(state: State, window: Window = Window()): Decision {
        if (!state.enabled) {
            return Decision.Wait("النوبة الليلية مطفأة. لن أبدأ من تلقاء نفسي.")
        }
        if (state.alreadyRanTonight) {
            return Decision.Wait("نوبة الليلة أُنجزت. مرة واحدة في الليلة تكفي — لا أستنزف الهاتف.")
        }
        if (state.sessionMinutesSoFar >= MAX_SESSION_MINUTES) {
            return Decision.Wait("بلغت حدّ ${MAX_SESSION_MINUTES} دقيقة هذه الليلة وتوقفت.")
        }
        if (!inWindow(state.nowMinutes, window)) {
            return Decision.Wait("خارج نافذة الليل المحددة.")
        }
        if (!state.screenOff) {
            return Decision.Wait("الشاشة مضاءة: لعلّك تستخدم الهاتف الآن.")
        }
        // Idleness has two witnesses and either is enough: the OS's own doze verdict, which
        // is stricter than we can be, or our own quiet timer. Requiring both would refuse a
        // phone that Android itself considers asleep, which is the situation the owner
        // actually described.
        if (!state.deviceIdle && state.idleForMinutes < window.idleMinutes) {
            return Decision.Wait(
                "لم يمرّ ${window.idleMinutes} دقيقة على آخر استخدام " +
                    "(حتى الآن ${state.idleForMinutes})."
            )
        }
        if (state.batteryPercent < window.minBattery) {
            return Decision.Wait(
                "البطارية ${state.batteryPercent}% وأحتاج ${window.minBattery}% على الأقل. " +
                    "هاتف ميّت أسوأ من تطوير مؤجّل."
            )
        }
        if (window.requireCharging && !state.charging) {
            return Decision.Wait("لست على الشاحن. لن أستهلك بطاريتك في العمل.")
        }

        val mode = modeFor(state)
        val reason = when (mode) {
            Mode.APPLY ->
                "سجلّي يسمح بالتعديل: ${state.runsRecorded} تشغيلًا بنجاح " +
                    "${(state.successRate * 100).toInt()}%."
            Mode.PROPOSE ->
                "سأقرأ وأقترح فقط، بلا تعديل. التعديل الذاتي يحتاج ٢٠ تشغيلًا بنجاح ٨٠%، " +
                    "ولدَيّ ${state.runsRecorded} بنجاح ${(state.successRate * 100).toInt()}%."
        }
        return Decision.Run(mode, reason)
    }

    /**
     * What the user is agreeing to. Shown before the switch, like the foreground service.
     */
    val consent: String = buildString {
        append("سيعمل الوكيل ليلًا بعد $IDLE_GRACE_MINUTES دقيقة من ترك الهاتف، ")
        append("ضمن نافذة تحدّدها، وحتى $MAX_SESSION_MINUTES دقيقة، ")
        append("بشرط الشاحن وبطارية $MIN_BATTERY_PERCENT% على الأقل. ")
        append("في البداية سيقرأ ويقترح فقط؛ ")
        append("التعديل الفعلي لا يُفتح إلا بعد ٢٠ تشغيلًا بنجاح ٨٠% — وهذا ما يقوله سجلّه، لا وعدًا.")
    }

    /** The limits, stated where the switch is, not discovered afterwards. */
    val limits: List<String> = listOf(
        "ما يبنيه الليل يُختبر في صندوق مغلق أولًا؛ وإن فشل البناء لا يُنشر شيء.",
        "التعديل لا يمسّ الملفات المحميّة (الصندوق، التراجع، الصلاحيات، النسخ الاحتياطي).",
        "أدوات الشاشة لا تعمل والشاشة مطفأة — لذلك النوبة للتطوير لا للتحكم بالجهاز.",
        "«إيقاف قسري» يوقف كل شيء، ولن أُعيد تشغيل نفسي بعده.",
    )
}
