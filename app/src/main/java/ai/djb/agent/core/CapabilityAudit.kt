package ai.djb.agent.core

/**
 * What the agent can *actually* do right now, and what stands in the way of the rest.
 *
 * The standing rule this serves: **never claim a capability is live when only a path to
 * it exists.** That rule is easy to state and hard to obey, because "live" depends on a
 * stack of conditions the agent cannot see most of the time — a key pasted, a permission
 * flipped in system settings, a service bound, a workflow registered on a branch it does
 * not control.
 *
 * So instead of a boolean per feature, every capability reports one of three states and
 * the single thing that is missing. "Blocked" is deliberately not an error: an unbounded
 * mic or an unconfigured repo is the normal state of a fresh install, and calling that a
 * fault would make the health check cry wolf until the user ignores it.
 */
/**
 * Holds the latest observed facts so any layer — a tool, the UI — can read them without
 * holding a reference to the Application or re-probing the device.
 *
 * Mirrors [ToolRegistryHolder] deliberately: one pattern for "the app publishes a fact,
 * the rest of the process reads it", instead of each caller inventing its own.
 */
object CapabilityFactsHolder {
    @Volatile
    private var facts: CapabilityAudit.Facts? = null

    fun publish(value: CapabilityAudit.Facts) {
        facts = value
    }

    fun current(): CapabilityAudit.Facts? = facts
}

object CapabilityAudit {

    /** The five capabilities built in this project, in the order the user met them. */
    enum class Name(val label: String) {
        BRAIN("العقل: مزوّد وموديل"),
        SCREEN("الشاشة: قراءة ونقر"),
        SHELL("الطرفية: أوامر النظام"),
        SELF_BUILD("البناء الذاتي: تعديل كودك"),
        VOICE("الصوت: سماع وقراءة"),
        BACKGROUND("الخلفية: عمل والمحادثة مغلقة"),
        NIGHT_SHIFT("النوبة الليلية: تطوير ذاتي بلا مراقبة"),
        MENTORSHIP("التعلّم من المزوّد: تلميذ ثم مستقل ثم ناضج"),
        LOCAL_MODEL("النموذج المحلي: جواب من الهاتف بلا إنترنت"),
    }

    enum class Status { LIVE, PARTIAL, BLOCKED }

    /**
     * Everything the audit needs to know, gathered by the caller.
     *
     * A plain data class rather than direct reads, so the judgement can be tested without
     * Android, a network, or a filesystem — and so the caller stays honest: every input
     * here is a fact, not an inference.
     */
    data class Facts(
        val providerConfigured: Boolean = false,
        val providerEnabled: Boolean = false,
        /** Any of the last few runs failed at the provider. */
        val providerFailing: Boolean = false,
        val accessibilityOn: Boolean = false,
        val shellAvailable: Boolean = false,
        val adbPaired: Boolean = false,
        val githubConfigured: Boolean = false,
        val workflowRegistered: Boolean = false,
        val hasRecognizer: Boolean = false,
        val microphoneGranted: Boolean = false,
        val speakEnabled: Boolean = false,
        val backgroundEnabled: Boolean = false,
        val backgroundRunning: Boolean = false,
        val nightShiftEnabled: Boolean = false,
        /** Null when the shift is off; PROPOSE/APPLY when it is on. */
        val nightShiftMode: NightShift.Mode? = null,
        val pupilEnabled: Boolean = false,
        /** The rung the pupil has actually reached. */
        val pupilPhase: Mentorship.Phase = Mentorship.Phase.STUDENT,
        val pupilLessons: Int = 0,
        /** The owner chose a local model. */
        val localModelChosen: Boolean = false,
        /** A weights file is present AND its hash matched on the last check. */
        val localModelVerified: Boolean = false,
        /** An engine is actually installed that can load the file. */
        val localEngineInstalled: Boolean = false,
    )

    data class Capability(
        val name: Name,
        val status: Status,
        /** What works today, in the user's terms. Empty when nothing does. */
        val works: String = "",
        /** The one thing standing in the way, phrased as something a person can do. */
        val missing: String = "",
    ) {
        /** A single line for the UI and for the agent's own report. */
        fun line(): String = when (status) {
            Status.LIVE -> "✅ ${name.label}: $works"
            Status.PARTIAL -> "◐ ${name.label}: $works — ناقص: $missing"
            Status.BLOCKED -> "⛔ ${name.label}: $missing"
        }
    }

    private fun background(f: Facts): Capability = when {
        f.backgroundRunning -> Capability(
            Name.BACKGROUND, Status.LIVE,
            works = "أعمل الآن والمحادثة مغلقة، مع إشعار دائم وفيه زر إيقاف",
        )
        f.backgroundEnabled -> Capability(
            Name.BACKGROUND, Status.PARTIAL,
            works = "مفعّل لكنه غير عامل حاليًا",
            missing = "سيعمل عند فتح التطبيق. المهام المجدولة تعمل بلا واجهة في كل الأحوال.",
        )
        else -> Capability(
            Name.BACKGROUND, Status.PARTIAL,
            works = "المهام المجدولة تعمل بلا واجهة (بحد أدنى ١٥ دقيقة)",
            missing = "العمل المتصل يحتاج تفعيله من الإعدادات: يستهلك بطارية، فلا أفعّله بنفسي.",
        )
    }

