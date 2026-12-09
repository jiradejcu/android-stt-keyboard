package com.voicekb.asr

/** Raw JNI functions implemented in app/src/main/cpp/whisper_jni.cpp. */
object WhisperNative {
    init { System.loadLibrary("voicekb") }

    @JvmStatic external fun nativeInit(modelPath: String): Long
    @JvmStatic external fun nativeFree(ptr: Long)
    @JvmStatic external fun nativeTranscribe(
        ptr: Long, samples: FloatArray, language: String, prompt: String, threads: Int
    ): ByteArray?
}
