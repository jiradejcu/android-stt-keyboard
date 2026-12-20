// JNI bridge between Kotlin (com.voicekb.asr.WhisperNative) and whisper.cpp.
#include <jni.h>
#include <android/log.h>
#include <string>
#include <thread>
#include <algorithm>
#include <vector>
#include <cstdio>
#include <atomic>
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

// Live (while-you-talk) passes use their own whisper_state, so the settings they change (a short
// audio_ctx) never leak into the final transcription, which uses the context's default state.
static whisper_state *gLive = nullptr;
static whisper_context *gLiveOwner = nullptr;
static std::atomic<bool> gAbortLive{false};

static whisper_state *liveState(whisper_context *ctx) {
    if (gLiveOwner != ctx) {
        if (gLive) whisper_free_state(gLive);
        gLive = whisper_init_state(ctx);
        gLiveOwner = gLive ? ctx : nullptr;
    }
    return gLive;
}

extern "C" JNIEXPORT void JNICALL
Java_com_voicekb_asr_WhisperNative_nativeFree(JNIEnv *, jclass, jlong ptr) {
    auto *ctx = reinterpret_cast<whisper_context *>(ptr);
    if (ctx != nullptr && ctx == gLiveOwner) { whisper_free_state(gLive); gLive = nullptr; gLiveOwner = nullptr; }
    if (ctx != nullptr) whisper_free(ctx);
}

// Stops a live pass that is running now (from another thread), so the final pass can start at once.
extern "C" JNIEXPORT void JNICALL
Java_com_voicekb_asr_WhisperNative_nativeAbortLive(JNIEnv *, jclass) { gAbortLive = true; }

extern "C" JNIEXPORT void JNICALL
Java_com_voicekb_asr_WhisperNative_nativeResetAbort(JNIEnv *, jclass) { gAbortLive = false; }

// For language "auto": Whisper's own detector picks from ~100 languages, so Thai speech often comes
// out as Lao, Khmer, Chinese, etc., and a Thai-tuned model's detector is weaker still. We only ever
// want Thai or English, so compare just those two. Thai wins ties, because Thai with English words
// mixed in must be decoded as Thai (the "th" token still writes English words in English letters).
// Costs no extra time: whisper_full would run the same detection pass itself.
// th/en receive the two probabilities (out of all ~100 languages), for the "thinking" screen.
// With [state] (the live state) it runs there; otherwise on the context's default state.
static const char *pickThaiOrEnglish(whisper_context *ctx, const float *data, int n, int threads,
                                     float &th, float &en, whisper_state *state = nullptr) {
    std::vector<float> probs(whisper_lang_max_id() + 1, 0.0f);
    if (state) {
        if (whisper_pcm_to_mel_with_state(ctx, state, data, n, threads) != 0) return "th";
        if (whisper_lang_auto_detect_with_state(ctx, state, 0, threads, probs.data()) < 0) return "th";
    } else {
        if (whisper_pcm_to_mel(ctx, data, n, threads) != 0) return "th";
        if (whisper_lang_auto_detect(ctx, 0, threads, probs.data()) < 0) return "th";
    }
    th = probs[whisper_lang_id("th")];
    en = probs[whisper_lang_id("en")];
    LOGI("language: th=%.3f en=%.3f", th, en);
    return en > th ? "en" : "th";
}

