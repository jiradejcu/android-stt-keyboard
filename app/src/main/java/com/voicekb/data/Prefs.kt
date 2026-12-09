package com.voicekb.data

import android.content.Context

/** All user settings, shared by the keyboard and the settings screen. */
class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("voicekb", Context.MODE_PRIVATE)

    /** whisper language code: "th", "en" or "auto". For Thai+English speech "th" usually works best. */
    var language: String
        get() = sp.getString("language", "th")!!
        set(v) = sp.edit().putString("language", v).apply()

    /** Save each dictation clip + final (possibly corrected) text as training data. */
    var saveVoiceClips: Boolean
        get() = sp.getBoolean("saveVoice", true)
        set(v) = sp.edit().putBoolean("saveVoice", v).apply()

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

    var thaiLayout: Boolean
        get() = sp.getBoolean("thaiLayout", true)
        set(v) = sp.edit().putBoolean("thaiLayout", v).apply()
}
