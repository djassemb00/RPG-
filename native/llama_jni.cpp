// The JNI bridge between JniLlamaRuntime.kt and the inference engine.
//
// This is a skeleton, and it says so in every function it leaves incomplete. Returning an
// explicit failure is the only honest behaviour available here: a bridge that returns
// plausible-looking text without a model behind it would make the app's "works offline"
// claim false in the one situation that cannot be detected — a demo.
//
// See README.md for what filling these in requires. The signatures are final: a real
// implementation replaces the bodies without touching the Kotlin side.

#include <jni.h>
#include <android/log.h>
#include <string>

#define LOG_TAG "djb-engine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Opaque state for the loaded model. A real implementation holds llama_model*,
// llama_context* and the sampler chain here.
struct EngineState {
    bool loaded = false;
    std::string model_path;
};

EngineState g_state;

jstring to_jstring(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

}  // namespace

extern "C" {

// Loads the shared library itself. Nothing to do beyond succeeding: if the dynamic linker
// got this far, the library and its dependencies resolved. It exists so the Kotlin side
// has a call that can fail loudly before any real work is attempted.
JNIEXPORT jboolean JNICALL
Java_ai_djb_agent_core_JniLlamaRuntime_nativeLoad(JNIEnv*, jclass) {
    LOGI("engine library loaded");
    return JNI_TRUE;
}

// Opens the model file. A real implementation calls llama_load_model_from_file with the
// quantisation the catalog promised, then creates a context sized to the phone's memory.
JNIEXPORT jboolean JNICALL
Java_ai_djb_agent_core_JniLlamaRuntime_nativeLoadModel(JNIEnv* env, jclass, jstring path) {
    if (path == nullptr) return JNI_FALSE;

    const char* raw = env->GetStringUTFChars(path, nullptr);
    if (raw == nullptr) return JNI_FALSE;
    g_state.model_path = raw;
    env->ReleaseStringUTFChars(path, raw);

    // Deliberately not pretending: no engine is linked into this build, so claiming the
    // model loaded would hand Kotlin a state that answers every question with nonsense.
    LOGE("native loadModel is a skeleton: llama.cpp is not linked in this build");
    g_state.loaded = false;
    return JNI_FALSE;
}

// Generates a reply. Returns an empty string on failure; Kotlin treats empty as failure,
// so a half-working bridge can never be mistaken for a working one.
JNIEXPORT jstring JNICALL
Java_ai_djb_agent_core_JniLlamaRuntime_nativeGenerate(
        JNIEnv* env, jclass, jstring prompt, jint max_tokens) {
    if (!g_state.loaded) {
        LOGE("generate called with no model loaded");
        return to_jstring(env, "");
    }
    (void) prompt;
    (void) max_tokens;
    LOGE("native generate is a skeleton: no llama_context exists");
    return to_jstring(env, "");
}

// Releases model and context. Safe to call when nothing is loaded: a crash during cleanup
// is indistinguishable from a crash during use, and just as hard to explain.
JNIEXPORT void JNICALL
Java_ai_djb_agent_core_JniLlamaRuntime_nativeFree(JNIEnv*, jclass) {
    g_state.loaded = false;
    g_state.model_path.clear();
    LOGI("engine state released");
}

}  // extern "C"