// Returns UTF-8 bytes "<lang>\t<p_th>\t<p_en>\t<text>" (decoded on the Kotlin side; NewStringUTF
// is not safe for arbitrary UTF-8). <lang> is the language actually used, e.g. the one "auto" chose;
// the probabilities are -1 when the language was fixed and nothing was checked.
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
    p.detect_language  = false;
    p.initial_prompt   = initialPrompt.empty() ? nullptr : initialPrompt.c_str();

    jsize n = env->GetArrayLength(samples);
    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    float pTh = -1.0f, pEn = -1.0f;
    p.language = (lang.empty() || lang == "auto") ? pickThaiOrEnglish(ctx, data, n, p.n_threads, pTh, pEn)
                                                  : lang.c_str();
    int rc = whisper_full(ctx, p, data, n);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (rc != 0) {
        LOGE("whisper_full failed: %d", rc);
        return nullptr;
    }

    char head[64];
    snprintf(head, sizeof head, "%s\t%.4f\t%.4f\t", p.language, pTh, pEn);
    std::string text = head;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg) text += seg;
    }

    jbyteArray out = env->NewByteArray((jsize) text.size());
    env->SetByteArrayRegion(out, 0, (jsize) text.size(), reinterpret_cast<const jbyte *>(text.data()));
    return out;
}

// Language check only (no transcription), for the live "sounds like" bars while you are still talking.
// Returns {p_thai, p_english} out of all languages, or null on failure.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_voicekb_asr_WhisperNative_nativeDetectLanguage(JNIEnv *env, jclass, jlong ptr,
                                                        jfloatArray samples, jint threads) {
    auto *ctx = reinterpret_cast<whisper_context *>(ptr);
    if (ctx == nullptr || samples == nullptr) return nullptr;
    jsize n = env->GetArrayLength(samples);
    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    float th = -1.0f, en = -1.0f;
    if (whisper_state *st = liveState(ctx)) pickThaiOrEnglish(ctx, data, n, threads > 0 ? threads : 4, th, en, st);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (th < 0 || en < 0) return nullptr;
    jfloatArray out = env->NewFloatArray(2);
    const jfloat v[2] = {th, en};
    env->SetFloatArrayRegion(out, 0, 2, v);
    return out;
}

// Quick draft transcription of the audio so far, for live text while you talk. [language] must be
// "th" or "en". Faster than the final pass: the encoder only looks at as much audio as there is
// (audio_ctx) instead of a padded 30 s window, which costs a little accuracy; the final pass,
// run when you stop, is the full-quality one. Returns UTF-8 text, or null if aborted or failed.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_voicekb_asr_WhisperNative_nativeTranscribeLive(JNIEnv *env, jclass, jlong ptr,
                                                        jfloatArray samples, jstring language,
                                                        jstring prompt, jint threads) {
    auto *ctx = reinterpret_cast<whisper_context *>(ptr);
    if (ctx == nullptr || samples == nullptr) return nullptr;
    whisper_state *st = liveState(ctx);
    if (st == nullptr) return nullptr;
    std::string lang = jstr(env, language);
    std::string initialPrompt = jstr(env, prompt);

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.print_progress = false; p.print_realtime = false; p.print_special = false; p.print_timestamps = false;
    p.translate = false; p.no_timestamps = true; p.no_context = true; p.suppress_blank = true;
    p.single_segment = true;
    p.n_threads = threads > 0 ? threads : 4;
    p.language = lang.c_str();
    p.detect_language = false;
    p.initial_prompt = initialPrompt.empty() ? nullptr : initialPrompt.c_str();
    p.abort_callback = [](void *) -> bool { return gAbortLive.load(); };
    p.abort_callback_user_data = nullptr;

    jsize n = env->GetArrayLength(samples);
    // 50 encoder positions per second of audio, plus a little slack; 1500 = the full 30 s.
    p.audio_ctx = std::min(1500, (int) (n / 320) + 64);

    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    int rc = whisper_full_with_state(ctx, st, p, data, n);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (rc != 0 || gAbortLive.load()) return nullptr;

    std::string text;
    const int segments = whisper_full_n_segments_from_state(st);
    for (int i = 0; i < segments; ++i) {
        const char *seg = whisper_full_get_segment_text_from_state(st, i);
        if (seg) text += seg;
    }
    jbyteArray out = env->NewByteArray((jsize) text.size());
    env->SetByteArrayRegion(out, 0, (jsize) text.size(), reinterpret_cast<const jbyte *>(text.data()));
    return out;
}
