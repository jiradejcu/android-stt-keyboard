package com.voicekb.ime

/**
 * Key rows. Each string is split into single characters (Thai marks are single code points).
 * Thai = standard Kedmanee. Edit these freely to match how you type.
 */
object Layouts {
    val englishLower = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
    val englishUpper = listOf("!@#$%^&*()", "QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")

    val thaiLower = listOf(
        "ๅ/-ภถุึคตจขช",
        "ๆไำพะัีรนยบลฃ",
        "ฟหกดเ้่าสวง",
        "ผปแอิืทมใฝ",
    )
    val thaiUpper = listOf(
        "+๑๒๓๔ู฿๕๖๗๘๙",
        "๐\"ฎฑธํ๊ณฯญฐ,ฅ",
        "ฤฆฏโฌ็๋ษศซ.",
        "()ฉฮฺ์?ฒฬฦ",
    )

    fun rows(thai: Boolean, shifted: Boolean) = when {
        thai && shifted -> thaiUpper
        thai -> thaiLower
        shifted -> englishUpper
        else -> englishLower
    }

    /** Thai vowels/tone marks are drawn on a dotted circle so they are visible on a key. */
    fun label(c: String): String {
        val cp = c.codePointAt(0)
        return if (Character.getType(cp) == Character.NON_SPACING_MARK.toInt()) "◌$c" else c
    }
}
