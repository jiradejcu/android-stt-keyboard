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

    /** Transcribes 16 kHz mono float samples. Returns null on failure. */
    @Synchronized
    fun transcribe(ctx: Context, samples: FloatArray, language: String, prompt: String): String? {
        if (!ensureLoaded(ctx)) return null
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val bytes = WhisperNative.nativeTranscribe(ptr, samples, language, prompt, threads) ?: return null
        return String(bytes, Charsets.UTF_8).trim()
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
