package com.voicekb.asr

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * Holds the single loaded whisper model. The model file lives at files/models/model.bin;
 * import a new one (e.g. your fine-tuned ggml model) with [importModel].
 */
object ModelManager {
    private var ptr: Long = 0L
    private var loadedStamp: Long = -1L

    fun modelFile(ctx: Context): File = File(ctx.filesDir, "models/model.bin")

    fun hasModel(ctx: Context): Boolean = modelFile(ctx).let { it.exists() && it.length() > 0 }

    /** Loads (or reloads, if the file changed) the model. Slow: call off the main thread. */
    @Synchronized
    fun ensureLoaded(ctx: Context): Boolean {
        val f = modelFile(ctx)
        if (!f.exists()) return false
        val stamp = f.lastModified() xor f.length()
        if (ptr != 0L && stamp == loadedStamp) return true
        release()
        ptr = WhisperNative.nativeInit(f.absolutePath)
        loadedStamp = if (ptr != 0L) stamp else -1L
        return ptr != 0L
    }

    /**
     * [language] is the one actually used: for "auto", the one detected ("th" or "en").
     * [pThai]/[pEnglish] are the detector's probabilities (out of all languages), null if not checked.
     */
    data class Result(val text: String, val language: String, val pThai: Float?, val pEnglish: Float?)

    /** Transcribes 16 kHz mono float samples. Returns null on failure. */
    @Synchronized
    fun transcribe(ctx: Context, samples: FloatArray, language: String, prompt: String): Result? {
        if (!ensureLoaded(ctx)) return null
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val bytes = WhisperNative.nativeTranscribe(ptr, samples, language, prompt, threads) ?: return null
        val parts = String(bytes, Charsets.UTF_8).split('\t', limit = 4)
        if (parts.size < 4) return Result(parts.last().trim(), language, null, null)
        fun prob(s: String) = s.toFloatOrNull()?.takeIf { it >= 0f }
        return Result(parts[3].trim(), parts[0], prob(parts[1]), prob(parts[2]))
    }

    /** Draft text of the audio so far, while you are still talking. Null if aborted, failed or no model. */
    @Synchronized
    fun transcribeLive(ctx: Context, samples: FloatArray, language: String, prompt: String): String? {
        if (!ensureLoaded(ctx)) return null
        WhisperNative.nativeResetAbort()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val bytes = WhisperNative.nativeTranscribeLive(ptr, samples, language, prompt, threads) ?: return null
        return String(bytes, Charsets.UTF_8).trim()
    }

    /** Stops a running [transcribeLive] (call from any thread; deliberately not synchronized). */
    fun abortLive() { if (ptr != 0L) WhisperNative.nativeAbortLive() }

    /** Thai vs English probabilities for [samples], without transcribing. Null if the model isn't ready. */
    @Synchronized
    fun detectLanguage(ctx: Context, samples: FloatArray): Pair<Float, Float>? {
        if (!ensureLoaded(ctx)) return null
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val p = WhisperNative.nativeDetectLanguage(ptr, samples, threads) ?: return null
        return p[0] to p[1]
    }

    @Synchronized
    fun release() {
        if (ptr != 0L) WhisperNative.nativeFree(ptr)
        ptr = 0L
        loadedStamp = -1L
    }

    /** Copies a model picked with the system file picker into app storage. Call off the main thread. */
    fun importModel(ctx: Context, uri: Uri) {
        val dst = modelFile(ctx)
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "model.bin.tmp")
        ctx.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Cannot open selected file" }
            tmp.outputStream().use { input.copyTo(it, 1 shl 20) }
        }
        synchronized(this) {
            release()
            if (!tmp.renameTo(dst)) { tmp.copyTo(dst, overwrite = true); tmp.delete() }
        }
    }
}
