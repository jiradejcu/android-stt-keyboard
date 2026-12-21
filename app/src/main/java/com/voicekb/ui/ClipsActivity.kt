package com.voicekb.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.voicekb.asr.SttServer
import com.voicekb.data.Prefs
import com.voicekb.data.TrainingStore
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * "My training clips": every recording kept for training, newest first, with its text, whether
 * it is checked (Recording studio, or a dictation you corrected or confirmed) and whether your
 * server has it. Play, fix the text, or delete a clip.
 */
class ClipsActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var summary: TextView
    private lateinit var body: LinearLayout
    private var player: MediaPlayer? = null
    private var showUnchecked = false

    private val muted = Color.rgb(107, 114, 128)
    private val good = Color.rgb(21, 128, 61)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Training Clips"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        setContentView(ScrollView(this).apply { addView(col) })
        summary = col.label("Loading…", 14f)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.button("Refresh") { load() }
        row.button("Checked / All") { showUnchecked = !showUnchecked; load() }
        col.addView(row)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(body)
    }

    override fun onResume() { super.onResume(); load() }

    override fun onPause() { stopPlaying(); super.onPause() }

    override fun onDestroy() { io.shutdown(); super.onDestroy() }

    private fun load() {
        io.execute {
            val store = TrainingStore(this)
            val clips = store.all().reversed()
            val prefs = Prefs(this)
            // What the server has (id -> label hash); null if no server or it can't be reached.
            val (remote, problem) = if (prefs.serverUrl.isBlank() || prefs.serverToken.isBlank()) null to "no server set up"
                else runCatching { SttServer.listClips(prefs.serverUrl, prefs.serverToken) to null }
                    .getOrElse { null to (it.message ?: "unreachable") }
            runOnUiThread { render(store, clips, remote, problem) }
        }
    }

    private fun checked(c: JSONObject) = c.optString("source") in setOf("studio", "corrected")

    private fun isThai(text: String): Boolean {
        val letters = text.filter { it.isLetter() }
        return letters.isNotEmpty() && letters.count { it in '\u0e00'..'\u0e7f' } * 2 >= letters.length
    }

    private fun render(store: TrainingStore, clips: List<JSONObject>, remote: Map<String, String>?, problem: String?) {
        val ok = clips.filter(::checked)
        fun mins(l: List<JSONObject>) = l.sumOf { it.optDouble("duration", 0.0) } / 60
        val thai = ok.filter { isThai(it.optString("text")) }
        val onServer = remote?.let { r -> ok.count { r[it.getString("id")] == SttServer.hash(it) } }
        summary.text = buildString {
            append("Checked: ${ok.size} · %.1f min\n".format(mins(ok)))
            append("Thai: %.1f / 10 min\n".format(mins(thai)))
            append("Unchecked: ${clips.size - ok.size}\n")
            append(if (remote != null) "Server: ${remote.size}" +
                (if (onServer == ok.size && remote.size == ok.size) " ✓" else " · not synced")
                else "Server: ⚠️ $problem")
        }
        body.removeAllViews()
        val shown = if (showUnchecked) clips else ok
        if (shown.isEmpty()) body.label("None", 14f).setTextColor(muted)
        shown.take(300).forEach { body.clip(store, it, remote) }
    }

    private fun LinearLayout.clip(store: TrainingStore, c: JSONObject, remote: Map<String, String>?) {
        val id = c.getString("id")
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(246, 247, 249)); cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(229, 231, 235))
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(5), 0, dp(5)) }
        }
        val src = when (c.optString("source")) {
            "studio" -> "✓ Studio"
            "corrected" -> "✓ Dictation"
            else -> "Unchecked"
        }
        val server = when {
            remote == null || !checked(c) -> ""
            remote[id] == SttServer.hash(c) -> " · Server ✓"
            remote.containsKey(id) -> " · Server: old text"
            else -> " · Server: —"
        }
        val t = c.optLong("created")
        val ago = if (System.currentTimeMillis() - t < 60_000) "Just now"
            else DateUtils.getRelativeTimeSpanString(t, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        card.addView(TextView(context).apply {
            text = "$src · %.1f s · $ago$server".format(c.optDouble("duration", 0.0)); textSize = 12f
            setTextColor(if (checked(c)) good else muted)
        })
        card.addView(TextView(context).apply { text = c.optString("text"); textSize = 16f; setTextIsSelectable(true) })
        val hyp = c.optString("hypothesis")
        if (hyp.isNotEmpty() && hyp != "null" && hyp != c.optString("text")) card.addView(TextView(context).apply {
            text = "Heard: $hyp"; textSize = 12f; setTextColor(muted)
        })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        store.audio(id)?.let { f -> row.button("▶ Play") { play(f) } }
        row.button("✏️ Correct") { edit(store, c) }
        row.button("🗑") {
            AlertDialog.Builder(this@ClipsActivity).setTitle("Delete?")
                .setPositiveButton("Delete") { _, _ -> io.execute { store.delete(id); runOnUiThread { load() } } }
                .setNegativeButton("Cancel", null).show()
        }
        card.addView(row)
        addView(card)
    }

    private fun edit(store: TrainingStore, c: JSONObject) {
        val edit = EditText(this).apply {
            setText(c.optString("text")); setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        AlertDialog.Builder(this).setTitle("✏️ Correct")
            .setView(LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(edit, -1, -2) })
            .setPositiveButton("Save as correct") { _, _ ->
                val t = edit.text.toString().trim()
                if (t.isEmpty()) return@setPositiveButton
                val src = if (c.optString("source") == "studio") "studio" else "corrected"
                io.execute { store.relabel(c.getString("id"), t, src); runOnUiThread { load() } }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun play(f: java.io.File) {
        stopPlaying()
        player = runCatching {
            MediaPlayer().apply {
                setDataSource(f.path); prepare(); start()
                setOnCompletionListener { stopPlaying() }
            }
        }.getOrElse { Toast.makeText(this, "⚠️ ${it.message}", Toast.LENGTH_SHORT).show(); null }
    }

    private fun stopPlaying() { player?.release(); player = null }
}
