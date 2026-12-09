// JNI bridge between Kotlin (com.voicekb.asr.WhisperNative) and whisper.cpp.
#include <jni.h>
#include <android/log.h>
#include <string>
#include <thread>
#include <algorithm>
#include "whisper.h"

#define TAG "VoiceKB-native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static std::string jstr(JNIEnv *env, jstring s) {
    if (s == nullptr) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_voicekb_asr_WhisperNative_nativeInit(JNIEnv *env, jclass, jstring modelPath) {
    std::string path = jstr(env, modelPath);
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(path.c_str(), cparams);
    if (ctx == nullptr) {
        LOGE("failed to load model: %s", path.c_str());
        return 0;
    }
    LOGI("loaded model %s (%s)", path.c_str(), whisper_print_system_info());
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_voicekb_asr_WhisperNative_nativeFree(JNIEnv *, jclass, jlong ptr) {
    if (ptr != 0) whisper_free(reinterpret_cast<whisper_context *>(ptr));
}

// Returns UTF-8 bytes (decoded on the Kotlin side; NewStringUTF is not safe for arbitrary UTF-8).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_voicekb_asr_WhisperNative_nativeTranscribe(JNIEnv *env, jclass, jlong ptr,
                                                    jfloatArray samples, jstring language,
                                                    jstring prompt, jint threads) {
    auto *ctx = reinterpret_cast<whisper_context *>(ptr);
    if (ctx == nullptr || samples == nullptr) return nullptr;

    std::string lang = jstr(env, language);
    std::string initialPrompt = jstr(env, prompt);

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_special    = false;
    p.print_timestamps = false;
    p.translate        = false;
    p.no_timestamps    = true;
    p.no_context       = true;
    p.suppress_blank   = true;
    p.n_threads        = threads > 0 ? threads
                                     : std::max(1, std::min(4, (int) std::thread::hardware_concurrency()));
    p.language         = lang.empty() ? "auto" : lang.c_str();
    p.detect_language  = false;
    p.initial_prompt   = initialPrompt.empty() ? nullptr : initialPrompt.c_str();

    jsize n = env->GetArrayLength(samples);
    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    int rc = whisper_full(ctx, p, data, n);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (rc != 0) {
        LOGE("whisper_full failed: %d", rc);
        return nullptr;
    }

    std::string text;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg) text += seg;
    }

    jbyteArray out = env->NewByteArray((jsize) text.size());
    env->SetByteArrayRegion(out, 0, (jsize) text.size(), reinterpret_cast<const jbyte *>(text.data()));
    return out;
}
