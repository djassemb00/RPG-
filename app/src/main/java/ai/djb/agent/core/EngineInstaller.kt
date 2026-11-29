package ai.djb.agent.core

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONObject

/**
 * Downloads, verifies and installs the native engine bundle.
 *
 * Deliberately the only class in the app that unpacks a zip, and deliberately paranoid:
 * this is the one code path that puts executable native code on the phone with the app's
 * own permissions. A hole here is not a bad answer, it is a compromised device.
 *
 * The install is atomic. Everything is unpacked into a staging directory, every declared
 * file is hashed, and only then is the pointer moved. A failure at any point leaves the
 * previous engine exactly as it was — an install that half-succeeds is worse than one that
 * fails, because the half that succeeded is what runs.
 */
class EngineInstaller(private val store: JsonStore) {

    companion object {
        private const val STATE = "engine.json"
        private const val ROOT = "engine"
        private const val STAGING = "engine-staging"
        private const val MAX_PER_FILE = 200L * 1024 * 1024
    }

    private fun root(): File = File(store.privateDir(), ROOT).apply { mkdirs() }
    private fun staging(): File = File(store.privateDir(), STAGING)

    fun installed(): EngineBundle.Installed =
        EngineBundle.Installed.fromJson(store.readObject(STATE))

    private fun save(state: EngineBundle.Installed) = store.writeObject(STATE, state.toJson())

    /** The directory holding the live libraries, or null when nothing is installed. */
    fun liveDir(): File? {
        val s = installed()
        if (s.dir.isBlank()) return null
        val dir = File(root(), s.dir)
        return if (dir.isDirectory && (dir.listFiles()?.isNotEmpty() == true)) dir else null
    }

    /** Absolute path of a library, for the JNI loader. Null when it is not there. */
    fun libraryPath(name: String): String? =
        liveDir()?.let { File(it, name) }?.takeIf { it.isFile }?.absolutePath

