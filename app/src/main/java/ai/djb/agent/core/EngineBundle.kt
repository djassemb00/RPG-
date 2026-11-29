package ai.djb.agent.core

/**
 * The engine bundle: the native code that can actually run a model.
 *
 * This exists because the app cannot ship it: ~40MB of ABI-specific binaries in every APK
 * is a cost paid by every user for a feature few enable. So it is downloaded — and a
 * downloaded native library is the single most dangerous thing this project accepts. It
 * runs with the app's own permissions, in the app's own process.
 *
 * Every rule below is therefore a refusal rule, kept pure so it can be tested exhaustively.
 */
object EngineBundle {

    /** Manifest inside the bundle, describing what it is before anything is installed. */
    data class Manifest(
        val version: String,
        val abi: String,
        /** SHA-256 of each library entry, so a swapped file inside a signed zip is caught. */
        val files: Map<String, String>,
    ) {
        fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
            put("version", version)
            put("abi", abi)
            put("files", org.json.JSONObject(files as Map<*, *>))
        }

        companion object {
            fun fromJson(o: org.json.JSONObject): Manifest? {
                val version = o.optString("version")
                val abi = o.optString("abi")
                val filesObj = o.optJSONObject("files") ?: return null
                val map = LinkedHashMap<String, String>()
                val keys = filesObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = filesObj.optString(k)
                }
                if (version.isBlank() || abi.isBlank() || map.isEmpty()) return null
                return Manifest(version, abi, map)
            }
        }
    }

    /** What is installed right now. Versioned so a rollback has somewhere to go back to. */
    data class Installed(
        val version: String = "",
        /** Directory name under the engine root, e.g. "v1.2.0-arm64-v8a". */
        val dir: String = "",
        /** The version that was live before this one, kept for one-step rollback. */
        val previousVersion: String = "",
        val previousDir: String = "",
        val installedAt: Long = 0,
    ) {
        fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
            put("version", version)
            put("dir", dir)
            put("previous_version", previousVersion)
            put("previous_dir", previousDir)
            put("installed_at", installedAt)
        }

        companion object {
            fun fromJson(o: org.json.JSONObject) = Installed(
                version = o.optString("version"),
                dir = o.optString("dir"),
                previousVersion = o.optString("previous_version"),
                previousDir = o.optString("previous_dir"),
                installedAt = o.optLong("installed_at"),
            )
        }
    }

    const val MANIFEST = "manifest.json"

    /**
     * Size caps. A zip bomb is not a theoretical attack on a phone: it fills storage and
     * the OS starts deleting other apps' caches, which the owner experiences as the phone
     * misbehaving for no reason.
     */
    const val MAX_BUNDLE_BYTES = 600L * 1024 * 1024
    const val MAX_UNCOMPRESSED_BYTES = 900L * 1024 * 1024
    const val MAX_ENTRIES = 400

    /** The ABIs this build can load. Others are dead weight at best, incompatible at worst. */
    val supportedAbis: Set<String> = setOf("arm64-v8a", "armeabi-v7a")

    /**
     * Whether a bundle may be downloaded from a URL.
     *
     * Same standard as model weights, for the same reason, but stricter in one respect:
     * an engine bundle is *executed*, so there is no "official fallback" domain that gets
     * a pass for being convenient.
     */
    fun originAllowed(url: String): String? {
        val u = url.trim()
        if (u.isEmpty()) return "الرابط فارغ."
        if (!u.startsWith("https://")) return "المحرّك يُنزَّل عبر https فقط."
        val host = u.removePrefix("https://").substringBefore('/').substringBefore(':').lowercase()
        val ok = host == "github.com" ||
            host == "objects.githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
        return if (ok) null else "المصدر مرفوض ($host). المحرّك من إصدارات GitHub فقط."
    }

    /**
     * Whether this phone can run the bundle at all.
     *
     * Checked before the download, because discovering an ABI mismatch after 40MB of
     * traffic and an install attempt is a bad trade.
     */
    fun abiMatches(manifestAbi: String, deviceAbis: List<String>): Boolean {
        val wanted = manifestAbi.trim()
        if (wanted.isEmpty()) return false
        // The bundle declares exactly one ABI; it must be one this device actually reports.
        if (wanted !in supportedAbis) return false
        return deviceAbis.any { it.equals(wanted, ignoreCase = true) }
    }

    /**
     * Rejects a zip entry name that could escape the install directory.
     *
     * "Zip slip" is the oldest archive bug there is: an entry named `../../files/x.so`
     * writes outside the destination and can overwrite anything the app can write. There
     * is no version of this check that is optional.
     */
    fun entryAllowed(name: String): String? {
        if (name.isBlank()) return "اسم مدخل فارغ."
        if (name.contains('\u0000')) return "اسم مدخل فيه رمز تحكم: $name"
        if (name.startsWith("/") || name.startsWith("\\")) return "مسار مطلق مرفوض: $name"
        if (name.contains('\\')) return "مسار بشرطة خلفية مرفوض: $name"
        // Windows drive letters and other rooted forms.
        if (Regex("^[A-Za-z]:").containsMatchIn(name)) return "مسار بقرص مرفوض: $name"

        val segments = name.split('/')
        if (segments.any { it == ".." }) return "خروج من المجلد مرفوض: $name"
        if (segments.any { it == "." }) return "مسار نسبي مرفوض: $name"

        // Only what the engine actually needs. An .so is expected; anything else is either
        // the manifest or something that has no business in an engine bundle.
        val isLib = name.startsWith("lib/") && name.endsWith(".so")
        val isManifest = name == MANIFEST
        if (!isLib && !isManifest) return "مدخل غير مسموح: $name"
        return null
    }

    /**
     * Whether a manifest describes a bundle that can be installed here.
     *
     * Separate from [entryAllowed] on purpose: a bundle can have perfectly safe entries and
     * still be for the wrong phone, and those failures need different messages.
     */
    fun manifestProblem(manifest: Manifest?, deviceAbis: List<String>): String? = when {
        manifest == null -> "ملف manifest.json غير صالح أو مفقود."
        manifest.version.isBlank() -> "النسخة غير مذكورة."
        manifest.files.isEmpty() -> "لا ملفات معلنة، فلا يمكن التحقق من شيء."
        !abiMatches(manifest.abi, deviceAbis) ->
            "الحزمة لمعمارية ${manifest.abi}، والهاتف ${deviceAbis.joinToString("، ")}."
        manifest.files.keys.any { entryAllowed(it) != null } ->
            "الحزمة تعلن مدخلًا غير مسموح: " +
                manifest.files.keys.first { entryAllowed(it) != null }
        else -> null
    }

    /**
     * Whether every declared file hash is a real hash.
     *
     * A manifest of empty strings would otherwise verify trivially, which is the same hole
     * as an empty checksum for the weights.
     */
    fun hashesWellFormed(manifest: Manifest): Boolean =
        manifest.files.values.all { it.length == 64 && it.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' } }

    /** Whether a declared entry matches what was actually unpacked. */
    fun fileMatches(declared: String, actual: String): Boolean =
        declared.length == 64 && actual.length == 64 && declared.equals(actual, ignoreCase = true)

    /**
     * One step of rollback, and only one.
     *
     * Keeping a history of versions is how an app ends up with gigabytes of dead binaries.
     * One previous version is enough to recover from a bad update, and small enough to
     * reason about.
     */
    fun rollbackAvailable(installed: Installed): Boolean =
        installed.previousVersion.isNotBlank() && installed.previousDir.isNotBlank()

    /**
     * Whether a version string is newer than what is installed.
     *
     * Compared numerically segment by segment: lexicographic comparison says "1.10.0" is
     * older than "1.9.0", which is the classic way to ship an upgrade nobody receives.
     */
    fun isNewer(candidate: String, current: String): Boolean {
        if (current.isBlank()) return true
        val a = candidate.split('.', '-', '+').mapNotNull { it.toIntOrNull() }
        val b = current.split('.', '-', '+').mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** The honest consent text, shown before a download starts. */
    val consent: String =
        "المحرّك ملفات أصلية تعمل بصلاحيات التطبيق نفسه — أخطر ما أُنزّله. " +
            "لذلك: من إصدارات GitHub فقط، ببصمة SHA-256 لكل ملف داخله، وبرفض أي " +
            "مسار يحاول الخروج من مجلد التثبيت. وتُحفظ نسخة واحدة سابقة للتراجع."

    /** What the engine provides once installed, in the owner's terms. */
    val capabilityNote: String =
        "بعد تثبيت المحرّك يعمل النموذج المحلي فعلًا: إجابات من الهاتف، بلا إنترنت، " +
            "بلا تكلفة، وعلى بيانات لم تغادر الجهاز."
}
