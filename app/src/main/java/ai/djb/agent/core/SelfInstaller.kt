package ai.djb.agent.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/**
 * Downloading and installing a build the agent produced itself.
 *
 * Three facts shape this class, and all three are Android's rules rather than choices:
 *
 *  1. **The APK cannot install itself silently.** A normal app may not install packages
 *     without the user's explicit confirmation — that is the whole point of the platform
 *     permission model. So the agent downloads, verifies, and *hands the file to the
 *     system installer*, which asks the user with an OS dialog it does not control.
 *  2. **The signature must match.** If the new build were signed with a different key,
 *     Android would refuse to update over the installed app. Ours is signed with the CI
 *     debug key in both cases, so updates work — and a mismatch here is a genuine alarm.
 *  3. **Rollback is a reinstall of the old file.** Which is why every successful install
 *     keeps the previously working APK, so recovery is one tap instead of a hunt.
 */
class SelfInstaller(
    private val context: Context,
    private val store: JsonStore,
    private val settings: SettingsStore,
) {

    companion object {
        private const val DIR = "updates"
        private const val META = "update_meta.json"

        /** GitHub caps release assets at 2 GB; ours is ~18 MB, so this is pure safety. */
        private const val MAX_APK_BYTES = 80L * 1024 * 1024
    }

    data class Meta(
        val lastDownloadUrl: String,
        val lastBytes: Long,
        val lastSha256: String,
        val previousApkPath: String,
        val installedVersionCode: Int,
        val at: Long,
    ) {
        fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
            put("last_download_url", lastDownloadUrl)
            put("last_bytes", lastBytes)
            put("last_sha256", lastSha256)
            put("previous_apk", previousApkPath)
            put("installed_version_code", installedVersionCode)
            put("at", at)
        }

        companion object {
            fun fromJson(o: org.json.JSONObject) = Meta(
                lastDownloadUrl = o.optString("last_download_url"),
                lastBytes = o.optLong("last_bytes"),
                lastSha256 = o.optString("last_sha256"),
                previousApkPath = o.optString("previous_apk"),
                installedVersionCode = o.optInt("installed_version_code"),
                at = o.optLong("at"),
            )
        }
    }

    private fun dir(): File = File(store.privateDir(), DIR).apply { mkdirs() }

    fun meta(): Meta = Meta.fromJson(store.readObject(META))

    fun packageName(): String = context.packageName

    fun installedVersionCode(): Int = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
    }.getOrDefault(0)

    /**
     * Downloads to app-private storage and records the hash. The filename is fixed, so a
     * repeated download cannot fill the disk with stale APKs.
     */
    fun download(url: String): Result<File> {
        if (!url.startsWith("https://")) {
            return Result.failure(IllegalArgumentException("التحميل عبر https فقط."))
        }
        if (!url.contains("github.com") && !url.contains("githubusercontent.com")) {
            return Result.failure(IllegalArgumentException("المصدر ليس GitHub — مرفوض."))
        }

        return try {
            val request = okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent", "djb-ai/1.0 (self-update)")
                .build()
            val client = okhttp3.OkHttpClient.Builder()
                .followRedirects(true)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IllegalStateException("HTTP ${response.code} من GitHub"))
                }
                val body = response.body
                    ?: return Result.failure(IllegalStateException("جسم فارغ"))
                if (body.contentLength() > MAX_APK_BYTES) {
                    return Result.failure(IllegalStateException("الملف أكبر من الحد المسموح."))
                }

                // Download next to the live file, then swap — a partial download must
                // never be mistaken for a usable APK.
                val temp = File(dir(), "djb-ai-next.apk.part")
                temp.outputStream().use { out ->
                    body.byteStream().copyTo(out)
                }
                if (temp.length() < 1024 * 1024) {
                    temp.delete()
                    return Result.failure(IllegalStateException("الملف صغير جدًا (${temp.length()} بايت)."))
                }

                val digest = MessageDigest.getInstance("SHA-256")
                temp.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                    }
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }

                val finalFile = File(dir(), "djb-ai-next.apk")
                if (finalFile.exists()) finalFile.delete()
                temp.renameTo(finalFile)

                store.writeObject(META, meta().copy(
                    lastDownloadUrl = url,
                    lastBytes = finalFile.length(),
                    lastSha256 = sha,
                    at = System.currentTimeMillis(),
                ).toJson())

                Result.success(finalFile)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Hands the APK to the Android installer. Returns the intent the caller must launch
     * (the UI has the activity; this class does not).
     *
     * Requires the user to have allowed "install unknown apps" for this app — without it
     * Android opens Settings instead, and that is the correct behaviour, not a bug.
     */
    fun installIntent(apk: File): Intent {
        // Keep a copy of the currently running APK first: if the new one misbehaves,
        // this is the file that restores a working app.
        runCatching { keepCurrentAsPrevious() }

        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.files",
            apk,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Saves the installed APK so a rollback is possible without a network round-trip. */
    fun keepCurrentAsPrevious(): File? {
        val source = context.applicationInfo.sourceDir ?: return null
        val current = File(source)
        if (!current.exists()) return null
        val target = File(dir(), "djb-ai-previous.apk")
        if (target.exists() && target.length() == current.length()) return target
        return runCatching {
            current.copyTo(target, overwrite = true)
            store.writeObject(META, meta().copy(
                previousApkPath = target.absolutePath,
                installedVersionCode = installedVersionCode(),
            ).toJson())
            target
        }.getOrNull()
    }

    /** True when an older working APK is on disk and can be offered as a rollback. */
    fun rollbackAvailable(): File? {
        val meta = meta()
        if (meta.previousApkPath.isBlank()) return null
        val file = File(meta.previousApkPath)
        return file.takeIf { it.exists() && it.length() > 1024 * 1024 }
    }

    fun nextApk(): File? = File(dir(), "djb-ai-next.apk").takeIf { it.exists() }

    fun clearPending() {
        nextApk()?.delete()
    }

    /**
     * Whether this app is allowed to open the installer at all. Reported so the UI can
     * explain the exact step instead of failing mysteriously.
     */
    fun canRequestInstall(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun unknownSourcesSettingsIntent(): Intent =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:${context.packageName}"))
        } else {
            Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)
        }
}
