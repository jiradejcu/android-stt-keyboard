package com.voicekb.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.voicekb.asr.ModelManager
import com.voicekb.audio.AudioCapture
import com.voicekb.audio.AudioUtil
import com.voicekb.data.Prefs
import com.voicekb.data.TrainingStore
import com.voicekb.data.TypingCorpus
import java.util.concurrent.Executors

/**
 * Read a sentence aloud -> a perfectly labelled training clip.
 * Sentences alternate between a built-in Thai/English list and lines from YOUR typing,
 * so the model learns your voice saying the things you actually write.
 */
class StudioActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: TrainingStore
    private lateinit var sentence: EditText
    private lateinit var info: TextView
    private lateinit var heard: TextView
    private lateinit var recordBtn: Button
    private lateinit var keepBtn: Button
    private lateinit var redoBtn: Button

    private var capture: AudioCapture? = null
    private var lastPcm: ShortArray? = null
    private var pool: List<String> = emptyList()
    private var poolIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = TrainingStore(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(20))
        }
        setContentView(col)
        info = col.label("", 13f)
        col.label("Read this aloud — or say anything and type exactly what you said:", 13f)
        sentence = col.add(EditText(this).apply { textSize = 22f; minLines = 3 }) as EditText
        col.button("Next sentence ↻") { nextSentence() }
        recordBtn = col.button("●  Record") { toggleRecord() }.apply { textSize = 20f; minHeight = dp(72) }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        keepBtn = Button(this).apply { text = "✓ Keep"; isAllCaps = false; setOnClickListener { keep() } }
        redoBtn = Button(this).apply { text = "↺ Redo"; isAllCaps = false; setOnClickListener { reset() } }
        row.addView(keepBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(redoBtn, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(row)
        heard = col.label("", 14f).apply { setTextColor(Color.GRAY) }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        io.execute {
            val builtIn = assets.open("prompts.txt").bufferedReader().readLines()
                .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.shuffled()
            val mine = TypingCorpus(this).lines().map { it.trim() }
                .filter { it.length in 12..140 }.distinct().shuffled()
            // interleave: one of yours, one built-in
            val mixed = mutableListOf<String>()
            val a = mine.iterator(); val b = builtIn.iterator()
            while (a.hasNext() || b.hasNext()) { if (a.hasNext()) mixed += a.next(); if (b.hasNext()) mixed += b.next() }
            main.post { pool = mixed; nextSentence() }
        }
        reset()
    }

    override fun onPause() { super.onPause(); capture?.stop(); capture = null; reset() }

    private fun nextSentence() {
        if (pool.isEmpty()) return
        sentence.setText(pool[poolIndex++ % pool.size])
        reset()
    }

    private fun reset() {
        lastPcm = null
        recordBtn.text = "●  Record"
        keepBtn.isEnabled = false; redoBtn.isEnabled = false
        heard.text = ""
        val s = store.stats()
        info.text = "Studio clips: ${s.bySource["studio"] ?: 0} · total voice data %.1f min".format(s.minutes)
    }

    private fun toggleRecord() {
        val c = capture
        if (c == null) {
            val n = AudioCapture(maxSeconds = 30)
            if (!n.start()) { heard.text = "Microphone unavailable — allow it in the main screen"; return }
            capture = n
            recordBtn.text = "■  Stop"
            heard.text = "Recording…"
            return
        }
        capture = null
        val pcm = AudioUtil.trimSilence(c.stop())
        recordBtn.text = "●  Record"
        if (AudioUtil.seconds(pcm) < 0.5f) { heard.text = "Too short or too quiet — try again"; return }
        lastPcm = pcm
        keepBtn.isEnabled = true; redoBtn.isEnabled = true
        heard.text = "%.1f s recorded.".format(AudioUtil.seconds(pcm))
        // Show what the current model hears — a quick way to see your progress after each retrain.
        if (ModelManager.hasModel(this)) {
            val lang = Prefs(this).language
            heard.append(" Checking what the model hears…")
            io.execute {
                val t = ModelManager.transcribe(this, AudioUtil.toFloat(pcm), lang, "")
                main.post { if (lastPcm === pcm) heard.text = "%.1f s recorded. Model heard: %s".format(AudioUtil.seconds(pcm), t?.text ?: "?") }
            }
        }
    }

    private fun keep() {
        val pcm = lastPcm ?: return
        val text = sentence.text.toString().trim()
        if (text.isEmpty()) { heard.text = "Type what you said first"; return }
        io.execute { store.addClip(pcm, text, "studio") }
        nextSentence()
    }

    override fun onDestroy() {
        io.execute { ModelManager.release() }
        io.shutdown()
        super.onDestroy()
    }
}
