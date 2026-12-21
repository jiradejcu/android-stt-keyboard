package com.voicekb.data

/**
 * Whisper's "initial prompt": the model continues in the style of the prompt, so it steers the
 * spelling of names and jargon. Only your My words list: recent dictations made a poor prompt
 * (the model's own mistakes, repeats, text cut mid-word fed back to it).
 */
object PromptBuilder {
    fun build(prefs: Prefs, maxChars: Int = 180): String =
        prefs.vocabulary.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(", ").take(maxChars)
}
