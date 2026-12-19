package com.voicekb.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.voicekb.asr.ModelManager
import com.voicekb.data.CorrectionLearner
import com.voicekb.data.Exporter
import com.voicekb.data.Prefs
import com.voicekb.data.TrainingStore
import com.voicekb.data.TypingCorpus
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var setupStatus: TextView
    private lateinit var modelStatus: TextView
    private lateinit var dataStatus: TextView
    private var exportFile: java.io.File? = null

    companion object {
        private const val REQ_MIC = 1
        private const val REQ_MODEL = 2
        private const val REQ_EXPORT = 3
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(40))
        }
        setContentView(ScrollView(this).apply {
            addView(col)
            // Android 15+ draws edge-to-edge, so the window no longer shrinks for the keyboard:
            // pad the bottom by the keyboard's height so the "Try it" box can scroll above it.
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { v, insets ->
                val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                val bars = insets.getInsets(WindowInsets.Type.systemBars()).bottom
                v.setPadding(0, 0, 0, maxOf(ime, bars)); insets
            }
        })

        // ---- 1. Setup
        col.heading("1 · Turn on the keyboard")
        setupStatus = col.label()
        col.button("Enable “Voice Keyboard” in system settings") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        col.button("Switch to Voice Keyboard") {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
        col.button("Allow microphone") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC) }

        // ---- 2. Model
        col.heading("2 · Speech model")
        modelStatus = col.label()
        col.label(
            "Start with a ready-made model (see README: Thai Whisper small, converted to ggml). " +
                "Later, import the model you fine-tuned on your own voice. Copy the .bin to the phone, then:",
            13f
        )
        col.button("Import model file (.bin)…") {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                REQ_MODEL
            )
        }
        col.label("Spoken language")
        val langs = listOf("th" to "Thai (also handles English words)", "en" to "English", "auto" to "Auto-detect")
        col.add(RadioGroup(this).apply {
            langs.forEachIndexed { i, (code, name) ->
                addView(RadioButton(this@MainActivity).apply {
                    id = 1000 + i; text = name; isChecked = prefs.language == code
                })
            }
            setOnCheckedChangeListener { _, id -> prefs.language = langs[id - 1000].first }
        })

        // ---- 3. Learning
        col.heading("3 · Learn my voice & my typing")
        dataStatus = col.label()
        col.button("🎙  Recording studio (read sentences aloud)") {
            startActivity(Intent(this, StudioActivity::class.java))
        }
        col.switch("Save my dictations as training clips", prefs.saveVoiceClips) { prefs.saveVoiceClips = it }
        col.switch("Learn from what I type (never in password fields)", prefs.learnTyping) { prefs.learnTyping = it }
        col.switch("Auto-fix words I keep correcting", prefs.autoCorrect) { prefs.autoCorrect = it }
        col.label("My words — names, places, jargon (comma separated). These steer recognition:", 13f)
        val vocab = col.add(EditText(this).apply {
            setText(prefs.vocabulary); minLines = 2; hint = "e.g. Google, กรุงเทพฯ, Python"
        }) as EditText
        col.button("Save words") { prefs.vocabulary = vocab.text.toString(); toast("Saved") }
        col.button("Show learned corrections") {
            val d = CorrectionLearner(this).describe().ifEmpty { "None yet. Fix a dictation and it shows up here." }
            AlertDialog.Builder(this).setTitle("Learned corrections").setMessage(d)
                .setPositiveButton("OK", null)
                .setNegativeButton("Clear all") { _, _ -> CorrectionLearner(this).clear(); refresh() }.show()
        }

        // ---- 4. Export
        col.heading("4 · Train")
        col.label(
            "Export the clips + your text, train on a computer or Google Colab with the scripts in /training, " +
                "then import the new model above.", 13f
        )
        col.button("Export training data (.zip)…") { export() }
        col.button("Delete all my recordings and text") {
            AlertDialog.Builder(this).setTitle("Delete everything?")
                .setMessage("All clips, typed text and corrections will be removed from this phone.")
                .setPositiveButton("Delete") { _, _ ->
                    TrainingStore(this).clear(); TypingCorpus(this).clear(); CorrectionLearner(this).clear(); refresh()
                }.setNegativeButton("Cancel", null).show()
        }

        col.heading("Try it")
        col.add(EditText(this).apply { hint = "Tap here, switch to Voice Keyboard, press 🎤"; minLines = 3 })
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        setupStatus.text = "${mark(enabled)} Keyboard enabled\n${mark(mic)} Microphone allowed"
        val f = ModelManager.modelFile(this)
        modelStatus.text = if (f.exists()) "✅ Model installed (%.0f MB)".format(f.length() / 1e6)
                           else "❌ No model installed yet"
        io.execute {
            val s = TrainingStore(this).stats()
            val lines = TypingCorpus(this).lines().size
            val rules = CorrectionLearner(this).ruleCount()
            val txt = "Voice: ${s.clips} clips, %.1f min ".format(s.minutes) +
                s.bySource.entries.joinToString(", ", "(", ")") { "${it.key} ${it.value}" } +
                "\nTyping: $lines lines of text · $rules auto-fix rules" +
                "\nTip: 30+ minutes of voice makes fine-tuning worthwhile; 'corrected' clips help most."
            runOnUiThread { dataStatus.text = txt }
        }
    }

    private fun mark(ok: Boolean) = if (ok) "✅" else "❌"

    private fun export() {
        toast("Packing…")
        io.execute {
            val zip = Exporter.export(this)
            exportFile = zip
            runOnUiThread {
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/zip").putExtra(Intent.EXTRA_TITLE, zip.name),
                    REQ_EXPORT
                )
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_MODEL -> {
                modelStatus.text = "Importing and testing model…"
                io.execute {
                    val msg = runCatching {
                        ModelManager.importModel(this, uri)
                        if (ModelManager.ensureLoaded(this)) "Model ready ✅" else "That file is not a valid ggml whisper model ❌"
                    }.getOrElse { "Import failed: ${it.message}" }
                    ModelManager.release() // the keyboard process loads it when needed
                    runOnUiThread { toast(msg); refresh() }
                }
            }
            REQ_EXPORT -> io.execute {
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)!!.use { out -> exportFile!!.inputStream().use { it.copyTo(out) } }
                }.isSuccess
                runOnUiThread { toast(if (ok) "Exported ✅" else "Export failed") }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
