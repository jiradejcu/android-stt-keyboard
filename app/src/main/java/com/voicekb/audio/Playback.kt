package com.voicekb.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Plays a recorded clip (16-bit mono WAV) through the media speaker.
 * Mic recordings are quiet, so the sound is raised until its loudest point is near full volume.
 *
 * Car and Bluetooth speakers: playback asks for audio focus, so the car switches to the phone's
 * media and pauses its radio, and starts with a moment of silence, because a Bluetooth link only
 * wakes once sound arrives and would swallow a clip that's just a few seconds long.
 */
class Playback(private val context: Context) {
    private var track: AudioTrack? = null
    private val am = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attrs)
        .setOnAudioFocusChangeListener { if (it == AudioManager.AUDIOFOCUS_LOSS) stop() }
        .build()

    /** Starts [file]; returns a problem to show, or null when it is playing. */
    fun play(file: File): String? {
        stop()
        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) return "🔇 Media volume is 0"
        val (rate, pcm) = read(file) ?: return "⚠️ Can't read audio"
        if (pcm.isEmpty()) return "⚠️ Empty clip"
        val peak = pcm.maxOf { abs(it.toInt()) }.coerceAtLeast(1)
        val gain = (29000f / peak).coerceIn(1f, 8f)
        val lead = if (wireless()) rate * 3 / 2 else rate / 10  // samples of silence first
        val out = ShortArray(lead + pcm.size)
        for (i in pcm.indices) out[lead + i] = (pcm[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        if (am.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return "⚠️ Audio busy"
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(out.size * 2)
            .build()
        t.write(out, 0, out.size)
        t.notificationMarkerPosition = out.size
        t.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack) { if (track === this@Playback.track) stop() }
            override fun onPeriodicNotification(track: AudioTrack) {}
        })
        t.play()
        track = t
        return null
    }

    fun stop() {
        track?.runCatching { stop() }
        track?.release()
        if (track != null) am.abandonAudioFocusRequest(focus)
        track = null
    }

    /** Media goes to a Bluetooth or car speaker right now. */
    private fun wireless() = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
        it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            it.type in BLE  // LE Audio (Android 12+)
    }

    private companion object {
        val BLE = setOf(26, 27, 30)  // AudioDeviceInfo.TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_BLE_BROADCAST
    }

    /** Sample rate and samples of a 16-bit mono WAV, or null. */
    private fun read(file: File): Pair<Int, ShortArray>? = runCatching {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        if (b.limit() < 12 || String(b.array(), 0, 4) != "RIFF") return null
        var rate = AudioCapture.SAMPLE_RATE
        var pos = 12
        while (pos + 8 <= b.limit()) {
            val id = String(b.array(), pos, 4)
            val len = b.getInt(pos + 4)
            if (id == "fmt ") rate = b.getInt(pos + 12)
            if (id == "data") {
                val n = minOf(len, b.limit() - pos - 8) / 2
                val out = ShortArray(n)
                b.position(pos + 8); b.asShortBuffer().get(out)
                return rate to out
            }
            pos += 8 + len + (len and 1)
        }
        null
    }.getOrNull()
}
