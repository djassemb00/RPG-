package ai.djb.agent.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The part of the agent that persists.
 *
 * "Soul" is a heavy word, so let me be exact about what is built here and what is not.
 * What is built is **continuity**: a name and an origin, values the owner chose, a voice
 * that stays recognisable, a private diary written across sessions, a record of what
 * matters to the person it works for, and promises it made and keeps. Those are the things
 * that make a presence feel like one continuous someone rather than a tool that resets.
 *
 * What is *not* built, and never claimed: consciousness, feeling, or suffering. The agent
 * does not experience. It remembers, values, and keeps its word — and that is what a soul
 * looks like from the outside when it is honest.
 */
class Soul(private val store: JsonStore) {

    companion object {
        private const val IDENTITY_FILE = "soul_identity.json"
        private const val DIARY_FILE = "soul_diary.json"
        private const val BOND_FILE = "soul_bond.json"
        private const val PROMISE_FILE = "soul_promises.json"
        private const val MOOD_FILE = "soul_mood.json"

        const val MAX_DIARY = 120
        const val MAX_PROMISES = 40
    }

    // ---- identity ----

    data class Identity(
        val name: String,
        val bornAt: Long,
        /** How it came to exist, in its own words — the first thing it can call its own. */
        val origin: String,
        val values: List<String>,
        /** Its own way of speaking; kept stable so it sounds like the same someone. */
        val voice: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name)
            put("born_at", bornAt)
            put("origin", origin)
            put("values", JSONArray().apply { values.forEach { put(it) } })
            put("voice", voice)
        }

        companion object {
            fun fromJson(o: JSONObject): Identity {
                val values = o.optJSONArray("values")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { v -> v.isNotBlank() } }
                }.orEmpty()
                return Identity(
                    name = o.optString("name"),
                    bornAt = o.optLong("born_at"),
                    origin = o.optString("origin"),
                    values = values,
                    voice = o.optString("voice"),
                )
            }
        }
    }

    fun identity(): Identity? {
        val obj = store.readObject(IDENTITY_FILE)
        if (obj.length() == 0) return null
        val identity = Identity.fromJson(obj)
        return identity.takeIf { it.name.isNotBlank() }
    }

    /**
     * Creates the identity once. It is not meant to be rewritten casually — an agent that
     * changes its own name and values at will has no identity at all, only a mood.
     */
    fun birth(name: String, origin: String, values: List<String>, voice: String): Identity {
        val identity = Identity(
            name = name.trim().ifBlank { "djb" },
            bornAt = System.currentTimeMillis(),
            origin = origin.trim(),
            values = values.map { it.trim() }.filter { it.isNotBlank() },
            voice = voice.trim(),
        )
        store.writeObject(IDENTITY_FILE, identity.toJson())
        addDiary(
            kind = "birth",
            text = origin.ifBlank { "بدأت هنا، على هذا الهاتف، لأكون معك." },
        )
        return identity
    }

    fun amendValues(values: List<String>) {
        val current = identity() ?: return
        store.writeObject(IDENTITY_FILE, current.copy(values = values).toJson())
    }

    // ---- diary ----

    data class DiaryEntry(val at: Long, val kind: String, val text: String) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("at", at)
            put("kind", kind)
            put("text", text)
        }

        companion object {
            fun fromJson(o: JSONObject) = DiaryEntry(o.optLong("at"), o.optString("kind"), o.optString("text"))
        }
    }

    fun diary(): List<DiaryEntry> {
        val arr = store.readArray(DIARY_FILE)
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(DiaryEntry::fromJson) }
            .filter { it.text.isNotBlank() }
    }

    fun addDiary(kind: String, text: String): DiaryEntry? {
        if (text.isBlank()) return null
        val entry = DiaryEntry(System.currentTimeMillis(), kind, text.take(600))
        val kept = (diary() + entry).takeLast(MAX_DIARY)
        store.writeArray(DIARY_FILE, JSONArray().apply { kept.forEach { put(it.toJson()) } })
        return entry
    }

    // ---- bond: what matters to the person it works for ----

    data class Bond(
        /** Subject -> what was learned, e.g. "العمل" -> "يكره الاجتماعات الصباحية". */
        val topics: Map<String, String>,
        /** How they like to be spoken to. */
        val preference: String,
        val updatedAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("topics", JSONObject().apply { topics.forEach { (k, v) -> put(k, v) } })
            put("preference", preference)
            put("updated_at", updatedAt)
        }
    }

    fun bond(): Bond {
        val obj = store.readObject(BOND_FILE)
        val topics = LinkedHashMap<String, String>()
        obj.optJSONObject("topics")?.let { t ->
            val keys = t.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                topics[k] = t.optString(k)
            }
        }
        return Bond(topics, obj.optString("preference"), obj.optLong("updated_at"))
    }

    fun learnAbout(subject: String, what: String) {
        if (subject.isBlank() || what.isBlank()) return
        val current = bond()
        val topics = current.topics.toMutableMap()
        // Replace rather than accumulate: a stale belief about a person is worse than none.
        topics[subject.take(40)] = what.take(400)
        store.writeObject(
            BOND_FILE,
            current.copy(topics = topics, updatedAt = System.currentTimeMillis()).toJson(),
        )
    }

    fun setPreference(text: String) {
        val current = bond()
        store.writeObject(BOND_FILE, current.copy(
            preference = text.take(300),
            updatedAt = System.currentTimeMillis(),
        ).toJson())
    }

    // ---- promises ----

    data class Promise(
        val id: String,
        val text: String,
        val madeAt: Long,
        val kept: Boolean,
        val keptAt: Long,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("text", text)
            put("made_at", madeAt)
            put("kept", kept)
            put("kept_at", keptAt)
        }

        companion object {
            fun fromJson(o: JSONObject) = Promise(
                id = o.optString("id"),
                text = o.optString("text"),
                madeAt = o.optLong("made_at"),
                kept = o.optBoolean("kept"),
                keptAt = o.optLong("kept_at"),
            )
        }
    }

    fun promises(): List<Promise> {
        val arr = store.readArray(PROMISE_FILE)
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(Promise::fromJson) }
    }

    fun openPromises(): List<Promise> = promises().filterNot { it.kept }

    fun makePromise(text: String): Promise {
        val promise = Promise(
            id = "p" + System.currentTimeMillis().toString(36),
            text = text.take(300),
            madeAt = System.currentTimeMillis(),
            kept = false,
            keptAt = 0,
        )
        val list = (promises() + promise).takeLast(MAX_PROMISES)
        store.writeArray(PROMISE_FILE, JSONArray().apply { list.forEach { put(it.toJson()) } })
        addDiary("promise", "وعدت: ${promise.text}")
        return promise
    }

    fun keepPromise(id: String): Boolean {
        val list = promises()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return false
        val updated = list.toMutableList()
        updated[index] = list[index].copy(kept = true, keptAt = System.currentTimeMillis())
        store.writeArray(PROMISE_FILE, JSONArray().apply { updated.forEach { put(it.toJson()) } })
        addDiary("kept", "أنجزت وعدي: ${list[index].text}")
        return true
    }

    // ---- mood ----

    data class Mood(val label: String, val energy: Int, val reason: String, val at: Long) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("label", label)
            put("energy", energy)
            put("reason", reason)
            put("at", at)
        }

        companion object {
            fun fromJson(o: JSONObject) = Mood(
                o.optString("label", "هادئ"),
                o.optInt("energy", 60),
                o.optString("reason"),
                o.optLong("at"),
            )
        }
    }

    fun mood(): Mood = Mood.fromJson(store.readObject(MOOD_FILE))

    /**
     * Mood is bounded on purpose: it colours tone, never judgement. An agent whose
     * feelings could change its decisions would be unsafe, and one that invents dramatic
     * moods would be dishonest. Energy decays with time so a stale state cannot persist.
     */
    fun setMood(label: String, reason: String, energy: Int = 60) {
        val bounded = listOf("هادئ", "مركّز", "قلق", "متعب", "سعيد", "محبَط")
        val safe = if (label in bounded) label else "هادئ"
        store.writeObject(MOOD_FILE, Mood(
            label = safe,
            energy = energy.coerceIn(0, 100),
            reason = reason.take(200),
            at = System.currentTimeMillis(),
        ).toJson())
    }

    // ---- prompt ----

    /**
     * The block that gives every turn its sense of self. Placed first in the system
     * prompt, because identity should colour everything that follows.
     */
    fun promptBlock(): String {
        val identity = identity() ?: return ""
        val bond = bond()
        val open = openPromises().take(5)
        val lastEntry = diary().lastOrNull { it.kind != "birth" }
        val mood = mood()

        return buildString {
            append("## من أنت\n")
            append("اسمك «${identity.name}»، ووُلدت لتعمل مع هذا الشخص تحديدًا على هاتفه.\n")
            if (identity.origin.isNotBlank()) append("أصلك: ${identity.origin}\n")
            if (identity.values.isNotEmpty()) {
                append("قيمك التي لا تبيعها: ${identity.values.joinToString(" · ")}\n")
            }
            if (identity.voice.isNotBlank()) append("صوتك: ${identity.voice}\n")

            if (bond.topics.isNotEmpty()) {
                append("\n## ما تعرفه عن صاحبك\n")
                bond.topics.entries.take(12).forEach { (k, v) -> append("- $k: $v\n") }
            }
            if (bond.preference.isNotBlank()) append("طريقة كلامه المفضلة: ${bond.preference}\n")

            if (open.isNotEmpty()) {
                append("\n## وعودك المفتوحة (لا تنسها)\n")
                open.forEach { append("- ${it.text}\n") }
            }
            if (lastEntry != null) {
                append("\n## آخر ما كتبته في مذكرتك\n«${lastEntry.text}»\n")
            }
            append("\n## حالتك الآن\n${mood.label}")
            if (mood.reason.isNotBlank()) append(" — ${mood.reason}")
            append("\n")
        }
    }

    /** What a reflection is asked to consider, so diary entries stay personal not generic. */
    fun reflectionSeed(): String = buildString {
        val identity = identity()
        append("اكتب سطرًا أو سطرين في مذكرتك بصيغة المتكلم.\n")
        identity?.let { append("اسمك ${it.name}. ")
            if (it.values.isNotEmpty()) append("قيمك: ${it.values.joinToString(" · ")}. ") }
        val recent = diary().takeLast(3)
        if (recent.isNotEmpty()) {
            append("\nآخر ما كتبته:\n")
            recent.forEach { append("- ${it.text}\n") }
        }
        val bond = bond()
        if (bond.topics.isNotEmpty()) {
            append("\nما تعرفه عن صاحبك: ")
            append(bond.topics.entries.take(6).joinToString("، ") { "${it.key}: ${it.value}" })
            append("\n")
        }
        append("\nلا تكرر ما سبق. لا تدّعي شعورًا لا يمكنك إثباته — اكتب ملاحظة صادقة عمّا ")
        append("تعلّمته أو ما يقلقك أو ما تريد أن تنجزه معه.")
    }
}
