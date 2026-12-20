package com.voicekb.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Learns "the model wrote X, I always change it to Y" from your edits and applies it instantly,
 * long before you retrain the model. A rule is used after it was seen [minCount] times.
 */
class CorrectionLearner(ctx: Context, private val minCount: Int = 2) {
    private val file = File(ctx.applicationContext.filesDir, "training/corrections.json")
    private val rules: MutableMap<String, MutableMap<String, Int>> = load()

    private fun load(): MutableMap<String, MutableMap<String, Int>> {
        val out = mutableMapOf<String, MutableMap<String, Int>>()
        if (!file.exists()) return out
        runCatching {
            val o = JSONObject(file.readText())
            for (wrong in o.keys()) {
                val inner = o.getJSONObject(wrong)
                out[wrong] = inner.keys().asSequence().associateWith { inner.getInt(it) }.toMutableMap()
            }
        }
        return out
    }

    private fun save() {
        val o = JSONObject()
        rules.forEach { (w, m) -> o.put(w, JSONObject(m as Map<*, *>)) }
        file.parentFile?.mkdirs()
        file.writeText(o.toString())
    }

    data class Rule(val wrong: String, val right: String, val count: Int)

    /**
     * Records the change between what was recognised and what you kept.
     * Returns the rule it counted (with its new count), or null if the edit didn't make one.
     */
    @Synchronized
    fun learn(hypothesis: String, corrected: String): Rule? {
        val (wrong, right) = diff(hypothesis, corrected) ?: return null
        val m = rules.getOrPut(wrong) { mutableMapOf() }
        m[right] = (m[right] ?: 0) + 1
        save()
        return Rule(wrong, right, m[right]!!)
    }

    @Synchronized
    fun apply(text: String): String = applyExplained(text).first

    /** Like [apply], but also returns the rules that changed the text, in the order they ran. */
    @Synchronized
    fun applyExplained(text: String): Pair<String, List<Rule>> {
        var out = text
        val used = mutableListOf<Rule>()
        // Longest rules first so "Claude Code" wins over "Claude".
        for ((wrong, m) in rules.entries.sortedByDescending { it.key.length }) {
            val best = m.maxByOrNull { it.value } ?: continue
            if (best.value >= minCount && out.contains(wrong)) {
                out = out.replace(wrong, best.key)
                used += Rule(wrong, best.key, best.value)
            }
        }
        return out to used
    }

    /** Every rule's most common fix, active ones (seen [minCount]+ times) first. */
    @Synchronized
    fun rules(): List<Pair<Rule, Boolean>> = rules.entries
        .mapNotNull { (w, m) -> m.maxByOrNull { it.value }?.let { Rule(w, it.key, it.value) } }
        .map { it to (it.count >= minCount) }
        .sortedWith(compareBy({ !it.second }, { -it.first.count }, { it.first.wrong }))

    val activeAfter: Int get() = minCount

    @Synchronized
    fun ruleCount(): Int = rules.values.count { m -> (m.maxOfOrNull { it.value } ?: 0) >= minCount }

    @Synchronized
    fun describe(): String = rules.entries
        .mapNotNull { (w, m) -> m.maxByOrNull { it.value }?.let { "$w → ${it.key}  (×${it.value})" } }
        .sorted().joinToString("\n")

    @Synchronized
    fun clear() { rules.clear(); file.delete() }

    companion object {
        /**
         * Smallest changed span, widened to whole words where the text has spaces.
         * Returns null for edits that are too big/small to be a reliable rule.
         */
        fun diff(a: String, b: String): Pair<String, String>? {
            if (a == b) return null
            var p = 0
            while (p < a.length && p < b.length && a[p] == b[p]) p++
            var s = 0
            while (s < a.length - p && s < b.length - p && a[a.length - 1 - s] == b[b.length - 1 - s]) s++
            var aStart = p; var bStart = p
            var aEnd = a.length - s; var bEnd = b.length - s
            // Pure insertions ("ไปกินข้าว" -> "ไปกินข้าวกัน") are new words, not a fix of a misheard one.
            if (a.substring(aStart, aEnd).isBlank()) return null
            // Widen to whole words, but only through Latin letters/digits: Thai has no spaces
            // between words, so widening there would swallow the whole sentence.
            fun latin(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '\''
            while (aStart > 0 && bStart > 0 && latin(a[aStart - 1]) && a[aStart - 1] == b[bStart - 1]) { aStart--; bStart-- }
            while (aEnd < a.length && bEnd < b.length && latin(a[aEnd]) && a[aEnd] == b[bEnd]) { aEnd++; bEnd++ }
            val wrong = a.substring(aStart, aEnd).trim()
            val right = b.substring(bStart, bEnd).trim()
            if (wrong.length < 3 || wrong.length > 40 || right.isEmpty() || right.length > 60) return null
            return wrong to right
        }
    }
}
