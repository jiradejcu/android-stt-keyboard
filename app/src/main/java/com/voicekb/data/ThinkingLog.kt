package com.voicekb.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The keyboard's reasoning for your last few dictations, for the "What the keyboard is thinking"
 * screen: language scores, the prompt it was given, what the model heard, which auto-fixes ran, and
 * what you did with the text afterwards. Keeps only the last [MAX] entries, is never exported, and
 * nothing is logged in private fields.
 *
 * Fields: id, time, audioSec, tookSec, setting, lang, pTh, pEn (absent = not checked), prompt,
 * heard, fixes [[wrong, right]], typed, outcome ("waiting" | "kept" | "corrected" | "deleted" |
 * "unclear" | "left" | "empty"), final, learned [wrong, right, count], clipId (the saved
 * recording), fixedIn ("app" when corrected with ✏️ Correct).
 */
class ThinkingLog(ctx: Context) {
    private val file = File(ctx.applicationContext.filesDir, "thinking.json")

    fun add(entry: JSONObject): String = synchronized(LOCK) {
        val id = UUID.randomUUID().toString().take(8)
        val list = read()
        list += entry.put("id", id).put("time", System.currentTimeMillis())
        write(list.takeLast(MAX))
        id
    }

    fun update(id: String, change: (JSONObject) -> Unit) = synchronized(LOCK) {
        val list = read()
        list.firstOrNull { it.optString("id") == id }?.let { change(it); write(list) }
    }

    /** Newest first. */
    fun all(): List<JSONObject> = synchronized(LOCK) { read().asReversed() }

    fun clear() = synchronized(LOCK) { file.delete(); Unit }

    private fun read(): MutableList<JSONObject> {
        if (!file.exists()) return mutableListOf()
        return runCatching {
            val a = JSONArray(file.readText())
            MutableList(a.length()) { a.getJSONObject(it) }
        }.getOrElse { mutableListOf() }
    }

    private fun write(list: List<JSONObject>) {
        val tmp = File(file.parentFile, "thinking.json.tmp")
        tmp.writeText(JSONArray(list).toString())
        if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
    }

    companion object {
        const val MAX = 30
        private val LOCK = Any()
    }
}
