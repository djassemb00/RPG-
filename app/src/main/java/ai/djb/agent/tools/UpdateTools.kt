package ai.djb.agent.tools

import ai.djb.agent.core.AgentTool
import ai.djb.agent.core.Risk
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.ToolSpec
import ai.djb.agent.core.prop
import org.json.JSONArray
import org.json.JSONObject

/**
 * Updating itself.
 *
 * The agent *can* fetch its own new build and verify it — that part is fully automatic.
 * The **install** is deliberately not automatic: Android requires a human confirmation
 * dialog, and even if it didn't, silently replacing the code that runs the permission
 * checks would be a privilege escalation dressed as a convenience. So the tool ends by
 * telling the truth: the file is ready, one tap is needed, here is why.
 */
class UpdateTools {

    class CheckUpdate : AgentTool {
        override val spec = ToolSpec(
            name = "check_update",
            description = """
                افحص إن كانت هناك نسخة أحدث منك منشورة، وقارن رقمها برقمك الحالي.
                لا تُنزّل شيئًا.
            """.trimIndent(),
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            if (!ctx.github.isConfigured()) {
                return "ERROR: اضبط المستودع أولًا (الإعدادات ← السحابة ← البناء الذاتي)."
            }
            val asset = ctx.github.latestAsset()
                ?: return "لا أرى نسخة منشورة (الإصدار djb-ai-debug) في ${ctx.settings.githubRepo}."

            val installed = ctx.installer.installedVersionCode()
            val meta = ctx.installer.meta()
            return buildString {
                append("نسختي الحالية: ${ai.djb.agent.BuildConfig.VERSION_NAME} ")
                append("(code $installed)\n")
                append("المنشورة: ${asset.size / (1024 * 1024)} ميجابايت · ${asset.updatedAt}\n")
                if (meta.lastDownloadUrl == asset.url && meta.lastBytes == asset.size) {
                    append("آخر نسخة نزّلتها هي نفسها المنشورة — لم تتغيّر بعد.")
                } else {
                    append("المنشورة مختلفة عن آخر تنزيل لي — قد تكون فيها نسخة جديدة.")
                }
            }
        }
    }

    class DownloadUpdate : AgentTool {
        override val spec = ToolSpec(
            name = "download_update",
            description = """
                نزّل نسخة جديدة من نفسك من إصدار GitHub، واحسب بصمة SHA-256.
                التنزيل آمن ويتحقق من المصدر (GitHub وhttps فقط). لا يثبّت شيئًا.
            """.trimIndent(),
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("url", prop("string", "رابط APK (اختياري — الافتراضي أحدث إصدار)")))
                .put("required", JSONArray()),
            risk = Risk.MEDIUM,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val explicit = args.optString("url").trim()
            val url = explicit.ifBlank {
                if (!ctx.github.isConfigured()) {
                    return "ERROR: اضبط المستودع أو مرّر رابطًا."
                }
                ctx.github.latestAsset()?.url
                    ?: return "ERROR: لا أجد رابط APK منشورًا."
            }

            return ctx.installer.download(url).fold(
                onSuccess = { file ->
                    val meta = ctx.installer.meta()
                    buildString {
                        append("نُزّلت النسخة: ${file.length() / (1024 * 1024)} ميجابايت\n")
                        append("SHA-256: ${meta.lastSha256.take(32)}…\n")
                        append("المكان: ${file.absolutePath}\n\n")
                        append("التثبيت يحتاج ضغطة منك (أندرويد يمنع التثبيت الصامت). ")
                        append("افتح الإعدادات ← النسخ والصمّام ← «ثبّت النسخة المنزّلة».")
                    }
                },
                onFailure = { "ERROR: ${it.message}" },
            )
        }
    }

    class InstallUpdate : AgentTool {
        override val spec = ToolSpec(
            name = "install_update",
            description = """
                جهّز النسخة المنزّلة للتثبيت عبر مُثبّت النظام. لا يمكن لأي تطبيق أندرويد
                تثبيت حزمة بصمت — ستظهر نافذة تأكيد من النظام. قبلها أحفظ نسختك الحالية
                للتراجع. تُرجع ما يجب أن يفعله المستخدم بالضبط.
            """.trimIndent(),
            risk = Risk.HIGH,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val apk = ctx.installer.nextApk()
                ?: return "ERROR: لا نسخة منزّلة. استخدم download_update أولًا."

            val saved = ctx.installer.keepCurrentAsPrevious()
            val canInstall = ctx.installer.canRequestInstall()

            return buildString {
                append("الملف جاهز: ${apk.length() / (1024 * 1024)} ميجابايت\n")
                append(
                    if (saved != null) "حُفظت نسختك الحالية للتراجع: ${saved.name}\n"
                    else "تحذير: لم أستطع حفظ النسخة الحالية للتراجع.\n"
                )
                if (!canInstall) {
                    append("\n⚠️ إذن «تثبيت تطبيقات غير معروفة» غير ممنوح لهذا التطبيق.\n")
                    append("افتح: الإعدادات ← التطبيقات ← تثبيت تطبيقات غير معروفة ← اسمح لهذا التطبيق.\n")
                }
                append("\nالخطوة الأخيرة بيدك: الإعدادات ← النسخ والصمّام ← «ثبّت النسخة المنزّلة».\n")
                append("سبب الحد: أندرويد يمنع أي تطبيق من تثبيت حزمة بلا تأكيد بشري — ")
                append("وهذه الحماية هي نفسها التي تمنع برنامجًا خبيثًا من استبدال نفسه.")
            }
        }
    }

    class UpdateStatus : AgentTool {
        override val spec = ToolSpec(
            name = "update_status",
            description = "حالة التحديث: ما نُزّل، بصمته، وهل توجد نسخة سابقة للتراجع.",
            risk = Risk.LOW,
        )

        override suspend fun execute(args: JSONObject, ctx: ToolContext): String {
            val meta = ctx.installer.meta()
            val next = ctx.installer.nextApk()
            val previous = ctx.installer.rollbackAvailable()
            return buildString {
                append("النسخة المثبّتة: ${ai.djb.agent.BuildConfig.VERSION_NAME} ")
                append("(code ${ctx.installer.installedVersionCode()})\n")
                append("منزّلة وجاهزة: ${next?.let { "${it.length() / (1024 * 1024)} ميجابايت" } ?: "لا"}\n")
                if (meta.lastSha256.isNotBlank()) {
                    append("بصمة آخر تنزيل: ${meta.lastSha256.take(16)}…\n")
                }
                append("نسخة سابقة للتراجع: ${previous?.let { "${it.length() / (1024 * 1024)} ميجابايت" } ?: "لا"}")
            }
        }
    }
}
