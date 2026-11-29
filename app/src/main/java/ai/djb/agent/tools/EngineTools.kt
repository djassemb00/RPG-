package ai.djb.agent.tools

import ai.djb.agent.core.AgentTool
import ai.djb.agent.core.EngineBundle
import ai.djb.agent.core.EngineInstaller
import ai.djb.agent.core.Risk
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * The engine bundle, as the agent can act on it.
 *
 * Three tools with three risk levels, and the split is the point: reading is safe, rolling
 * back is recoverable, downloading native code is not.
 */
class EngineTools {

    /** LOW: a report. Nothing changes on the phone. */
    class EngineStatus : AgentTool {
        override val spec = ToolSpec(
            name = "engine_status",
            description = """
                اقرأ حالة محرّك التشغيل: هل هو مثبّت، وأي نسخة، وهل يمكن التراجع.
                استخدمها قبل أن تدّعي أنك تعمل بلا إنترنت.
            """.trimIndent(),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val installer = EngineInstaller(ctx.store)
            val state = installer.installed()
            val live = installer.liveDir()

            return buildString {
                appendLine("محرّك التشغيل:")
                if (live == null) {
                    appendLine("• غير مثبّت. النموذج لا يستطيع العمل بلا إنترنت.")
                } else {
                    appendLine("• النسخة: ${state.version}")
                    appendLine("• المكتبة: ${installer.libraryPath("libllama_jni.so") ?: "مفقودة"}")
                }
                if (EngineBundle.rollbackAvailable(state)) {
                    appendLine("• تراجع متاح إلى: ${state.previousVersion}")
                }
                appendLine()
                appendLine(EngineBundle.capabilityNote)
                appendLine()
                append(EngineBundle.consent)
            }.trim()
        }
    }

    /** MEDIUM: recoverable, but it changes what runs. */
    class RollbackEngine : AgentTool {
        override val spec = ToolSpec(
            name = "rollback_engine",
            description = "ارجع إلى نسخة المحرّك السابقة إن كان الإصدار الحالي يعطب.",
            risk = Risk.MEDIUM,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val installer = EngineInstaller(ctx.store)
            return installer.rollback().fold(
                onSuccess = { "رجعت إلى المحرّك ${it.version}. النسخة المعطوبة بقيت في السجل." },
                onFailure = { "لم أتراجع: ${it.message}" },
            )
        }
    }

    /**
     * HIGH: this downloads and installs executable native code.
     *
     * The description does not soften that, because the owner is being asked to authorise
     * the riskiest operation the app offers. It names the source, the checks, and the cost.
     */
    class InstallEngine : AgentTool {
        override val spec = ToolSpec(
            name = "install_engine",
            description = """
                نزّل وثبّت محرّك التشغيل من إصدار GitHub. هذا كود أصلي يعمل بصلاحيات
                التطبيق — أخطر عملية في التطبيق. من GitHub فقط، ويُتحقق من بصمة كل ملف.
                يرفض أي حزمة فيها مسار مشبوه أو ملف غير معلن.
            """.trimIndent(),
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put(
                        "url",
                        ai.djb.agent.core.prop(
                            "string",
                            "رابط حزمة المحرّك من إصدارات GitHub (https)",
                        ),
                    ))
                .put("required", JSONArray().put("url")),
            risk = Risk.HIGH,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val url = args.optString("url").trim()
            EngineBundle.originAllowed(url)?.let { return it }

            val installer = EngineInstaller(ctx.store)
            val download = installer.download(url)
            if (download.isFailure) {
                return "فشل التنزيل: ${download.exceptionOrNull()?.message}"
            }

            val abis = android.os.Build.SUPPORTED_ABIS.toList()
            val installed = installer.installFrom(download.getOrThrow(), abis)
            download.getOrThrow().delete()

            return installed.fold(
                onSuccess = {
                    "ثبّتت المحرّك ${it.version}. " +
                        "الآن يمكن للنموذج المحلي أن يعمل — لكنه لن يجيب إلا بعد أن يتفوّق على المزوّد في القياس."
                },
                onFailure = { "لم أثبّت: ${it.message}. النسخة السابقة لم تُمسّ." },
            )
        }
    }
}
