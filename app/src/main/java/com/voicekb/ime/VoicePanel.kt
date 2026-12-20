package com.voicekb.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.sqrt

/**
 * The big voice panel that replaces the keys while you dictate (and that the navigation-bar mic
 * opens): a live waveform, timer, what stage the keyboard is at, how much the audio sounds like
 * Thai vs English, and the result.
 */
class VoicePanel(
    context: Context,
    onMic: () -> Unit,
    onCancel: () -> Unit,
    onKeyboard: () -> Unit,
    onDetails: () -> Unit,
) : LinearLayout(context) {

    private val thai = Color.rgb(96, 165, 250)
    private val english = Color.rgb(251, 146, 60)
    private val dim = Color.rgb(150, 152, 160)
    private val text = Color.rgb(235, 235, 240)

    private val stage: TextView
    private val timer: TextView
    private val wave: WaveformView
    private val langTitle: TextView
    private val thaiBar: Bar
    private val englishBar: Bar
    private val langNote: TextView
    private val result: TextView
    private val micButton: TextView
    private val cancelButton: TextView

    init {
        orientation = VERTICAL
        setPadding(dp(14), dp(6), dp(14), dp(8))

        val head = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        stage = tv(17f, text, bold = true)
        timer = tv(15f, dim).apply { typeface = Typeface.MONOSPACE }
        head.addView(stage, LayoutParams(0, -2, 1f))
        head.addView(timer)
        addView(head)

        wave = WaveformView(context)
        addView(wave, LayoutParams(-1, dp(64)).apply { setMargins(0, dp(6), 0, dp(6)) })

        langTitle = tv(13f, dim, bold = true)
        addView(langTitle)
        thaiBar = Bar("Thai", thai)
        englishBar = Bar("English", english)
        addView(thaiBar.row); addView(englishBar.row)
        langNote = tv(12f, dim)
        addView(langNote)

        result = tv(15f, text).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(6), 0, 0) }
        addView(result, LayoutParams(-1, 0, 1f))

        val buttons = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        cancelButton = button("✕", Color.rgb(55, 56, 62)) { onCancel() }
        micButton = button("🎤", Color.rgb(40, 110, 220)) { onMic() }.apply { textSize = 24f }
        buttons.addView(button("⌨", Color.rgb(55, 56, 62)) { onKeyboard() }, LayoutParams(0, dp(52), 1f).m())
        buttons.addView(cancelButton, LayoutParams(0, dp(52), 1f).m())
        buttons.addView(micButton, LayoutParams(0, dp(52), 2f).m())
        buttons.addView(button("🧠", Color.rgb(55, 56, 62)) { onDetails() }, LayoutParams(0, dp(52), 1f).m())
        addView(buttons)
        idle("Tap 🎤 and speak")
    }

    // ---------------------------------------------------------------- states

    fun idle(message: String) {
        stage.text = message; timer.text = ""
        wave.clear()
        showLanguage(null, null, "")
        result.text = ""
        mic(recording = false, enabled = true)
    }

    fun listening(setting: String) {
        stage.text = "● Listening…"; timer.text = "0.0s"
        wave.clear()
        result.text = ""
        showLanguage(null, null, "Checking the language as you talk…")
        langTitle.text = "SOUNDS LIKE"
        settingNote = settingText(setting)
        mic(recording = true, enabled = true)
    }

    fun tick(level: Float, seconds: Float) { wave.push(level); timer.text = "%.1fs".format(seconds) }

    /** Live language estimate on the audio so far. */
    fun liveLanguage(pTh: Float, pEn: Float, seconds: Float) =
        showLanguage(pTh, pEn, "Based on the first %.1fs · %s".format(seconds, settingNote))

    /** Live draft of what you are saying, in grey until the final pass replaces it. */
    fun draft(t: String) { result.setTextColor(dim); result.text = t }

    fun working(message: String) {
        stage.text = message
        mic(recording = false, enabled = false)
    }

    /**
     * Final result. [pTh]/[pEn] null when the language was fixed in settings (not checked).
     * [fixes] are auto-fix rules that changed the text.
     */
    fun done(lang: String, pTh: Float?, pEn: Float?, heard: String, typed: String, fixes: List<String>, secs: Float,
             engine: String = "phone") {
        val name = if (lang == "en") "English" else "Thai"
        stage.text = "✓ Typed as $name"
        timer.text = "%s · %.1fs".format(if (engine == "server") "server" else "phone", secs)
        langTitle.text = "LANGUAGE USED"
        if (pTh != null && pEn != null) showLanguage(pTh, pEn, "$name scored higher, so it wrote in $name")
        else showLanguage(null, null, "$name: set in the app, not checked")
        result.setTextColor(text)
        result.text = buildString {
            append(typed.ifBlank { "(nothing recognised)" })
            if (fixes.isNotEmpty()) append("\nAuto-fixed: ").append(fixes.joinToString(", "))
            if (heard != typed && fixes.isEmpty()) append("\nModel heard: ").append(heard)
        }
        mic(recording = false, enabled = true)
    }

    fun error(message: String) {
        stage.text = message; timer.text = ""
        mic(recording = false, enabled = true)
    }

    // ---------------------------------------------------------------- pieces

    private var settingNote = ""

    private fun settingText(setting: String) = when (setting) {
        "th" -> "set to Always Thai"
        "en" -> "set to Always English"
        else -> "it will write in whichever wins"
    }

    private fun showLanguage(pTh: Float?, pEn: Float?, note: String) {
        val known = pTh != null && pEn != null
        langTitle.visibility = if (known || note.isNotEmpty()) VISIBLE else INVISIBLE
        thaiBar.set(pTh); englishBar.set(pEn)
        langNote.text = note
    }

    private fun mic(recording: Boolean, enabled: Boolean) {
        micButton.text = if (recording) "■  Stop" else if (enabled) "🎤" else "…"
        micButton.isEnabled = enabled
        micButton.background = round(if (recording) Color.rgb(200, 50, 50) else if (enabled) Color.rgb(40, 110, 220) else Color.rgb(80, 80, 90))
        cancelButton.visibility = if (recording) VISIBLE else INVISIBLE
    }

    private inner class Bar(name: String, private val color: Int) {
        private val fill = View(context).apply { background = round(color, 4) }
        private val track = LinearLayout(context).apply {
            orientation = HORIZONTAL; background = round(Color.rgb(55, 56, 62), 4)
        }
        private val gap = View(context)
        private val value = tv(13f, text).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(tv(13f, dim).apply { this.text = name }, LayoutParams(dp(64), -2))
            track.addView(fill, LayoutParams(0, -1, 0f)); track.addView(gap, LayoutParams(0, -1, 1f))
            addView(track, LayoutParams(0, dp(10), 1f))
            addView(value, LayoutParams(dp(52), -2))
            setPadding(0, dp(2), 0, dp(2))
        }

        fun set(p: Float?) {
            val v = (p ?: 0f).coerceIn(0f, 1f)
            (fill.layoutParams as LayoutParams).weight = v
            (gap.layoutParams as LayoutParams).weight = 1f - v
            track.requestLayout()
            value.text = if (p == null) "–" else "%d%%".format(Math.round(v * 100))
        }
    }

    private fun tv(size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun button(label: String, color: Int, onClick: () -> Unit) = TextView(context).apply {
        text = label; gravity = Gravity.CENTER; textSize = 18f; setTextColor(Color.WHITE)
        background = round(color); setOnClickListener { onClick() }
    }

    private fun round(color: Int, radius: Int = 8) =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun LayoutParams.m() = apply { setMargins(dp(3), dp(4), dp(3), 0) }

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}

/** Scrolling bars of recent loudness, newest on the right. */
class WaveformView(context: Context) : View(context) {
    private val levels = FloatArray(90)
    private var count = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(96, 165, 250); strokeCap = Paint.Cap.ROUND }
    private val quiet = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(70, 72, 80); strokeCap = Paint.Cap.ROUND }

    fun push(level: Float) {
        System.arraycopy(levels, 1, levels, 0, levels.size - 1)
        levels[levels.size - 1] = level
        count++
        invalidate()
    }

    fun clear() { levels.fill(0f); count = 0; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val n = levels.size
        val step = width / n.toFloat()
        val mid = height / 2f
        paint.strokeWidth = step * 0.6f
        quiet.strokeWidth = step * 0.6f
        for (i in 0 until n) {
            // sqrt so normal speech fills the height instead of only shouting
            val h = (sqrt(levels[i].coerceIn(0f, 1f)) * mid).coerceAtLeast(step * 0.3f)
            val x = i * step + step / 2
            canvas.drawLine(x, mid - h, x, mid + h, if (levels[i] > 0.02f) paint else quiet)
        }
    }
}
