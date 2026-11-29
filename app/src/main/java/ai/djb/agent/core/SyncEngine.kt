package ai.djb.agent.core

import org.json.JSONObject

/**
 * Automatic, conflict-safe sync of everything the agent learned.
 *
 * The old `/sync` carried three files and overwrote one snapshot per client. Both halves
 * were wrong in the same direction: a phone that had been offline for a week would push
 * and quietly erase everything the other phone had learned meanwhile, and the "pull" half
 * never imported anything — it only counted what was on the server and told the user how
 * much they were missing.
 *
 * This class fixes the direction of the arrows:
 *
 *  1. **It carries the same 14 files as a manual backup.** There is one definition of
 *     "everything personal" — [BackupManager.STATE_FILES] — so a file added to backup is
 *     synchronised for free, and a file cannot be in one and silently absent from the other.
 *  2. **A push names the revision it edited.** If another phone moved on, the server
 *     refuses; we pull, merge, and try once more. A refusal is the mechanism that makes
 *     two phones both correct, not an error to be retried blindly.
 *  3. **The merge is per file, never per space.** A phone that only learned lessons pushes
 *     only learned lessons. It cannot touch the diary it did not edit.
 *  4. **Every accepted revision is kept on the server**, so a bad merge is a rollback on
 *     the worker, not a lost month of learning.
 *
 * Deliberately absent, for the same reasons as backup: the ADB private key, API keys, the
 * GitHub token and the worker token are credentials. A synced space is a copy of what the
 * agent knows, not of what it may act with.
 */
/**
 * The transport seam.
 *
 * Multi-device conflict resolution is the kind of logic that is only trustworthy if it can
 * be *run* without a network. Everything below takes a [Transport], so a test can drive two
 * phones against one fake server and observe what happens when they both push — the exact
 * situation that cannot be reproduced on a desk with one phone and no server.
 */
interface SyncTransport {
    fun isConfigured(): Boolean
    fun pull(space: String): JSONObject?
    fun push(space: String, baseRev: Int, device: String, files: JSONObject): CloudBridge.PushResult

    /** Revision list, newest first. Empty when the server cannot answer. */
    fun history(space: String): org.json.JSONArray

    /** The files of one stored revision, or null when that revision is gone. */
    fun revision(space: String, rev: Int): JSONObject?
}

/** Real transport: the existing worker client. */
class CloudTransport(private val cloud: CloudBridge) : SyncTransport {
    override fun isConfigured(): Boolean = cloud.isConfigured()
    override fun pull(space: String): JSONObject? = cloud.pullState(space)
    override fun push(space: String, baseRev: Int, device: String, files: JSONObject) =
        cloud.pushState(space, baseRev, device, files)

    override fun history(space: String): org.json.JSONArray = cloud.history(space) ?: org.json.JSONArray()

    override fun revision(space: String, rev: Int): JSONObject? = cloud.revision(space, rev)
}

