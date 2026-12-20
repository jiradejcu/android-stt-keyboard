package com.voicekb.data

import android.content.Context
import com.voicekb.audio.AudioUtil
import com.voicekb.audio.Wav
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Your personal speech dataset: files/training/clips/<id>.wav + <id>.json.
 *
 * source:
 *  - "studio"    : you read a known sentence aloud           -> clean, trusted label
 *  - "corrected" : dictation you fixed afterwards             -> very valuable (shows the model's mistakes)
 *  - "accepted"  : dictation you sent without changes         -> probably right, lower weight
 */
class TrainingStore(ctx: Context) {
    val root = File(ctx.applicationContext.filesDir, "training")
    private val clips = File(root, "clips")

    fun addClip(pcm: ShortArray, text: String, source: String, hypothesis: String? = null): String {
        val id = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "-" +
            UUID.randomUUID().toString().take(6)
        Wav.write(File(clips, "$id.wav"), pcm)
        val meta = JSONObject()
            .put("id", id)
            .put("audio", "clips/$id.wav")
            .put("text", text)
            .put("source", source)
            .put("hypothesis", hypothesis ?: JSONObject.NULL)
            .put("duration", AudioUtil.seconds(pcm).toDouble())
            .put("created", System.currentTimeMillis())
        File(clips, "$id.json").writeText(meta.toString())
        return id
    }

    /** Called when you edit a dictation after it was typed: the edited text becomes the label. */
    fun relabel(id: String, text: String, source: String) {
        val f = File(clips, "$id.json")
        if (!f.exists()) return
        val meta = JSONObject(f.readText())
        meta.put("text", text).put("source", source)
        f.writeText(meta.toString())
    }

    /** The recording of a clip, if it is still kept. */
    fun audio(id: String): File? = File(clips, "$id.wav").takeIf { it.exists() }

    fun delete(id: String) {
        File(clips, "$id.wav").delete(); File(clips, "$id.json").delete()
    }

    fun all(): List<JSONObject> =
        (clips.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
            .sortedBy { it.name }
            .mapNotNull { runCatching { JSONObject(it.readText()) }.getOrNull() }

    data class Stats(val clips: Int, val minutes: Double, val bySource: Map<String, Int>)

    fun stats(): Stats {
        val items = all()
        return Stats(
            items.size,
            items.sumOf { it.optDouble("duration", 0.0) } / 60.0,
            items.groupingBy { it.optString("source") }.eachCount()
        )
    }

    /** Writes manifest.jsonl (one clip per line) — the file the training scripts read. */
    fun writeManifest(): File {
        root.mkdirs()
        val f = File(root, "manifest.jsonl")
        f.bufferedWriter().use { w -> all().forEach { w.write(it.toString()); w.write("\n") } }
        return f
    }

    fun clear() { clips.deleteRecursively() }
}
