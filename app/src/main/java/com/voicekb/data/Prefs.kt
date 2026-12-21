package com.voicekb.data

import android.content.Context

/** All user settings, shared by the keyboard and the settings screen. */
class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("voicekb", Context.MODE_PRIVATE)

    /**
     * "auto" (each recording is checked: Thai or English, nothing else), "th" (Thai, English words
     * mixed in still come out in English letters) or "en".
     */
    var language: String
        get() = sp.getString("language", "auto")!!
        set(v) = sp.edit().putString("language", v).apply()

    /** Save each dictation clip + final (possibly corrected) text as training data. */
    var saveVoiceClips: Boolean
        get() = sp.getBoolean("saveVoice", true)
        set(v) = sp.edit().putBoolean("saveVoice", v).apply()

    /**
     * Once: delete the old recent-text file (dictations fed back as the prompt, no longer used).
     */
    fun clearOldCorpusOnce(corpus: TypingCorpus) {
        if (sp.getBoolean("corpusCleared1", false)) return
        corpus.clear()
        sp.edit().putBoolean("corpusCleared1", true).apply()
    }

    /** Keep what you type with this keyboard as your personal text corpus. Never in password fields. */
    var learnTyping: Boolean
        get() = sp.getBoolean("learnTyping", true)
        set(v) = sp.edit().putBoolean("learnTyping", v).apply()

    /** Auto-apply replacements learned from your corrections. */
    var autoCorrect: Boolean
        get() = sp.getBoolean("autoCorrect", true)
        set(v) = sp.edit().putBoolean("autoCorrect", v).apply()

    /** Comma/line separated names and words you use (people, places, jargon). Biases recognition. */
    var vocabulary: String
        get() = sp.getString("vocabulary", "")!!
        set(v) = sp.edit().putString("vocabulary", v).apply()

    /**
     * Mumhy STT server (Whisper on a GPU, server/stt_server.py), e.g. https://stt.example.com.
     * Used for live drafts and the final text when reachable; otherwise the on-device model.
     */
    var serverUrl: String
        get() = sp.getString("serverUrl", "")!!
        set(v) = sp.edit().putString("serverUrl", v.trim().trimEnd('/')).apply()

    var serverToken: String
        get() = sp.getString("serverToken", "")!!
        set(v) = sp.edit().putString("serverToken", v.trim()).apply()

    var useServer: Boolean
        get() = sp.getBoolean("useServer", true)
        set(v) = sp.edit().putBoolean("useServer", v).apply()

    /** Server set up and switched on (it may still be unreachable right now). */
    val serverOn: Boolean get() = useServer && serverUrl.isNotBlank() && serverToken.isNotBlank()

    var thaiLayout: Boolean
        get() = sp.getBoolean("thaiLayout", true)
        set(v) = sp.edit().putBoolean("thaiLayout", v).apply()
}
