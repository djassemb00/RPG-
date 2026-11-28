package ai.djb.agent.core

import org.json.JSONObject

/**
 * The agent's own scoreboard: what it attempted, what worked, and where it dies.
 *
 * Why this exists: the growth rules already say a promotion needs evidence — "20 runs,
 * ≥80%" — but nothing ever counted a run. The rule was unenforceable, which makes it
 * decoration. This class is the missing arithmetic: every finished run is reduced to one
 * record, and the record answers the only questions that matter for autonomy:
 *
 *  - How often does a task finish without hitting the step ceiling?
 *  - Which tool refuses most often? (A tool that always errors is worse than a missing one.)
 *  - When the agent says "I can't", is that the model, the network, or the device?
 *
 * Everything is pure over a caller-supplied record list: no files, no Android types, so it
 * is testable and cannot corrupt real data by accident.
 */
object RunMetrics {

    /** How a run ended. The distinction between failure modes is the whole point. */
    enum class Outcome {
        /** Answered the user. */
        ANSWERED,
        /** Hit `maxSteps` — the model never converged. */
        STEP_CEILING,
        /** The provider call threw (network, auth, quota). */
        PROVIDER_ERROR,
        /** The user pressed stop. */
        CANCELLED,
    }

    /** One finished run. Deliberately small: a metric nobody reads is dead weight. */
    data class RunRecord(
        val at: Long,
        val outcome: Outcome,
        val steps: Int,
        val toolCalls: Int,
        val toolErrors: Int,
        val denials: Int,
        val tokensIn: Int,
        val tokensOut: Int,
        /** Wall-clock duration; 0 when unknown. */
        val durationMs: Long = 0,
        /**
         * How much of [durationMs] was spent waiting on providers.
         *
         * The split matters for diagnosis: a slow run caused by the network needs a
         * different fix from a slow run caused by too many steps.
         */
        val modelMs: Long = 0,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("at", at)
            put("outcome", outcome.name)
            put("steps", steps)
            put("tool_calls", toolCalls)
            put("tool_errors", toolErrors)
            put("denials", denials)
            put("tokens_in", tokensIn)
            put("tokens_out", tokensOut)
            put("duration_ms", durationMs)
            put("model_ms", modelMs)
        }