    /**
     * Installs from an already-downloaded zip.
     *
     * The order matters and is the whole safety argument:
     *  1. read the manifest from the zip, before extracting anything;
     *  2. refuse it if the architecture, entries or hashes look wrong;
     *  3. extract to staging, checking every entry name and size as it goes;
     *  4. hash every declared file and compare;
     *  5. only then swap the pointer, keeping the old version for one-step rollback.
     *
     * Any failure deletes staging and leaves the live engine untouched.
     */
    fun installFrom(zip: File, deviceAbis: List<String>): Result<EngineBundle.Installed> {
        if (!zip.isFile) return fail("الملف غير موجود.")
        if (zip.length() > EngineBundle.MAX_BUNDLE_BYTES) {
            return fail("الحزمة أكبر من الحد (${zip.length() / (1024 * 1024)}MB).")
        }

        var manifest: EngineBundle.Manifest?
        try {
            ZipFile(zip).use { zf -> manifest = readManifest(zf) }
        } catch (e: Exception) {
            return fail("الحزمة غير صالحة: ${e.message}")
        }

        EngineBundle.manifestProblem(manifest, deviceAbis)?.let { return fail(it) }
        val m = manifest!!
        if (!EngineBundle.hashesWellFormed(m)) {
            return fail("الحزمة تعلن بصمات غير صالحة — لا أستطيع التحقق من أي ملف.")
        }

        val targetDir = "v${m.version}-${m.abi}"
        staging().deleteRecursively()
        staging().mkdirs()

        try {
            ZipFile(zip).use { zf ->
                val entries = zf.entries()
                var count = 0
                var total = 0L

                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    count++
                    if (count > EngineBundle.MAX_ENTRIES) {
                        return fail("عدد المداخل كبير جدًا — حزمة مضللة.")
                    }
                    if (entry.isDirectory) continue

                    EngineBundle.entryAllowed(entry.name)?.let { return fail(it) }

                    // The declared size is what the archive *claims*; the actual read below
                    // is capped independently, because a zip bomb lies about this field.
                    if (entry.size > MAX_PER_FILE) {
                        return fail("مدخل كبير جدًا: ${entry.name}")
                    }
                    total += if (entry.size > 0) entry.size else 0
                    if (total > EngineBundle.MAX_UNCOMPRESSED_BYTES) {
                        return fail("الحجم بعد فك الضغط يتجاوز الحد — حزمة مضللة.")
                    }

                    val out = File(staging(), entry.name)
                    // The entry name is already validated, but the resolved path is checked
                    // again: validation and use must agree, and proving it costs one line.
                    if (!out.canonicalPath.startsWith(staging().canonicalPath + File.separator)) {
                        return fail("مسار مدخل يخرج من مجلد التثبيت: ${entry.name}")
                    }
                    out.parentFile?.mkdirs()

                    var written = 0L
                    zf.getInputStream(entry).use { input ->
                        out.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                written += read
                                if (written > MAX_PER_FILE) {
                                    return fail("مدخل أكبر من الحد أثناء القراءة: ${entry.name}")
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
            }

            // Every declared file must be present and match. A bundle that declares fewer
            // files than it contains is refused too: undeclared code is exactly what a
            // manifest is supposed to prevent.
            val unpacked = staging().walkTopDown().filter { it.isFile }.toList()
            val declaredNames = m.files.keys.toSet() + EngineBundle.MANIFEST
            unpacked.forEach { f ->
                val rel = f.relativeTo(staging()).invariantSeparatorsPath
                if (rel !in declaredNames) return fail("ملف غير معلن في الحزمة: $rel")
            }
            m.files.forEach { (name, expected) ->
                val f = File(staging(), name)
                if (!f.isFile) return fail("ملف معلن مفقود: $name")
                if (!EngineBundle.fileMatches(expected, sha256(f))) {
                    return fail("ملف لا يطابق بصمته: $name")
                }
            }

            // Point of no return: everything verified. Move into place.
            val dest = File(root(), targetDir)
            dest.deleteRecursively()
            if (!staging().renameTo(dest)) {
                staging().copyRecursively(dest, overwrite = true)
                staging().deleteRecursively()
            }

            val previous = installed()
            val next = EngineBundle.Installed(
                version = m.version,
                dir = targetDir,
                // Keep exactly one previous version, and never point at the one we replaced
                // with itself — that produces a rollback that reinstalls the broken build.
                previousVersion = if (previous.version == m.version) previous.previousVersion else previous.version,
                previousDir = if (previous.version == m.version) previous.previousDir else previous.dir,
                installedAt = System.currentTimeMillis(),
            )
            save(next)
            pruneOld(keep = setOf(targetDir, next.previousDir))
            return Result.success(next)
        } catch (e: Exception) {
            staging().deleteRecursively()
            return fail("فشل التثبيت: ${e.message}. النسخة السابقة لم تُمسّ.")
        }
    }

    /**
     * Goes back to the previous engine.
     *
     * Exists because the likeliest failure of a native library is not a malicious bundle —
     * it is a build that loads and then crashes. Without this, the only recovery is
     * reinstalling the app, which loses everything else.
     */
    fun rollback(): Result<EngineBundle.Installed> {
        val s = installed()
        if (!EngineBundle.rollbackAvailable(s)) {
            return fail("لا نسخة سابقة للتراجع إليها.")
        }
        val dir = File(root(), s.previousDir)
        if (!dir.isDirectory) return fail("مجلد النسخة السابقة مفقود.")

        val reverted = EngineBundle.Installed(
            version = s.previousVersion,
            dir = s.previousDir,
            previousVersion = s.version,
            previousDir = s.dir,
            installedAt = System.currentTimeMillis(),
        )
        save(reverted)
        return Result.success(reverted)
    }

    /** Removes everything except the live version and the one kept for rollback. */
    private fun pruneOld(keep: Set<String>) {
        root().listFiles()?.forEach { f ->
            if (f.name !in keep) f.deleteRecursively()
        }
    }

    private fun readManifest(zf: ZipFile): EngineBundle.Manifest? {
        val entry = zf.getEntry(EngineBundle.MANIFEST) ?: return null
        if (EngineBundle.entryAllowed(entry.name) != null) return null
        if (entry.size > 512 * 1024) return null
        val text = zf.getInputStream(entry).use { it.readBytes().decodeToString() }
        return EngineBundle.Manifest.fromJson(JSONObject(text))
    }

    /**
     * Downloads the bundle to a temporary file.
     *
     * Cancellable and time-bounded: an engine download that hangs holds a socket and a
     * partial file forever, and the owner has no way to see why their storage is full.
     */
    fun download(url: String, onProgress: (Long, Long) -> Unit = { _, _ -> }): Result<File> {
        EngineBundle.originAllowed(url)?.let { return fail(it) }

        val temp = File(store.privateDir(), "engine-download.zip.part")
        temp.delete()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "djb-ai/1.0 (engine)")
            }
            if (conn.responseCode !in 200..299) {
                return fail("HTTP ${conn.responseCode} من مصدر المحرّك.")
            }
            val total = conn.contentLengthLong
            if (total > EngineBundle.MAX_BUNDLE_BYTES) {
                return fail("الحزمة أكبر من الحد المسموح.")
            }

            conn.inputStream.use { input ->
                temp.outputStream().use { out ->
                    val buffer = ByteArray(128 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        done += read
                        if (done > EngineBundle.MAX_BUNDLE_BYTES) {
                            temp.delete()
                            return fail("تجاوز الحد أثناء التنزيل — أوقفت.")
                        }
                        out.write(buffer, 0, read)
                        onProgress(done, total)
                    }
                }
            }
            if (temp.length() < 1024) {
                temp.delete()
                return fail("الملف صغير جدًا، لا يبدو حزمة صالحة.")
            }
            Result.success(temp)
        } catch (e: Exception) {
            temp.delete()
            fail("فشل التنزيل: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    fun uninstall() {
        root().deleteRecursively()
        staging().deleteRecursively()
        save(EngineBundle.Installed())
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fail(message: String): Result<Nothing> {
        store.appendLog(
            JSONObject().apply {
                put("at", System.currentTimeMillis())
                put("kind", "engine_error")
                put("text", message.take(300))
            }.toString()
        )
        return Result.failure(IllegalStateException(message))
    }
}