class SyncEngine(
    private val store: JsonStore,
    private val settings: SettingsStore,
    private val transport: SyncTransport,
) {
    /** Convenience for production code; tests use the interface directly. */
    constructor(store: JsonStore, settings: SettingsStore, cloud: CloudBridge) :
        this(store, settings, CloudTransport(cloud))


    /** Outcome of one sync attempt, in the user's language rather than an exception. */
    data class Report(
        val ok: Boolean,
        val pushed: Int,
        val pulled: Int,
        val rev: Int,
        val message: String,
        val conflicted: Boolean = false,
    )

    companion object {
        /** Where the last seen server revision is remembered, so the next push is a CAS. */
        private const val REV_FILE = "sync_state.json"
        private const val REV_KEY = "rev"
        private const val AT_KEY = "at"

        /** A file must not be pushed empty: absence and emptiness are different facts. */
        private fun isMeaningful(obj: JSONObject): Boolean = obj.length() > 0

        /**
         * Everything worth syncing, taken straight from the one list that defines it.
         * Exposed so tests can assert sync and backup never drift apart.
         */
        fun payload(store: JsonStore): JSONObject {
            val files = JSONObject()
            BackupManager.STATE_FILES.forEach { name ->
                val obj = store.readObject(name)
                if (isMeaningful(obj)) files.put(name, obj)
            }
            return files
        }
    }

    fun space(): String = settings.cloudClientId

    fun lastRev(): Int = store.readObject(REV_FILE).optInt(REV_KEY, 0)

    private fun rememberRev(rev: Int) {
        store.writeObject(
            REV_FILE,
            JSONObject()
                .put(REV_KEY, rev)
                .put(AT_KEY, System.currentTimeMillis()),
        )
    }

    /**
     * One full round: push what is here, then take what arrived from elsewhere.
     *
     * The order matters and is not arbitrary. We pull *first* to learn the server's
     * revision, merge it into local state, and only then push — so a device coming back
     * after a week offline contributes its new learning instead of overwriting the newer
     * learning it had not seen.
     */
    fun sync(): Report {
        if (!transport.isConfigured()) {
            return Report(false, 0, 0, 0, "المزامنة غير مضبوطة: أدخل رابط العامل ورمزه في الإعدادات.")
        }

        val remote = transport.pull(space())
            ?: return Report(false, 0, 0, 0, "تعذّر الوصول إلى الخادم — تحقّق من الشبكة والرمز.")

        val remoteFiles = remote.optJSONObject("files") ?: JSONObject()
        var rev = remote.optInt("rev", 0)
        val empty = remote.optBoolean("empty", false)

        // 1. Fold in whatever the other devices learned. merge() only writes files the
        //    server actually carries, so it can never blank out a local file.
        var pulled = 0
        if (!empty && remoteFiles.length() > 0) {
            val res = mergeIncoming(remoteFiles)
            pulled = res
        }

        // 2. Push our whole known set, naming the revision we just read.
        var payload = payload(store)
        var push = transport.push(space(), rev, device(), payload)

        // 3. The server refused because a third device pushed between our read and our
        //    write. That is not a failure: pull the new revision, merge again, retry once.
        var conflicted = false
        if (push is CloudBridge.PushResult.Stale) {
            conflicted = true
            rev = push.rev
            val fresh = transport.pull(space())
            val freshFiles = fresh?.optJSONObject("files")
            if (freshFiles != null && freshFiles.length() > 0) {
                pulled += mergeIncoming(freshFiles)
                payload = payload(store)
            }
            push = transport.push(space(), rev, device(), payload)
        }

        return when (push) {
            is CloudBridge.PushResult.Ok -> {
                rememberRev(push.rev)
                Report(
                    ok = true,
                    pushed = payload.length(),
                    pulled = pulled,
                    rev = push.rev,
                    conflicted = conflicted,
                    message = buildString {
                        append("تمّت المزامنة (نسخة ${push.rev}).")
                        if (pulled > 0) append(" استُقبل $pulled ملفًا من أجهزتك.")
                        if (conflicted) append(" حُدِّث جهاز آخر أثناء المزامنة، فدُمجت نسخته.")
                    },
                )
            }
            is CloudBridge.PushResult.Stale -> Report(
                ok = false,
                pushed = 0,
                pulled = pulled,
                rev = push.rev,
                conflicted = true,
                message = "جهاز آخر كتب في اللحظة نفسها. أعد المحاولة بعد لحظات — لم يُفقد شيء.",
            )
            is CloudBridge.PushResult.Failed -> Report(false, 0, pulled, rev, push.reason)
        }
    }

    /**
     * Merges server files into local state with the backup's own rules, so a sync and a
     * restore cannot disagree about what "merge" means.
     *
     * Only files the server carries are touched. That is the whole defence against a
     * device with less history erasing a device with more.
     */
    private fun mergeIncoming(files: JSONObject, preferIncoming: Boolean = false): Int {
        var changed = 0
        BackupManager.STATE_FILES.forEach { name ->
            val incoming = files.optJSONObject(name) ?: return@forEach
            if (!isMeaningful(incoming)) return@forEach
            // Union-style merge by shape: arrays of objects (skills, tasks) are appended
            // without duplicates, maps are merged key-wise, everything else takes the
            // newer value only when local is empty. This is why one phone's lessons and
            // another phone's mood can both survive.
            val local = store.readObject(name)
            val merged = deepMerge(local, incoming, preferIncoming)
            if (merged.toString() != local.toString()) {
                store.writeObject(name, merged)
                changed++
            }
        }
        return changed
    }

    /**
     * Merges [incoming] into [local] without deleting.
     *
     * Objects: union of keys, recursing.
     * Arrays: union by value, local order first (so the diary stays chronological and a
     *         re-sync of the same file does not duplicate entries).
     * Scalars: local wins when it exists, because the phone that is running is the one
     *         the user just talked to.
     */
    private fun deepMerge(local: JSONObject, incoming: JSONObject, preferIncoming: Boolean = false): JSONObject {
        val out = JSONObject(local.toString())
        val keys = incoming.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!out.has(k)) {
                out.put(k, incoming.get(k))
                continue
            }
            val mine = out.opt(k)
            val theirs = incoming.opt(k)
            when {
                mine is JSONObject && theirs is JSONObject ->
                    out.put(k, deepMerge(mine, theirs, preferIncoming))
                mine is org.json.JSONArray && theirs is org.json.JSONArray ->
                    out.put(k, unionArray(mine, theirs))
                // Scalars: during an ordinary sync the running phone wins, because it is the
                // one the user just talked to. During a rollback the reverse must hold — the
                // whole point is to put an old value back. A single rule for both made the
                // rollback silently do nothing to the ladder, which the test caught.
                preferIncoming -> out.put(k, theirs)
                else -> Unit
            }
        }
        return out
    }

    private fun unionArray(local: org.json.JSONArray, incoming: org.json.JSONArray): org.json.JSONArray {
        val seen = HashSet<String>()
        val out = org.json.JSONArray()
        for (i in 0 until local.length()) {
            val v = local.get(i)
            if (seen.add(v.toString())) out.put(v)
        }
        for (i in 0 until incoming.length()) {
            val v = incoming.get(i)
            if (seen.add(v.toString())) out.put(v)
        }
        return out
    }

    /** One stored revision, as the rollback screen needs it: what it is, and when. */
    data class Revision(val rev: Int, val device: String, val at: String, val files: List<String>)

    /**
     * Lists stored revisions, newest first.
     *
     * Returns an empty list rather than throwing when the server cannot answer: an empty
     * history and an unreachable server look the same in the UI, and claiming "no backups
     * exist" when the network is down would be a lie with consequences — the user might
     * conclude there is nothing to restore and stop looking.
     */
    fun revisions(): List<Revision> {
        val arr = transport.history(space())
        val out = ArrayList<Revision>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val files = o.optJSONArray("files")
            val names = ArrayList<String>()
            if (files != null) for (j in 0 until files.length()) names.add(files.optString(j))
            out.add(
                Revision(
                    rev = o.optInt("rev"),
                    device = o.optString("device", "?"),
                    at = o.optString("created_at", ""),
                    files = names,
                )
            )
        }
        return out
    }

    /**
     * Restores the state of one old revision, without discarding newer learning.
     *
     * This is the rule that makes rollback safe rather than destructive: an old revision is
     * a *subset* of what the app knows now — it lacks everything learned since. Restoring it
     * wholesale would delete the last week in order to undo one bad merge, which is a worse
     * outcome than the bug it was meant to fix.
     *
     * So: read the old revision, then push it as a *new* revision built on the current one,
     * with each file passed through the same additive merge. Skills and diary entries come
     * back; nothing that exists only now is removed. The history stays linear and auditable:
     * a rollback is visible as a normal forward revision, not a rewrite of the past.
     */
    fun restore(rev: Int): Report {
        if (!transport.isConfigured()) {
            return Report(false, 0, 0, 0, "المزامنة غير مضبوطة: أدخل رابط العامل ورمزه.")
        }
        val files = transport.revision(space(), rev)
            ?: return Report(false, 0, 0, 0, "تعذّر جلب النسخة $rev — قد تكون خرجت من السجل.")

        if (files.length() == 0) {
            return Report(false, 0, 0, 0, "النسخة $rev فارغة؛ لا شيء يُستعاد.")
        }

        // Local state takes the old revision as arrived history, then a normal sync carries
        // the union upward. Doing it in this order means the merge rules are applied exactly
        // once, by the same code that handles an ordinary second device.
        val restored = mergeIncoming(files, preferIncoming = true)

        val report = sync()
        return report.copy(
            pulled = report.pulled + restored,
            message = if (report.ok) {
                "استُعيدت النسخة $rev ودُمجت مع الحالي ($restored ملفًا). لم يُحذف شيء تعلّمه بعدها."
            } else {
                "طُبِّقت النسخة $rev محليًا، لكن الرفع فشل: ${report.message}"
            },
        )
    }

    /**
     * Stable name for this install, so the server can tell devices apart in its history.
     * Not a credential and not a fingerprint: it is generated once and never leaves the
     * sync request body.
     */
    private fun device(): String {
        var id = store.readObject("sync_device.json").optString("id")
        if (id.isBlank()) {
            id = "device-" + (1000..9999).random() + "-" + System.currentTimeMillis().toString(36)
            store.writeObject("sync_device.json", JSONObject().put("id", id))
        }
        return id
    }
}