    private fun nightShift(f: Facts): Capability = when {
        !f.nightShiftEnabled -> Capability(
            Name.NIGHT_SHIFT, Status.BLOCKED,
            missing = "مطفأة. لن أطوّر نفسي ليلًا بلا إذنك — هذا أخطر ما يمكن أن أفعله.",
        )
        f.nightShiftMode == NightShift.Mode.APPLY -> Capability(
            Name.NIGHT_SHIFT, Status.PARTIAL,
            works = "أعمل ليلًا وأعدّل كودي داخل صندوق مغلق",
            // Even at full evidence this is never "live": a build must be installed.
            missing = "ما أبنيه يظهر بعد تثبيت النسخة الجديدة، وإن فشل البناء لا يُنشر شيء.",
        )
        else -> Capability(
            Name.NIGHT_SHIFT, Status.PARTIAL,
            works = "أعمل ليلًا في وضع الاقتراح فقط: أقرأ وأسجّل، ولا أكتب كودًا",
            missing = "التعديل الذاتي يحتاج ٢٠ تشغيلًا بنجاح ٨٠% — يُقاس من سجلّي لا يُمنح بإعداد.",
        )
    }

    /**
     * The mentorship ladder.
     *
     * Only INDEPENDENT and MATURE can read as live, and even then the wording says
     * "what it learned" rather than "everything" — independence here is per-task, and a
     * claim of general independence would be false.
     */
    private fun mentorship(f: Facts): Capability = when {
        !f.pupilEnabled -> Capability(
            Name.MENTORSHIP, Status.BLOCKED,
            missing = "مطفأ: كل مهمة تذهب إلى المزوّد، ولا أتعلّم من إجاباته.",
        )
        f.pupilLessons == 0 -> Capability(
            Name.MENTORSHIP, Status.PARTIAL,
            works = "جاهز للتعلّم: كل مهمة أنجزها المزوّد تصبح درسًا",
            missing = "لا دروس بعد. نفّذ مهمة واحدة وسأبدأ من عندها.",
        )
        f.pupilPhase == Mentorship.Phase.MATURE || f.pupilPhase == Mentorship.Phase.INDEPENDENT ->
            Capability(
                Name.MENTORSHIP, Status.LIVE,
                works = "أجيب وحدي عمّا تعلّمته (${f.pupilLessons} درسًا) والمزوّد يراجع عيّنة",
            )
        else -> Capability(
            Name.MENTORSHIP, Status.PARTIAL,
            works = "${f.pupilLessons} درسًا محفوظة، والمرحلة: ${Mentorship.phaseLabel(f.pupilPhase)}",
            missing = "الاستقلال يحتاج ١٢ درسًا و٨ إجابات مُقيَّمة بدقّة ٨٥% — يُقاس بالمراجعة لا بالوقت.",
        )
    }

    /**
     * The on-device model.
     *
     * Three separate things must all be true before this can read as live, and they are
     * separate on purpose: chosen (a decision), verified (a file that is what it claims),
     * installed engine (something that can execute it). Any two of the three produce a
     * model that looks present and answers nothing — the most confusing state of all.
     */
    private fun localModel(f: Facts): Capability = when {
        !f.localModelVerified -> Capability(
            Name.LOCAL_MODEL, Status.BLOCKED,
            missing = if (f.localModelChosen)
                "اخترت نموذجًا لكن الملف غير متحقق. درّبه بدفتر Colab وأدخل بصمة SHA-256."
            else
                "لا نموذج محلي. التدريب يحدث على GPU مستعار (Colab مجاني)، والهاتف يشغّل الناتج فقط.",
        )
        !f.localEngineInstalled -> Capability(
            Name.LOCAL_MODEL, Status.PARTIAL,
            works = "الأوزان جاهزة ومتحققة البصمة",
            missing = "محرّك التشغيل غير مثبّت في هذه النسخة — ملفات أصلية تُنزَّل اختياريًا.",
        )
        else -> Capability(
            Name.LOCAL_MODEL, Status.LIVE,
            works = "أجيب من نموذج على الهاتف بلا إنترنت ولا تكلفة، بعد أن يتفوّق على المزوّد في القياس",
        )
    }

    /**
     * Judges each capability.
     *
     * Ordering matters in one place: a failing provider is reported *before* accessibility
     * because when both are broken the user sees "the agent does nothing", and the brain is
     * the cause nine times out of ten.
     */
    fun audit(f: Facts): List<Capability> = listOf(
        brain(f),
        screen(f),
        shell(f),
        selfBuild(f),
        voice(f),
        background(f),
        nightShift(f),
        mentorship(f),
        localModel(f),
    )

