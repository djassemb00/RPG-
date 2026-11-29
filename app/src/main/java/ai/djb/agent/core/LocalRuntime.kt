package ai.djb.agent.core

/**
 * The seam between the app and a local inference engine.
 *
 * Deliberately an interface, and deliberately the only thing that knows about a runtime.
 * The reason is not tidiness: every other part of the app must be testable on a JVM that
 * has no native libraries, no model file and no phone. If [LocalModel] logic reached into
 * llama.cpp directly, none of its rules could be tested, and the rules are the whole value.
 *
 * An implementation that cannot run is [Absent] — which is not a placeholder or a stub but
 * the honest state of this build: the engine ships as a separate opt-in download, because
 * bundling ~40MB of native code into every APK for a feature many will never enable is a
 * cost paid by everyone for the choice of a few.
 */
interface LocalRuntime {

    /** Whether an engine is actually present and usable. Never optimistic. */
    fun available(): Boolean

    /** The model currently loaded, if any. */
    fun loaded(): LocalModel.Size?

    /**
     * Loads a verified model file, or explains why it cannot.
     *
     * The caller must have verified the checksum already; this is not the layer that
     * decides whether a file is trustworthy, only whether it is loadable.
     */
    fun load(model: LocalModel.Size, path: String): Result<Unit>

    /** Releases memory. A 1GB allocation held for no reason is a killed app later. */
    fun unload()

    /**
     * Generates a reply for a prompt.
     *
     * Suspending because generation takes seconds: doing it on the main thread would be a
     * frozen UI on the one screen where the owner is waiting to see whether this works.
     */
    suspend fun generate(prompt: String, maxTokens: Int = 256): Result<String>

    /** No engine anywhere. The default for this build, and it says so. */
    class Absent : LocalRuntime {
        override fun available(): Boolean = false
        override fun loaded(): LocalModel.Size? = null
        override fun load(model: LocalModel.Size, path: String): Result<Unit> =
            Result.failure(IllegalStateException(notInstalledNote))
        override fun unload() = Unit
        override suspend fun generate(prompt: String, maxTokens: Int): Result<String> =
            Result.failure(IllegalStateException(notInstalledNote))

        companion object {
            const val notInstalledNote =
                "محرّك التشغيل المحلي غير مثبّت في هذه النسخة: ملفات التشغيل الأصلية " +
                    "تُنزَّل اختياريًا، لا تُحزَم في كل APK. النموذج والبيانات جاهزان، والتشغيل " +
                    "يبدأ عند تثبيت المحرّك."
        }
    }
}
