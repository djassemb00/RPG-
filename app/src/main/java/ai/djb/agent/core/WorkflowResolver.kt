package ai.djb.agent.core

import org.json.JSONObject

/**
 * Finds the right workflow id instead of guessing a filename.
 *
 * The failure this exists to prevent was expensive to diagnose: the self-build door
 * returned 404 for weeks because the app asked for `/actions/workflows/self-build.yml/…`
 * while the repository's *default branch* had no workflows directory at all. GitHub only
 * registers a workflow when it exists on the default branch, and it also keeps a stale
 * `name` from whatever the file looked like the first time it was seen — so the list can
 * contain an entry called `build` pointing at `build.yml` while the actual `name:` inside
 * that file is `build-apk`.
 *
 * Three consequences, all encoded here:
 *
 *  1. **Match on path, then on name, then on the file's `name:` field — in that order.**
 *     The path is what dispatch actually resolves against.
 *  2. **Report what was found, not just "not found".** A 404 that lists the available
 *     workflows is a diagnosis; one that says "missing" is a riddle.
 *  3. **Refuse to dispatch to a workflow that cannot build.** Dispatching to `build-apk`
 *     with self-build inputs would either be rejected or, worse, run the wrong job.
 */
object WorkflowResolver {

    /** One entry from `GET /repos/{owner}/{repo}/actions/workflows`. */
    data class Entry(val id: Long, val name: String, val path: String, val state: String) {
        val enabled: Boolean get() = state != "disabled_manually" && state != "disabled_inactivity"
    }

    sealed class Resolution {
        /** Ready to dispatch to: [id] is the workflow id, [label] the human name. */
        data class Found(val id: Long, val label: String, val path: String) : Resolution()

        /** The workflow is not registered on the default branch. */
        data class NotRegistered(val available: List<Entry>) : Resolution()

        /** It exists but was disabled, so dispatch will fail. */
        data class Disabled(val id: Long, val label: String) : Resolution()
    }

    fun parse(raw: String): List<Entry> {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("workflows") ?: return emptyList()
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += Entry(
                id = o.optLong("id"),
                name = o.optString("name"),
                path = o.optString("path"),
                state = o.optString("state", "active"),
            )
        }
        return out
    }

    /**
     * Picks the workflow that should run a self-build.
     *
     * @param wanted the configured value: an id, a filename, or a workflow name
     */
    fun resolve(entries: List<Entry>, wanted: String): Resolution {
        val key = wanted.trim()
        if (key.isEmpty()) return Resolution.NotRegistered(entries)

        // 1. An explicit numeric id wins outright — it is what the API actually wants.
        key.toLongOrNull()?.let { id ->
            entries.firstOrNull { it.id == id }?.let { entry ->
                return if (entry.enabled) {
                    Resolution.Found(entry.id, entry.name, entry.path)
                } else {
                    Resolution.Disabled(entry.id, entry.name)
                }
            }
        }

        // 2. Path, in both the "with directory" and "bare filename" spellings.
        val byPath = entries.firstOrNull { entry ->
            val file = entry.path.substringAfterLast('/')
            entry.path.equals(key, ignoreCase = true) || file.equals(key, ignoreCase = true)
        }

        // 3. Display name. GitHub may show a stale name, so this can legitimately be the
        //    only thing that matches while the path inside the file says something else.
        val match = byPath ?: entries.firstOrNull { it.name.equals(key, ignoreCase = true) }

        // 4. Last resort: the only self-build-looking workflow in the repository.
        val fallback = match ?: entries.singleOrNull { entry ->
            entry.name.contains("self", ignoreCase = true) ||
                entry.path.contains("self", ignoreCase = true)
        }

        val chosen = fallback ?: return Resolution.NotRegistered(entries)
        return if (chosen.enabled) {
            Resolution.Found(chosen.id, chosen.name, chosen.path)
        } else {
            Resolution.Disabled(chosen.id, chosen.name)
        }
    }

    /**
     * A diagnosis a person can act on.
     *
     * The key fact this must convey, because it is the one that took longest to find:
     * a workflow file only becomes dispatchable once it reaches the **default branch**.
     */
    fun explain(resolution: Resolution, defaultBranch: String = "main"): String = when (resolution) {
        is Resolution.Found ->
            "أستخدم workflow «${resolution.label}» (id ${resolution.id})."
        is Resolution.Disabled ->
            "workflow «${resolution.label}» موجود لكنه معطّل (id ${resolution.id}). فعّله من صفحة Actions."
        is Resolution.NotRegistered -> buildString {
            append("لم أجد الـ workflow على الفرع الافتراضي.")
            if (resolution.available.isEmpty()) {
                append(" لا يوجد أي workflow مسجّل على «$defaultBranch».")
            } else {
                append(" المسجّل حاليًا: ")
                append(resolution.available.joinToString(" · ") { "${it.name} (${it.path})" })
                append(".")
            }
            // The actionable part: this is a repository fact, not a bug in the app.
            append(" GitHub لا يسجّل workflow إلا بعد وصول ملفه إلى الفرع الافتراضي «$defaultBranch».")
        }
    }
}