    private fun brain(f: Facts): Capability = when {
        !f.providerConfigured -> Capability(
            Name.BRAIN, Status.BLOCKED,
            missing = "أضف مفتاح مزوّد واحدًا في «المزوّدون». بلا مفتاح لا يوجد وكيل.",
        )
        !f.providerEnabled -> Capability(
            Name.BRAIN, Status.BLOCKED,
            missing = "المزوّدون مضبوطون لكن كلهم معطّلون. فعّل واحدًا على الأقل.",
        )
        f.providerFailing -> Capability(
            Name.BRAIN, Status.PARTIAL,
            works = "المفتاح موجود والطلب يُرسل",
            missing = "آخر التشغيلات فشلت عند المزوّد — المفتاح أو الحصة أو الشبكة، لا الوكيل.",
        )
        else -> Capability(Name.BRAIN, Status.LIVE, works = "جاهز ويستجيب")
    }

    private fun screen(f: Facts): Capability = when {
        f.accessibilityOn -> Capability(Name.SCREEN, Status.LIVE, works = "أرى الشاشة وأنقر وأكتب")
        // ADB is a genuine second route to the same capability, so this is partial, not
        // blocked: saying "blocked" while a paired device could act would be a lie.
        f.adbPaired -> Capability(
            Name.SCREEN, Status.PARTIAL,
            works = "أتحكم عبر ADB المقترن فقط عند وجوده",
            missing = "فعّل خدمة Accessibility لتعمل بلا اقتران ولا كمبيوتر.",
        )
        else -> Capability(
            Name.SCREEN, Status.BLOCKED,
            missing = "فعّل خدمة Accessibility من إعدادات النظام، أو اقترن بـ ADB.",
        )
    }

    private fun shell(f: Facts): Capability = if (f.shellAvailable) {
        Capability(
            Name.SHELL, Status.PARTIAL,
            works = "أوامر sh داخل صندوق التطبيق",
            missing = "هذا ليس root ولا صلاحية نظام — الأوامر تعمل داخل حدود التطبيق فقط.",
        )
    } else {
        Capability(Name.SHELL, Status.BLOCKED, missing = "لا يوجد shell على هذا الجهاز.")
    }

    private fun selfBuild(f: Facts): Capability = when {
        !f.githubConfigured -> Capability(
            Name.SELF_BUILD, Status.BLOCKED,
            missing = "أضف توكن GitHub والمستودع في «السحابة».",
        )
        !f.workflowRegistered -> Capability(
            Name.SELF_BUILD, Status.BLOCKED,
            missing = "الـ workflow غير مسجّل: يجب أن يوجد ملفه على الفرع الافتراضي أولًا.",
        )
        else -> Capability(
            Name.SELF_BUILD, Status.PARTIAL,
            works = "أعدّل كودي وأبني نسخة جديدة",
            // The honest ending: a build is not a capability until it is installed.
            missing = "القدرة تظهر بعد تثبيت النسخة الجديدة، لا قبل ذلك.",
        )
    }

    private fun voice(f: Facts): Capability = when {
        !f.hasRecognizer -> Capability(
            Name.VOICE, Status.BLOCKED,
            missing = "هذا الجهاز لا يوفّر محرّك تعرّف على الكلام. الكتابة تعمل.",
        )
        !f.microphoneGranted -> Capability(
            Name.VOICE, Status.BLOCKED,
            missing = "إذن الميكروفون غير ممنوح — وهو قرارك أنت، لا أطلبه بنفسي.",
        )
        !f.speakEnabled -> Capability(
            Name.VOICE, Status.LIVE, works = "أسمعك وأحوّل كلامك إلى مهمة (القراءة الصوتية مطفأة)",
        )
        else -> Capability(Name.VOICE, Status.LIVE, works = "أسمعك وأجيب بصوت")
    }

    /** One paragraph the agent can read before promising anything. */
    fun report(f: Facts): String = buildString {
        val list = audit(f)
        list.forEach { appendLine(it.line()) }
        val live = list.count { it.status == Status.LIVE }
        appendLine()
        append("جاهز الآن: $live من ${list.size}. ")
        val blocked = list.filter { it.status == Status.BLOCKED }
        if (blocked.isEmpty()) {
            append("لا شيء محجوب.")
        } else {
            append("محجوب: " + blocked.joinToString("، ") { it.name.label })
        }
    }.trim()

    /**
     * The most important sentence in this file.
     *
     * A build that succeeded but was never installed changes nothing on the phone. The
     * agent must say this out loud rather than imply the capability already exists.
     */
    fun honestyNote(f: Facts): String? = when {
        !f.githubConfigured || !f.workflowRegistered -> null
        else -> "حتى لو نجح البناء، لا أملك القدرة الجديدة في هذه النسخة — تظهر بعد تثبيت النسخة الجديدة."
    }
}
