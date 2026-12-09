package com.voicekb.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Writes 16 kHz mono 16-bit WAV files (readable by every training tool). */
object Wav {
    fun write(file: File, pcm: ShortArray, sampleRate: Int = AudioCapture.SAMPLE_RATE) {
        val dataLen = pcm.size * 2
        val bb = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(36 + dataLen); bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray()); bb.putInt(16); bb.putShort(1); bb.putShort(1)
        bb.putInt(sampleRate); bb.putInt(sampleRate * 2); bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray()); bb.putInt(dataLen)
        for (s in pcm) bb.putShort(s)
        file.parentFile?.mkdirs()
        file.writeBytes(bb.array())
    }
}