        companion object {
            fun fromJson(obj: JSONObject): RunRecord = RunRecord(
                at = obj.optLong("at", 0),
                outcome = runCatching { Outcome.valueOf(obj.optString("outcome")) }
                    .getOrDefault(Outcome.PROVIDER_ERROR),
                steps = obj.optInt("steps", 0),
                toolCalls = obj.optInt("tool_calls", 0),
                toolErrors = obj.optInt("tool_errors", 0),
                denials = obj.optInt("denials", 0),
                tokensIn = obj.optInt("tokens_in", 0),
                tokensOut = obj.optInt("tokens_out", 0),
                durationMs = obj.optLong("duration_ms", 0),
                modelMs = obj.optLong("model_ms", 0),
            )
        }
    }

    /** The aggregate. Nulls rather than zeros where there is no evidence. */
    data class Summary(
        val runs: Int,
        val answered: Int,
        val stepCeiling: Int,
        val providerErrors: Int,
        val cancelled: Int,
        val totalSteps: Int,
        val totalToolCalls: Int,
        val totalToolErrors: Int,
        val totalDenials: Int,
        val totalTokens: Int,
        val totalDurationMs: Long,
        val totalModelMs: Long = 0,
    ) {
        /** The number the autonomy rule actually asks about. */
        val successRate: Double?
            get() = if (runs == 0) null else answered.toDouble() / runs

        /** Runs that ended badly *for reasons the agent controls* — the ceiling. */
        val ceilingRate: Double?
            get() = if (runs == 0) null else stepCeiling.toDouble() / runs

        val averageSteps: Double?
            get() = if (runs == 0) null else totalSteps.toDouble() / runs

        /** Share of tool calls that came back as an error string. */
        val toolFailureRate: Double?
            get() = if (totalToolCalls == 0) null else totalToolErrors.toDouble() / totalToolCalls

        /**
         * Did the agent fail by asking too much of the user?
         * A high denial rate means the autonomy setting is wrong for how it behaves —
         * not that the user is obstructive.
         */
        val denialRate: Double?
            get() = if (totalToolCalls == 0) null else totalDenials.toDouble() / totalToolCalls
    }

    fun summarize(records: List<RunRecord>): Summary = Summary(
        runs = records.size,
        answered = records.count { it.outcome == Outcome.ANSWERED },
        stepCeiling = records.count { it.outcome == Outcome.STEP_CEILING },
        providerErrors = records.count { it.outcome == Outcome.PROVIDER_ERROR },
        cancelled = records.count { it.outcome == Outcome.CANCELLED },
        totalSteps = records.sumOf { it.steps },
        totalToolCalls = records.sumOf { it.toolCalls },
        totalToolErrors = records.sumOf { it.toolErrors },
        totalDenials = records.sumOf { it.denials },
        totalTokens = records.sumOf { it.tokensIn + it.tokensOut },
        totalDurationMs = records.sumOf { it.durationMs },
        totalModelMs = records.sumOf { it.modelMs },
    )

    /**
     * Whether the evidence supports a promotion, per the standing rule.
     *
     * Encodes the user's constraint literally: 20 runs minimum, 80% success. It refuses
     * on a *small sample* even at 100% — five lucky runs prove nothing, and promoting on
     * them is exactly the "autonomy granted, not earned" failure the rule forbids.
     */
    data class Promotion(val eligible: Boolean, val reason: String)

    fun promotionReadiness(
        records: List<RunRecord>,
        minRuns: Int = 20,
        minRate: Double = 0.80,
        /** Cancellations are the user's choice and are excluded from the denominator. */
        excludeCancelled: Boolean = true,
    ): Promotion {
        val counted = if (excludeCancelled) records.filter { it.outcome != Outcome.CANCELLED } else records
        if (counted.isEmpty()) {
            return Promotion(false, "لا توجد تشغيلات محسوبة بعد. الترقية تحتاج أدلة، والأدلة تحتاج تشغيلًا.")
        }
        if (counted.size < minRuns) {
            return Promotion(
                false,
                "التشغيلات المحسوبة ${counted.size} من $minRuns. عدد قليل من النجاحات لا يُثبت شيئًا.",
            )
        }
        val rate = counted.count { it.outcome == Outcome.ANSWERED }.toDouble() / counted.size
        val percent = (rate * 100).toInt()
        return if (rate >= minRate) {
            Promotion(true, "الأدلة كافية: نجاح $percent% من ${counted.size} تشغيلًا.")
        } else {
            Promotion(false, "نسبة النجاح $percent% دون الحدّ المطلوب ${(minRate * 100).toInt()}%.")
        }
    }

    /**
     * Where the losses are, ordered by how much they cost.
     *
     * Returns Arabic sentences rather than numbers, because a metric the user cannot read
     * is a metric that changes no decision.
     */
    fun diagnosis(records: List<RunRecord>): List<String> {
        if (records.isEmpty()) return listOf("لا سجلّ بعد: شغّل مهامًا أولًا، ثم عُد لتقرأ أين تتعثّر.")

        val s = summarize(records)
        val out = ArrayList<String>()

        val ceiling = s.ceilingRate
        if (ceiling != null && ceiling >= 0.30) {
            out += "السبب الأول: الوصول لحدّ الخطوات في ${s.stepCeiling} من ${s.runs} مهمة. " +
                "هذا فشل تخطيط لا فشل قدرة — المهمة تُقسَّم أضعف أو الحدّ يُرفع."
        }

        if (s.providerErrors > 0 && s.runs > 0 && s.providerErrors * 2 > s.runs) {
            out += "أكثر من نصف التشغيلات توقّفت عند المزوّد (${s.providerErrors}). " +
                "المشكلة في المفتاح أو الشبكة أو الحصة، لا في الوكيل."
        }

        val toolFail = s.toolFailureRate
        if (toolFail != null && toolFail >= 0.25) {
            out += "ربع نداءات الأدوات أو أكثر ترجع بخطأ (${s.totalToolErrors} من ${s.totalToolCalls}). " +
                "يُستحسن فحص الأدوات الأكثر فشلًا بدل إضافة أدوات جديدة."
        }

        val denial = s.denialRate
        if (denial != null && denial >= 0.15) {
            out += "نسبة الرفض ${(denial * 100).toInt()}%: الوكيل يطلب ما لا يُسمح به كثيرًا. " +
                "إما أن مستوى الاستقلالية منخفض عن حاجته، أو أنه يتجاوز حدوده."
        }

        if (out.isEmpty()) {
            val rate = ((s.successRate ?: 0.0) * 100).toInt()
            out += "لا نمط فشل بارز: نجاح $rate% عبر ${s.runs} تشغيلًا. " +
                "استمر في التشغيل حتى تتراكم الأدلة الكافية للترقية."
        }
        return out
    }

    /** One-line health string for the run log. */
    fun headline(records: List<RunRecord>): String {
        if (records.isEmpty()) return "لا تشغيلات مسجّلة."
        val s = summarize(records)
        val avg = s.averageSteps?.let { String.format("%.1f", it) } ?: "0"
        return "تشغيلات ${s.runs} · نجاح ${((s.successRate ?: 0.0) * 100).toInt()}% · " +
            "متوسط $avg خطوة · ${s.totalTokens} توكن"
    }
}
