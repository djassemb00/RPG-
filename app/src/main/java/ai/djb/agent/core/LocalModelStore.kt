package ai.djb.agent.core

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/**
 * The model file on disk: what is here, what it is, and whether it can be trusted.
 *
 * Kept away from [LocalModel] for the same reason [PupilStore] is apart from [Mentorship]:
 * policy must be testable without a filesystem, and only this class touches files.
 *
 * Trust is not a flag the owner sets. A file becomes usable only by being hashed and
 * compared with the value the training notebook printed — the check runs on every load,
 * not once at download, because a file can be replaced between the two.
 */
class LocalModelStore(private val store: JsonStore) {

    companion object {
        private const val STATE = "local_model.json"
        private const val DIR = "models"

        /** Where weights live. App-private: no file manager, no other app, no ADB pull. */
        fun dirFor(store: JsonStore): File = File(store.privateDir(), DIR).apply { mkdirs() }

        fun fileFor(store: JsonStore, modelId: String): File =
            File(dirFor(store), "$modelId.gguf")
    }

    data class State(
        /** Id of the model the owner chose, or empty when none. */
        val modelId: String = "",
        /** Expected SHA-256 from the training notebook. Empty means "not yet supplied". */
        val expectedSha256: String = "",
        /** When the last successful verification happened. Zero means never. */
        val verifiedAt: Long = 0,
        /** Why the last attempt failed, in the owner's terms. Empty when it did not. */
        val lastError: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("model_id", modelId)
            put("expected_sha256", expectedSha256)
            put("verified_at", verifiedAt)
            put("last_error", lastError)
        }

        companion object {
            fun fromJson(o: JSONObject) = State(
                modelId = o.optString("model_id"),
                expectedSha256 = o.optString("expected_sha256"),
                verifiedAt = o.optLong("verified_at"),
                lastError = o.optString("last_error"),
            )
        }
    }

    fun state(): State = State.fromJson(store.readObject(STATE))

    fun save(state: State) = store.writeObject(STATE, state.toJson())

    /** True when a file is present and its bytes hash to the value the owner supplied. */
    fun verify(): Boolean = verifyDetailed().isSuccess

    /**
     * Verifies the file, saying which of the several ways it can fail.
     *
     * The distinction matters: "no file" is a download the owner has not done, while
     * "wrong hash" is a file that must be deleted, not retried. Collapsing them into one
     * boolean is how a corrupted model gets treated as a missing one and loaded.
     */
    fun verifyDetailed(): Result<File> {
        val s = state()
        val size = LocalModel.byId(s.modelId)
            ?: return Result.failure(IllegalStateException("لم أختر نموذجًا بعد."))
        val file = fileFor(store, size.id)
        if (!file.exists()) {
            return Result.failure(IllegalStateException("الملف غير موجود: لم يُنزَّل بعد."))
        }
        if (s.expectedSha256.length != 64) {
            return Result.failure(
                IllegalStateException(
                    "لا بصمة مسجّلة. انسخ SHA-256 من دفتر التدريب — بلا بصمة لا أثق بالملف."
                )
            )
        }
        val actual = sha256(file)
        if (!LocalModel.acceptable(LocalModel.Origin.HUB, s.expectedSha256, actual)) {
            return Result.failure(
                IllegalStateException(
                    "الملف لا يطابق البصمة. حُذف: التحميل تلف أو استُبدل الملف."
                )
            )
        }
        return Result.success(file)
    }

    /** Records the owner's chosen model and expected hash, before any download. */
    fun choose(modelId: String, expectedSha256: String) {
        save(state().copy(modelId = modelId, expectedSha256 = expectedSha256.trim(), lastError = ""))
    }

    fun noteVerified() = save(state().copy(verifiedAt = System.currentTimeMillis(), lastError = ""))

    fun noteError(message: String) = save(state().copy(lastError = message))

    /** Deletes the weights but keeps the choice, so a re-download does not re-ask everything. */
    fun deleteFile() {
        val s = state()
        LocalModel.byId(s.modelId)?.let { runCatching { fileFor(store, it.id).delete() } }
        save(s.copy(verifiedAt = 0))
    }

    /** What is actually on disk, for the UI. Null when nothing is. */
    fun installed(): Pair<LocalModel.Size, File>? {
        val s = state()
        val size = LocalModel.byId(s.modelId) ?: return null
        val file = fileFor(store, size.id)
        return if (file.exists()) size to file else null
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
