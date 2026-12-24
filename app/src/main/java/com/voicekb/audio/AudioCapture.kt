package com.voicekb.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.abs
import kotlin.math.max

/** Records 16 kHz mono PCM16 audio (the format whisper expects) on a background thread. */
class AudioCapture(private val maxSeconds: Int = 60) {
    companion object { const val SAMPLE_RATE = 16_000 }

    @Volatile private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private val buffer = ShortArrayBuilder()

    /** Current loudness 0..1, for a simple level meter. */
    @Volatile var level: Float = 0f
        private set

    val isRecording get() = running

    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO
    fun start(): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, SAMPLE_RATE)
            )
        } catch (e: Exception) { return false }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }
        buffer.clear()
        try { rec.startRecording() } catch (e: Exception) { rec.release(); return false }
        // Another app (or the keyboard you just left) can still hold the mic: then it doesn't start.
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { rec.release(); return false }
        record = rec
        running = true
        thread = Thread({
            val chunk = ShortArray(1600) // 100 ms
            val limit = SAMPLE_RATE * maxSeconds
            while (running) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n > 0) {
                    buffer.append(chunk, n)
                    var peak = 0
                    for (i in 0 until n) peak = max(peak, abs(chunk[i].toInt()))
                    level = peak / 32768f
                    if (buffer.size >= limit) running = false
                }
            }
        }, "voicekb-audio").also { it.start() }
        return true
    }

    /** Everything captured so far, while still recording. */
    fun snapshot(): ShortArray = buffer.toArray()

    /** Stops recording and returns everything captured. */
    fun stop(): ShortArray {
        running = false
        thread?.join(1000)
        thread = null
        record?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        record = null
        level = 0f
        return buffer.toArray()
    }
}

class ShortArrayBuilder {
    private var data = ShortArray(16_000 * 10)
    var size = 0
        private set

    @Synchronized fun append(src: ShortArray, n: Int) {
        if (size + n > data.size) data = data.copyOf(max(data.size * 2, size + n))
        System.arraycopy(src, 0, data, size, n)
        size += n
    }
    @Synchronized fun clear() { size = 0 }
    @Synchronized fun toArray(): ShortArray = data.copyOf(size)
}

object AudioUtil {
    fun toFloat(pcm: ShortArray): FloatArray = FloatArray(pcm.size) { pcm[it] / 32768f }

    fun seconds(pcm: ShortArray) = pcm.size / AudioCapture.SAMPLE_RATE.toFloat()

    /**
     * Cuts leading/trailing silence (simple energy gate on 30 ms frames), keeping a little padding.
     * Silence makes whisper hallucinate ("ขอบคุณที่รับชม", "Thank you for watching"), so this matters.
     */
    fun trimSilence(pcm: ShortArray, threshold: Int = 500): ShortArray {
        val frame = 480
        val frames = pcm.size / frame
        fun loud(f: Int): Boolean {
            var sum = 0L
            for (i in f * frame until (f + 1) * frame) sum += abs(pcm[i].toInt())
            return sum / frame > threshold
        }
        var first = (0 until frames).firstOrNull { loud(it) } ?: return ShortArray(0)
        var last = (frames - 1 downTo 0).first { loud(it) }
        val pad = 10 // 300 ms
        first = max(0, first - pad)
        last = minOf(frames - 1, last + pad)
        return pcm.copyOfRange(first * frame, (last + 1) * frame)
    }
}
