package ai.djb.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The engine, once its native half is installed.
 *
 * The native library is **not** in this repository. It is built by
 * `.github/workflows/engine.yml` from `native/` (llama.cpp as a submodule pin) and arrives
 * as a signed, hashed bundle through [EngineInstaller]. That is the honest split: the
 * Kotlin side is reviewable and testable here, and the C++ side is upstream code pinned by
 * commit rather than code I hand-wrote and asked you to trust.
 *
 * Every native call is wrapped. A native library fails by crashing the process, not by
 * throwing, so the only defence available in Kotlin is to load it deliberately, once, and
 * to treat "loaded" as a fact to be checked rather than assumed.
 */
class JniLlamaRuntime(
    private val installer: EngineInstaller,
    private val modelStore: LocalModelStore,
    private val deviceAbis: List<String>,
) : LocalRuntime {

    companion object {
        private const val ENTRY = "libllama_jni.so"

        /**
         * One loader per process.
         *
         * `System.load` with the same absolute path twice throws, and a second engine would
         * double the memory. So the actual load happens once and the outcome is remembered —
         * including failure, because retrying a broken library on every question turns one
         * crash into a crash loop.
         */
        @Volatile
        private var loadedPath: String? = null

        @Volatile
        private var loadFailure: String? = null

    }

    /**
     * Native entry points, declared on the class itself and not in the companion.
     *
     * This is not style. A JNI symbol encodes the declaring class, so a method inside a
     * Kotlin `companion object` needs `..._00024Companion_...` in C++, and declaring it
     * here while pointing the C++ at the companion name produces an UnsatisfiedLinkError at
     * load time — the kind of failure that only appears on a device, never in a unit test.
     */
    private external fun nativeLoad(path: String): Boolean

    private external fun nativeLoadModel(path: String): Boolean

    private external fun nativeGenerate(prompt: String, maxTokens: Int): String

    private external fun nativeFree()

    private var current: LocalModel.Size? = null

    override fun available(): Boolean = loadOutcome() == null

    /** Null when the engine is usable; otherwise the reason, in the owner's terms. */
    fun loadOutcome(): String? {
        if (loadFailure != null) return loadFailure

        val live = installer.liveDir() ?: return "محرّك التشغيل غير مثبّت."
        val lib = installer.libraryPath(ENTRY)
            ?: return "المحرّك مثبّت لكن مكتبته ($ENTRY) مفقودة."

        val manifestVersion = installer.installed().version
        if (manifestVersion.isBlank()) return "لا نسخة محرّك مسجّلة."

        if (loadedPath == lib) return null

        return try {
            // The JVM has to map the library before any symbol resolves. `nativeLoad` is a
            // call *into* the library, so it can only be made after this succeeds — and
            // getting the order backwards is an UnsatisfiedLinkError that looks like a
            // missing symbol rather than a missing load.
            System.load(lib)
            nativeLoad(lib)
            loadedPath = lib
            loadFailure = null
            null
        } catch (e: Throwable) {
            // UnsatisfiedLinkError is a Throwable, not an Exception: catching Exception
            // here would let a missing symbol escape as a process crash.
            loadFailure = "فشل تحميل المحرّك: ${e.message ?: e::class.java.simpleName}"
            loadFailure
        }
    }

    override fun loaded(): LocalModel.Size? = current.takeIf { loadOutcome() == null }

    override fun load(model: LocalModel.Size, path: String): Result<Unit> {
        loadOutcome()?.let { return Result.failure(IllegalStateException(it)) }

        val file = java.io.File(path)
        if (!file.isFile) {
            return Result.failure(IllegalStateException("ملف النموذج غير موجود: $path"))
        }
        // The model must be the one that was verified, not merely a file of the right size.
        if (!modelStore.verify()) {
            return Result.failure(
                IllegalStateException(
                    modelStore.verifyDetailed().exceptionOrNull()?.message
                        ?: "الملف لم يجتز التحقق."
                )
            )
        }

        return try {
            // The native side reads the path itself; Kotlin only says which file to open.
            val ok = nativeLoadModel(file.absolutePath)
            if (!ok) {
                Result.failure(IllegalStateException("تعذّر تحميل النموذج في المحرّك."))
            } else {
                current = model
                Result.success(Unit)
            }
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("فشل تحميل النموذج: ${e.message}"))
        }
    }

    override fun unload() {
        if (loadOutcome() == null) {
            runCatching { nativeFree() }
        }
        current = null
    }

    override suspend fun generate(prompt: String, maxTokens: Int): Result<String> =
        // Generation is CPU-bound for seconds. On the caller's thread it would freeze the
        // screen exactly when the owner is watching to see whether this works at all.
        withContext(Dispatchers.Default) {
            loadOutcome()?.let { return@withContext Result.failure(IllegalStateException(it)) }
            if (current == null) {
                return@withContext Result.failure(IllegalStateException("لا نموذج محمّل."))
            }
            try {
                val text = nativeGenerate(prompt, maxTokens)
                if (text.isBlank()) {
                    Result.failure(IllegalStateException("المحرّك أعاد نصًا فارغًا."))
                } else {
                    Result.success(text)
                }
            } catch (e: Throwable) {
                Result.failure(IllegalStateException("فشل التوليد: ${e.message}"))
            }
        }
}
