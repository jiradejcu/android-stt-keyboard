package com.voicekb.ui

import android.app.Activity
import android.app.AlertDialog
import android.media.MediaPlayer
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.format.DateUtils
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.voicekb.data.CorrectionLearner
import com.voicekb.data.Prefs
import com.voicekb.data.PromptBuilder
import com.voicekb.data.ThinkingLog
import com.voicekb.data.TrainingStore
import com.voicekb.data.TypingCorpus
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * "What the keyboard is thinking": for each recent dictation, the language scores, the prompt the
 * model was given, what it heard, which auto-fixes ran, and what you did with the text afterwards.
 * Opened from the main screen, or by tapping the status line on the keyboard.
 */
class ThinkingActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var body: LinearLayout
    private var player: MediaPlayer? = null

    private val thaiColor = Color.rgb(37, 99, 235)
    private val englishColor = Color.rgb(234, 88, 12)
    private val otherColor = Color.rgb(209, 213, 219)
    private val muted = Color.rgb(107, 114, 128)
    private val removed = Color.rgb(254, 202, 202)
    private val added = Color.rgb(187, 247, 208)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "What the keyboard is thinking"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        setContentView(ScrollView(this).apply { addView(col) })
        col.label(
            "Your last ${ThinkingLog.MAX} dictations, newest first. This stays on the phone, is not " +
                "exported, and nothing is logged in password fields.", 13f
        ).setTextColor(muted)
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.button("Refresh") { load() }
        buttons.button("Clear this log") { io.execute { ThinkingLog(this).clear(); runOnUiThread { load() } } }
        col.addView(buttons)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(body)
    }

    override fun onResume() { super.onResume(); load() }

    override fun onPause() { stopPlaying(); super.onPause() }

    override fun onDestroy() { io.shutdown(); super.onDestroy() }

    private fun load() {
        io.execute {
            val prefs = Prefs(this)
            val prompt = PromptBuilder.build(prefs, TypingCorpus(this))
            val entries = ThinkingLog(this).all()
            val learner = CorrectionLearner(this)
            val rules = learner.rules()
            runOnUiThread { render(prefs, prompt, entries, rules, learner.activeAfter) }
        }
    }

    private fun render(
        prefs: Prefs, prompt: String, entries: List<JSONObject>,
        rules: List<Pair<CorrectionLearner.Rule, Boolean>>, activeAfter: Int,
    ) {
        body.removeAllViews()

        // ---- Right now
        body.heading("Right now")
        body.card {
            field("Language", when (prefs.language) {
                "th" -> "Always Thai (no check)"
                "en" -> "Always English (no check)"
                else -> "Checks each recording: Thai or English"
            })
            field(
                "Prompt for the next dictation",
                prompt.ifEmpty { "(empty — add My words, or type a little with the keyboard)" },
            )
            note("Your words list + the last things you wrote. The model carries on in this style, so it " +
                "steers spelling, names, and English vs Thai letters.")
            field("Auto-fix", if (prefs.autoCorrect) "On · ${rules.count { it.second }} active rules" else "Off")
        }

        // ---- Dictations
        body.heading("Recent dictations")
        if (entries.isEmpty()) {
            body.label("Nothing yet. Dictate something with 🎤, then come back here.").setTextColor(muted)
        }
        entries.forEach { body.dictation(it, activeAfter) }

        // ---- Rules
        body.heading("Auto-fix rules")
        if (rules.isEmpty()) {
            body.label("None yet. Fix the same mistake $activeAfter times and it becomes a rule.").setTextColor(muted)
        } else body.card {
            rules.forEach { (r, active) ->
                label("${r.wrong}  →  ${r.right}", 15f).apply { if (!active) setTextColor(muted) }
                note(if (active) "Active · seen ${r.count}×" else "Learning · seen ${r.count}×, used from $activeAfter×")
            }
        }
    }

    private fun LinearLayout.dictation(e: JSONObject, activeAfter: Int) = card {
        val ago = DateUtils.getRelativeTimeSpanString(e.optLong("time"), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        note("$ago · %.1f s of speech · took %.1f s".format(e.optDouble("audioSec"), e.optDouble("tookSec")))
        e.optString("engine").takeIf { it.isNotEmpty() }?.let {
            field("Transcribed on", if (it == "server") "Server (Whisper on the GPU)" else it.replaceFirstChar { c -> c.uppercase() })
        }

        // Language
        val lang = if (e.optString("lang") == "en") "English" else "Thai"
        if (e.has("pTh") && e.has("pEn")) {
            val th = e.optDouble("pTh").toFloat(); val en = e.optDouble("pEn").toFloat()
            field("Language", if (lang == "Thai") "Thai — scored higher than English" else "English — scored higher than Thai")
            addView(languageBar(th, en))
            note("Thai %d%% · English %d%% · other languages %d%%".format(
                pct(th), pct(en), pct((1f - th - en).coerceAtLeast(0f))))
            e.optString("langFrom").takeIf { it.isNotEmpty() }?.let { note("Decided by the $it, while you talked") }
        } else {
            field("Language", "$lang — set in the app, not checked")
        }

        field("Prompt it was given", e.optString("prompt").ifEmpty { "(none)" })

        // What it heard, and what it typed
        val heard = e.optString("heard")
        val typed = e.optString("typed")
        field("Model heard", heard.ifEmpty { "(nothing)" })
        val fixes = e.optJSONArray("fixes")
        if (fixes != null && fixes.length() > 0) {
            val list = (0 until fixes.length()).map { fixes.getJSONArray(it) }
                .joinToString("\n") { "${it.getString(0)} → ${it.getString(1)}" }
            field("Auto-fixed", list)
            field("Typed", changed(heard, typed, added))
        }

        // What you did
        when (e.optString("outcome")) {
            "waiting" -> note("⏳ Waiting to see if you change it. It checks when you press 🎤 or ⏎, " +
                "or leave the field.")
            "kept" -> field("You", "✓ Kept it as typed")
            "left" -> note("You left the field before it could check for changes. If it was wrong, " +
                "tap ✏️ Correct.")
            "deleted" -> field("You", "✗ Deleted it, so the recording was thrown away")
            "empty" -> field("You", "Nothing was recognised")
            "unclear" -> {
                field("You changed it to", e.optString("final"))
                note("Too much changed to tell which part was the dictation, so nothing was learned.")
            }
            "corrected" -> {
                val final = e.optString("final")
                field("You changed it to", changed(typed.trim(), final, added))
                field("It typed", changed(final, typed.trim(), removed))
                val l = e.optJSONArray("learned")
                if (l != null && l.length() == 3) {
                    val n = l.getInt(2)
                    field("Learned", "${l.getString(0)} → ${l.getString(1)}")
                    note(if (n >= activeAfter) "Seen $n× · auto-fixed from now on"
                         else "Seen $n× · auto-fixed after $activeAfter×")
                } else note("Saved as a corrected example for training. The edit was too small or " +
                    "too big to make an auto-fix rule.")
                if (e.optString("fixedIn") == "app") note("Corrected here with ✏️ Correct.")
            }
        }

        // Correct it / hear it
        val canFix = heard.isNotEmpty() && e.optString("outcome") !in setOf("deleted", "empty")
        val clipId = e.optString("clipId").takeIf { it.isNotEmpty() }
        val audio = clipId?.let { TrainingStore(context).audio(it) }
        if (canFix || audio != null) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            if (canFix) row.button("✏️ Correct") { correct(e, audio != null) }
            if (audio != null) row.button("▶ Play") { play(audio) }
            addView(row)
        }
        if (canFix && clipId != null && audio == null) note("The recording wasn't kept (Keep voice " +
            "recordings is off, or it was deleted), so a correction only teaches auto-fix.")
    }

    /**
     * ✏️ Correct: type what you really said. The recording is saved with that text for training
     * (labelled "corrected"), and the change teaches an auto-fix rule, like fixing it in place.
     */
    private fun correct(e: JSONObject, hasAudio: Boolean) {
        val typed = e.optString("typed").trim()
        val current = e.optString("final").ifEmpty { typed }
        val edit = EditText(this).apply {
            setText(current); setSelection(current.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(TextView(context).apply {
                text = "What did you actually say? It typed:\n$typed\n\nIf it was right, just tap Save as " +
                    "correct: the clip is then checked and can be sent for training."
                textSize = 13f; setTextColor(muted)
            })
            addView(edit)
        }
        val d = AlertDialog.Builder(this)
            .setTitle("✏️ Correct this dictation")
            .setView(box)
            .setPositiveButton("Save as correct") { _, _ -> saveCorrection(e, edit.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
        if (hasAudio) d.setNeutralButton("Bad recording") { _, _ -> discard(e) }
        d.show()
    }

    private fun saveCorrection(e: JSONObject, text: String) {
        if (text.isEmpty()) return toast("Empty — nothing saved. Use “Bad recording” to throw it away.")
        val id = e.optString("id")
        val typed = e.optString("typed").trim()
        io.execute {
            e.optString("clipId").takeIf { it.isNotEmpty() }?.let { TrainingStore(this).relabel(it, text, "corrected") }
            // Teach auto-fix once per dictation: a second correction of the same one only relabels.
            val learned = if (e.has("learned") || text == typed) null else CorrectionLearner(this).learn(typed, text)
            ThinkingLog(this).update(id) { x ->
                x.put("outcome", if (text == typed) "kept" else "corrected")
                x.put("final", text).put("fixedIn", "app")
                learned?.let { x.put("learned", org.json.JSONArray(listOf(it.wrong, it.right, it.count))) }
            }
            runOnUiThread { toast(if (text == typed) "Saved: it was right" else "Saved — it learns from this"); load() }
        }
    }

    private fun discard(e: JSONObject) {
        io.execute {
            e.optString("clipId").takeIf { it.isNotEmpty() }?.let { TrainingStore(this).delete(it) }
            ThinkingLog(this).update(e.optString("id")) { it.put("outcome", "deleted") }
            runOnUiThread { toast("Recording thrown away: it won't be used for training"); load() }
        }
    }

    private fun play(f: java.io.File) {
        stopPlaying()
        player = runCatching {
            MediaPlayer().apply {
                setDataSource(f.path); prepare(); start()
                setOnCompletionListener { stopPlaying() }
            }
        }.getOrElse { toast("Can't play it: ${it.message}"); null }
    }

    private fun stopPlaying() { player?.release(); player = null }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- pieces

    private fun pct(p: Float) = Math.round(p * 100)

    /** Thai | English | other, widths proportional to the detector's probabilities. */
    private fun languageBar(th: Float, en: Float): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = GradientDrawable().apply { cornerRadius = dp(4).toFloat() }
        clipToOutline = true
        val other = (1f - th - en).coerceAtLeast(0f)
        listOf(th to thaiColor, en to englishColor, other to otherColor).forEach { (p, c) ->
            if (p > 0.005f) addView(View(context).apply { setBackgroundColor(c) },
                LinearLayout.LayoutParams(0, dp(10), p))
        }
        layoutParams = LinearLayout.LayoutParams(-1, dp(10)).apply { setMargins(0, dp(4), 0, dp(2)) }
    }

    /** [text] with the part that differs from [other] highlighted (common start and end left plain). */
    private fun changed(other: String, text: String, color: Int): CharSequence {
        var p = 0
        while (p < other.length && p < text.length && other[p] == text[p]) p++
        var s = 0
        while (s < other.length - p && s < text.length - p &&
            other[other.length - 1 - s] == text[text.length - 1 - s]) s++
        val out = SpannableString(text)
        if (text.length - s > p) out.setSpan(BackgroundColorSpan(color), p, text.length - s, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return out
    }

    private fun LinearLayout.card(fill: LinearLayout.() -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(12))
        background = GradientDrawable().apply {
            setColor(Color.rgb(246, 247, 249)); cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.rgb(229, 231, 235))
        }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(6), 0, dp(6)) }
        fill()
    }.also { addView(it) }

    private fun LinearLayout.field(name: String, value: CharSequence) {
        addView(TextView(context).apply {
            text = name; textSize = 12f; setTextColor(muted); setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(8), 0, 0)
        })
        addView(TextView(context).apply { text = value; textSize = 16f; setTextIsSelectable(true) })
    }

    private fun LinearLayout.note(text: String) {
        addView(TextView(context).apply {
            this.text = text; textSize = 12f; setTextColor(muted); gravity = Gravity.START
            setPadding(0, dp(2), 0, 0)
        })
    }
}
