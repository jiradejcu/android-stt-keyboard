package com.voicekb.asr

/** Raw JNI functions implemented in app/src/main/cpp/whisper_jni.cpp. */
object WhisperNative {
    init { System.loadLibrary("voicekb") }

    @JvmStatic external fun nativeInit(modelPath: String): Long
    @JvmStatic external fun nativeFree(ptr: Long)
    @JvmStatic external fun nativeTranscribe(
        ptr: Long, samples: FloatArray, language: String, prompt: String, threads: Int
    ): ByteArray?
    /** {p_thai, p_english} out of all languages, or null. */
    @JvmStatic external fun nativeDetectLanguage(ptr: Long, samples: FloatArray, threads: Int): FloatArray?
    /** Quick draft of the audio so far ("th"/"en" only). Null if aborted or failed. */
    @JvmStatic external fun nativeTranscribeLive(
        ptr: Long, samples: FloatArray, language: String, prompt: String, threads: Int
    ): ByteArray?
    @JvmStatic external fun nativeAbortLive()
    @JvmStatic external fun nativeResetAbort()
}
