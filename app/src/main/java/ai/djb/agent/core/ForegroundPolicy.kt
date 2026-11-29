package ai.djb.agent.core

/**
 * The rules for the one thing that makes the agent run without stopping.
 *
 * A foreground service is the only mechanism Android honours for continuous work — and it
 * is also the exact shape a piece of spyware takes: a process that never sleeps, holds the
 * machine awake, and shows nothing the user did not ask for. So the decision is not
 * "can we run in the background", it is "under what conditions is that acceptable".
 *
 * The answer here is deliberately narrow, and every clause is testable:
 *
 *  1. **Off by default.** A user who never asks for it never gets it.
 *  2. **Visible.** The notification is ongoing and cannot be dismissed. An invisible
 *     foreground service is a contradiction: the "foreground" part exists so the user knows.
 *  3. **Time-boxed.** It stops on its own after a session. "Until I turn it off" is how a
 *     battery dies and how trust dies with it.
 *  4. **Stoppable from the notification.** Not buried in settings — one tap, where the
 *     evidence of it running is.
 *  5. **Never automatic after a reboot.** Starting a permanent service at boot without the
 *     user touching the phone is precisely the behaviour this project refuses elsewhere.
 */
object ForegroundPolicy {

    /** The service's session cap. Long enough for real work, short enough to lapse. */
    const val MAX_SESSION_MINUTES = 60

    /** The service stops itself this long before the cap, so the stop is graceful. */
    const val WARN_BEFORE_MINUTES = 5

    enum class State { STOPPED, RUNNING, STOPPING }

    /** Why the service may not start. Null means it may. */
    fun startBlocker(
        enabledByUser: Boolean,
        hasProvider: Boolean,
        alreadyRunning: Boolean,
    ): String? = when {
        alreadyRunning -> "الخدمة تعمل بالفعل."
        !enabledByUser -> "التشغيل المستمر مطفأ. فعّله من الإعدادات أولًا — لا أشغّله من تلقاء نفسي."
        !hasProvider -> "لا يوجد مزوّد مضبوط: خدمة تعمل بلا عقل هي استنزاف بطارية بلا سبب."
        else -> null
    }

    /** Whether the session should keep running, given how long it has been up. */
    fun shouldKeepRunning(elapsedMinutes: Int): Boolean = elapsedMinutes < MAX_SESSION_MINUTES

    /** Whether to warn the user that the session is about to end. */
    fun shouldWarn(elapsedMinutes: Int): Boolean =
        elapsedMinutes >= (MAX_SESSION_MINUTES - WARN_BEFORE_MINUTES) &&
            elapsedMinutes < MAX_SESSION_MINUTES

    /** The notification text. States plainly what is happening and what it costs. */
    fun notificationText(elapsedMinutes: Int, runningTasks: Int): String {
        val base = if (runningTasks > 0) {
            "ينفّذ $runningTasks مهمة الآن"
        } else {
            "جاهز في الخلفية"
        }
        return if (shouldWarn(elapsedMinutes)) {
            "$base · سيتوقف تلقائيًا بعد ${MAX_SESSION_MINUTES - elapsedMinutes} دقيقة"
        } else {
            "$base · يعمل حتى $MAX_SESSION_MINUTES دقيقة ثم يتوقف"
        }
    }

    /**
     * What the user is agreeing to when they enable it.
     *
     * Shown *before* the switch is flipped, because a battery cost discovered after the
     * fact is a cost the user was not given a choice about.
     */
    val consent: String = buildString {
        append("سيسمح هذا للوكيل بالعمل والمحادثة مغلقة، حتى $MAX_SESSION_MINUTES دقيقة في المرة، ")
        append("مع إشعار دائم لا يمكن إخفاؤه. ")
        append("سيستهلك بطارية أكثر، وقد تمنع أندرويد الخدمة من العمل عند تفعيل توفير الطاقة. ")
        append("يمكنك إيقافه من الإشعار نفسه، أو من هنا.")
    }

    /**
     * Honest limits of the service itself.
     *
     * Returned as lines so the UI can list them without rewording, and so the user's
     * expectation matches what the code can actually do.
     */
    val limits: List<String> = listOf(
        "المهام المجدولة تبقى بحد أدنى ١٥ دقيقة — هذا سقف أندرويد لا سقف تصميمي.",
        "أدوات الشاشة قد تفشل خلفيًا إن كان تطبيق آخر في المقدمة.",
        "الإجراءات الخطرة (HIGH) تحتاج موافقتك، ولا أحد ليضغط «موافق» في الخلفية.",
        "«إيقاف قسري» من إعدادات النظام ينهي الخدمة حتى تفتح التطبيق يدويًا.",
    )
}
