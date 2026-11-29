package ai.djb.agent.tools

import ai.djb.agent.core.AgentTool
import ai.djb.agent.core.LocalModel
import ai.djb.agent.core.LocalModelStore
import ai.djb.agent.core.Risk
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * The on-device model as the agent can see it.
 *
 * Two tools, and the split is the safety story: one only reports, the other changes what
 * runs on the phone. Reporting is LOW because being asked "which model is installed" costs
 * nothing. Choosing weights is HIGH because the choice decides what answers the owner.
 */
class LocalModelTools {

    /**
     * What this phone can run, what is installed, and what still stands in the way.
     *
     * Reports the numbers rather than a verdict: the owner can see that a model needs more
     * memory than the app can hold, instead of being told "غير مدعوم" with no reason.
     */
    class LocalModelStatus : AgentTool {
        override val spec = ToolSpec(
            name = "local_model_status",
            description = """
                اقرأ حالة النموذج المحلي: ما يستطيع هاتفك تشغيله، وما هو مثبّت، وهل جرى
                التحقق من بصمته. استخدمها قبل أن تدّعي أنك تعمل بلا إنترنت.
            """.trimIndent(),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val store = LocalModelStore(ctx.store)
            val state = store.state()
            val installed = store.installed()

            return buildString {
                appendLine("النموذج المحلي:")
                if (installed == null) {
                    appendLine("• لا شيء مثبّت.")
                } else {
                    val (size, file) = installed
                    appendLine("• المثبّت: ${size.label} (${file.length() / (1024 * 1024)}MB على القرص)")
                    val verified = store.verifyDetailed()
                    appendLine(
                        if (verified.isSuccess) "• البصمة: مطابقة ✓"
                        else "• البصمة: غير متحققة — ${verified.exceptionOrNull()?.message}"
                    )
                }
                if (state.lastError.isNotBlank()) appendLine("• آخر خطأ: ${state.lastError}")
                appendLine()
                appendLine("ما يستطيع هاتفك تشغيله:")
                // Measured from the device, never assumed: the whole point of the check is
                // to refuse a model this particular phone would be killed for loading.
                val stats = DeviceMemory.read(ctx.app)
                if (stats.totalRam <= 0) {
                    appendLine("• تعذّر قراءة ذاكرة الجهاز، فلا أضمن أي نموذج.")
                } else {
                    appendLine(
                        "• ذاكرة الهاتف ${gb(stats.totalRam)}، والمساحة الحرة ${gb(stats.freeDisk)}"
                    )
                    val best = LocalModel.bestFor(stats.totalRam, stats.freeDisk)
                    if (best == null) {
                        appendLine("• لا نموذج يناسب هذا الهاتف. المزوّد هو الطريق الوحيد.")
                    } else {
                        appendLine("• الأنسب: ${best.label} (${best.megabytes}MB)")
                    }
                    LocalModel.catalog.forEach { m ->
                        val why = LocalModel.whyNot(m, stats.totalRam, stats.freeDisk)
                        appendLine(if (why.isBlank()) "  ✓ ${m.label}" else "  ✗ ${m.label}: $why")
                    }
                }
                appendLine()
                appendLine("القاعدة: ${LocalModel.trialRule}")
                appendLine()
                append(LocalModel.honestyNote)
            }.trim()
        }

        private fun gb(bytes: Long): String =
            "%.1fGB".format(bytes.toDouble() / (1024 * 1024 * 1024))
    }

    /**
     * Chooses which model the phone should run.
     *
     * HIGH risk and not LOW: this decides what generates the owner's answers, and loading
     * a 1GB native blob is closer to installing software than to changing a setting.
     */
    class ChooseLocalModel : AgentTool {
        override val spec = ToolSpec(
            name = "choose_local_model",
            description = """
                اختر النموذج المحلي بالمعرّف من الكتالوج. لا يُنزَّل شيء هنا: هذا قرار
                الاختيار فقط، والتنزيل يحتاج بصمة SHA-256 من دفتر التدريب.
            """.trimIndent(),
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put(
                        "model_id",
                        ai.djb.agent.core.prop(
                            "string",
                            "معرّف النموذج من الكتالوج",
                            LocalModel.catalog.map { it.id },
                        ),
                    ))
                .put("required", JSONArray().put("model_id")),
            risk = Risk.HIGH,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val id = args.optString("model_id").trim()
            val model = LocalModel.byId(id)
                ?: return "معرّف غير معروف: «$id». المتاح: " +
                    LocalModel.catalog.joinToString("، ") { it.id }

            val store = LocalModelStore(ctx.store)
            store.choose(model.id, store.state().expectedSha256)
            return buildString {
                appendLine("اخترت: ${model.label}")
                appendLine("الحجم على القرص: ${model.megabytes}MB (+هامش للمرحلة المؤقتة)")
                appendLine(
                    "الذاكرة المطلوبة أثناء الإجابة: نحو ${model.peakRamBytes / (1024 * 1024)}MB"
                )
                appendLine()
                appendLine(
                    "الخطوة التالية: درّب النموذج بـ training/colab-finetune.ipynb، ثم " +
                        "أدخل بصمة SHA-256. بلا بصمة لن أشغّل الملف — الأوزان كود."
                )
            }
        }
    }
}

/**
 * Reads what the phone actually offers, as two numbers and no guessing.
 *
 * `ActivityManager.MemoryInfo` reports both the total and what is available now; the total
 * is what policy needs, because "available right now" depends on whatever else the owner
 * happens to be running and would make the same phone accept or reject a model at random.
 */
internal object DeviceMemory {

    data class Stats(val totalRam: Long, val freeDisk: Long)

    fun read(app: android.app.Application): Stats {
        val ram = runCatching {
            val am = app.getSystemService(android.content.Context.ACTIVITY_SERVICE)
                as android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(0L)

        // The directory the weights go in, not the whole disk: storage can be partitioned.
        val free = runCatching { LocalModelStore.dirFor(ai.djb.agent.core.JsonStore(app.filesDir)).usableSpace }
            .getOrDefault(0L)

        return Stats(ram, free)
    }
}
