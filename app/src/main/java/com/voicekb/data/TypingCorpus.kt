package com.voicekb.data

import android.content.Context
import java.io.File

/**
 * Text you produced with this keyboard (typed and dictated), one chunk per line.
 * Used for: recognition prompts (your style/vocabulary), studio sentences to read aloud,
 * and exported as text data for training.
 */
class TypingCorpus(ctx: Context) {
    val file = File(ctx.applicationContext.filesDir, "training/corpus.txt")

    fun append(text: String) {
        val t = text.replace(Regex("\\s+"), " ").trim()
        if (t.length < 2) return
        file.parentFile?.mkdirs()
        file.appendText(t + "\n")
    }

    fun lines(): List<String> = if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()

    /** The last [maxChars] characters you wrote: the best hint of how you write right now. */
    fun recent(maxChars: Int): String {
        if (!file.exists()) return ""
        val len = file.length()
        val start = (len - maxChars * 4).coerceAtLeast(0) // UTF-8: Thai is 3 bytes/char
        val tail = file.inputStream().use { it.skip(start); it.readBytes() }.toString(Charsets.UTF_8)
        return tail.replace('\n', ' ').takeLast(maxChars).trim()
    }

    fun clear() { file.delete() }
}
