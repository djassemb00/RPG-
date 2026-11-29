package ai.djb.agent.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The phone's link to the cloud worker.
 *
 * This is the "leaving the phone" half that the internet tools cannot cover: a task that
 * keeps running while the app is closed, and a snapshot of what the agent learned that
 * survives a reinstall. The token lives in settings and is sent as a bearer header — it
 * is the user's own secret, never logged, never exported.
 *
 * The design keeps the phone sovereign: the worker executes *text* tasks, never device
 * actions. Device control stays local, so a compromised server cannot touch the phone.
 */
class CloudBridge(private val settings: SettingsStore) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(150, TimeUnit.SECONDS)
        .build()

    data class Health(val ok: Boolean, val storage: String, val modelConfigured: Boolean, val version: String)

    data class TaskResult(val ok: Boolean, val answer: String, val degraded: Boolean, val id: String)

    fun isConfigured(): Boolean = settings.cloudUrl.isNotBlank() && settings.cloudToken.isNotBlank()

    private fun endpoint(path: String): String =
        settings.cloudUrl.trimEnd('/') + path

    private fun request(path: String): Request.Builder =
        Request.Builder()
            .url(endpoint(path))
            .header("Authorization", "Bearer ${settings.cloudToken}")
            .header("Content-Type", "application/json")

    /** Health probe. Returns null when unreachable — the UI shows which, never guesses. */
    fun health(): Health? = runCatching {
        val req = Request.Builder().url(endpoint("/health")).get().build()
        http.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            val json = JSONObject(body)
            Health(
                ok = res.isSuccessful && json.optBoolean("ok"),
                storage = json.optString("storage", "?"),
                modelConfigured = json.optBoolean("model_configured"),
                version = json.optString("service", "djb-ai-worker"),
            )
        }
    }.getOrNull()

    /**
     * Sends a task to the worker. `allowNet` is passed through so the worker's behaviour
     * matches what the user allowed here.
     */
    fun runTask(task: String, allowNet: Boolean = true): TaskResult {
        if (!isConfigured()) {
            return TaskResult(false, "السحابة غير مضبوطة: أدخل الرابط والرمز في الإعدادات.", true, "")
        }
        val payload = JSONObject().apply {
            put("task", task)
            put("allow_net", allowNet)
        }.toString()

        return try {
            http.newCall(
                request("/task").post(payload.toRequestBody("application/json".toMediaType())).build()
            ).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    val hint = when (res.code) {
                        401 -> "الرمز مرفوض — تحقّق من WORKER_TOKEN."
                        404 -> "المسار غير موجود — تحقّق من الرابط."
                        500 -> "خطأ في العامل السحابي."
                        else -> "HTTP ${res.code}"
                    }
                    return TaskResult(false, "$hint\n${body.take(200)}", true, "")
                }
                val json = JSONObject(body)
                TaskResult(
                    ok = !json.optBoolean("degraded"),
                    answer = json.optString("answer"),
                    degraded = json.optBoolean("degraded"),
                    id = json.optString("id"),
                )
            }
        } catch (e: Exception) {
            TaskResult(false, "تعذّر الوصول للعامل: ${e.message}", true, "")
        }
    }

    /** Outcome of a push. Stale is not a failure — it is the server protecting another phone. */
    sealed class PushResult {
        data class Ok(val rev: Int, val files: Int) : PushResult()
        data class Stale(val rev: Int) : PushResult()
        data class Failed(val reason: String) : PushResult()
    }

    /**
     * Reads the whole space. Returns null when unreachable.
     *
     * `files` is the authoritative per-file map; `rev` is the compare-and-swap token the
     * next push must name.
     */
    fun pullState(space: String): JSONObject? {
        if (!isConfigured()) return null
        return runCatching {
            http.newCall(
                Request.Builder()
                    .url(endpoint("/sync?space=" + java.net.URLEncoder.encode(space, "UTF-8")))
                    .header("Authorization", "Bearer ${settings.cloudToken}")
                    .get()
                    .build()
            ).execute().use { res ->
                if (!res.isSuccessful) return null
                JSONObject(res.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /**
     * Pushes files, naming the revision they are based on.
     *
     * A 409 is reported as [PushResult.Stale] with the current revision attached: the
     * caller is expected to merge and retry once, never to push harder.
     */
    fun pushState(space: String, baseRev: Int, device: String, files: JSONObject): PushResult {
        if (!isConfigured()) return PushResult.Failed("السحابة غير مضبوطة.")
        val payload = JSONObject().apply {
            put("space", space)
            put("base_rev", baseRev)
            put("device", device)
            put("files", files)
        }.toString()

        return try {
            http.newCall(
                request("/sync").post(payload.toRequestBody("application/json".toMediaType())).build()
            ).execute().use { res ->
                val body = res.body?.string().orEmpty()
                when {
                    res.code == 409 -> {
                        val json = runCatching { JSONObject(body) }.getOrNull()
                        // A 409 with no revision would be unrecoverable, so treat an
                        // unreadable conflict as a plain failure rather than guessing.
                        json?.let { PushResult.Stale(it.optInt("rev", -1)) }
                            ?: PushResult.Failed("تعارض غير مفهوم من الخادم.")
                    }
                    !res.isSuccessful -> PushResult.Failed(hintFor(res.code, body))
                    else -> {
                        val json = JSONObject(body)
                        PushResult.Ok(json.optInt("rev"), json.optInt("files"))
                    }
                }
            }
        } catch (e: Exception) {
            PushResult.Failed("تعذّر الوصول إلى العامل: ${e.message}")
        }
    }

    private fun hintFor(code: Int, body: String): String = when (code) {
        401 -> "الرمز مرفوض — تحقّق من WORKER_TOKEN."
        404 -> "المسار غير موجود — تحقّق من الرابط."
        413 -> "الحمولة أكبر من حد الخادم."
        500 -> "خطأ في العامل السحابي."
        else -> "HTTP $code: ${body.take(160)}"
    }

    /** Server-side revision list, newest first. Used by the rollback screen. */
    fun history(space: String, limit: Int = 20): JSONArray? {
        if (!isConfigured()) return null
        return runCatching {
            http.newCall(
                Request.Builder()
                    .url(endpoint("/sync/history?space=" + java.net.URLEncoder.encode(space, "UTF-8") + "&limit=$limit"))
                    .header("Authorization", "Bearer ${settings.cloudToken}")
                    .get().build()
            ).execute().use { res ->
                if (!res.isSuccessful) return null
                JSONObject(res.body?.string().orEmpty()).optJSONArray("revisions")
            }
        }.getOrNull()
    }

    /** Files of one old revision, for restoring state a bad merge overwrote. */
    fun revision(space: String, rev: Int): JSONObject? {
        if (!isConfigured()) return null
        return runCatching {
            val url = endpoint(
                "/sync/at?space=" + java.net.URLEncoder.encode(space, "UTF-8") + "&rev=$rev"
            )
            http.newCall(
                Request.Builder().url(url).header("Authorization", "Bearer ${settings.cloudToken}").get().build()
            ).execute().use { res ->
                if (!res.isSuccessful) return null
                JSONObject(res.body?.string().orEmpty()).optJSONObject("files")
            }
        }.getOrNull()
    }
}
