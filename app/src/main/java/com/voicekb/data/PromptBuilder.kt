package com.voicekb.data

/**
 * Whisper's "initial prompt" makes the model continue in the style of the prompt: your spelling of
 * names, whether you write English words in English letters, punctuation habits, etc.
 * We feed it your vocabulary list plus the last few things you wrote.
 */
object PromptBuilder {
    fun build(prefs: Prefs, corpus: TypingCorpus, maxChars: Int = 180): String {
        val vocab = prefs.vocabulary.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(", ")
        val vocabPart = vocab.take(maxChars / 2)
        val recent = if (prefs.learnTyping) corpus.recent(maxChars - vocabPart.length) else ""
        return listOf(vocabPart, recent).filter { it.isNotBlank() }.joinToString(". ").take(maxChars)
    }
}
