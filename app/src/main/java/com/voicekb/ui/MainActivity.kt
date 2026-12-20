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
import com.voicekb.asr.SttServer
import com.voicekb.data.CorrectionLearner
import com.voicekb.data.Exporter
import com.voicekb.data.Prefs
import com.voicekb.data.ThinkingLog
import com.voicekb.data.TrainingStore
import com.voicekb.data.TypingCorpus
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var setupStatus: TextView
    private lateinit var modelStatus: TextView
    private lateinit var dataStatus: TextView
    private lateinit var serverStatus: TextView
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

        col.label(runCatching { "Version " + packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrDefault(""), 12f)

        // ---- 1. Setup
        col.heading("1 · Turn on the keyboard")
        setupStatus = col.label()
        col.button("Enable “Mumhy Voice Typing” in system settings") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        col.label("Voice only, no letter keys. Keep your normal keyboard for typing; switch to " +
            "Mumhy Voice Typing with the ⌨ button in the navigation bar, and ⌨ on the panel switches back.", 13f)
        col.button("Switch to Mumhy Voice Typing") {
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
        val langs = listOf(
            "auto" to "Thai or English — checks each recording",
            "th" to "Always Thai (English words mixed in are fine)",
            "en" to "Always English",
        )
        col.add(RadioGroup(this).apply {
            langs.forEachIndexed { i, (code, name) ->
                addView(RadioButton(this@MainActivity).apply {
                    id = 1000 + i; text = name; isChecked = prefs.language == code
                })
            }
            setOnCheckedChangeListener { _, id -> prefs.language = langs[id - 1000].first }
        })

        // ---- Server
        col.heading("Server (faster, better Thai)")
        col.label(
            "With a server set, speech goes over HTTPS to your own Whisper server on a GPU, for live " +
                "text and the final result. When it can't be reached, the phone's model is used.", 13f
        )
        serverStatus = col.label()
        col.switch("Use the server", prefs.useServer) { prefs.useServer = it; refreshServer(check = it) }
        col.button("Check the server") { refreshServer(check = true) }
        col.button("Forget the server") {
            prefs.serverUrl = ""; prefs.serverToken = ""; refreshServer(check = false)
        }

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
        col.button("🧠  What the keyboard is thinking") {
            startActivity(Intent(this, ThinkingActivity::class.java))
        }
        col.button("Show learned corrections") {
            val d = CorrectionLearner(this).describe().ifEmpty { "None yet. Fix a dictation and it shows up here." }
            AlertDialog.Builder(this).setTitle("Learned corrections").setMessage(d)
                .setPositiveButton("OK", null)
                .setNegativeButton("Clear all") { _, _ -> CorrectionLearner(this).clear(); refresh() }.show()
        }

        // ---- 4. Export
        col.heading("4 · Train")
        col.label(
            "Send your recordings to your server; it retrains the Thai model on them there " +
                "(training/train_on_server.sh) and switches to it only if it makes fewer mistakes. " +
                "Fix wrong dictations first with ✏️ Correct in 🧠, so the labels are right.", 13f
        )
        val syncStatus = col.label("", 13f)
        col.button("⬆  Send checked clips to my server") { sendTrainingData(syncStatus) }
        col.label("Or export the clips + your text, and train on a computer or Google Colab with the " +
            "scripts in /training, then import the new model above.", 13f)
        col.button("Export training data (.zip)…") { export() }
        col.button("Delete all my recordings and text") {
            AlertDialog.Builder(this).setTitle("Delete everything?")
                .setMessage("All clips, typed text, corrections and the thinking log will be removed from this phone.")
                .setPositiveButton("Delete") { _, _ ->
                    TrainingStore(this).clear(); TypingCorpus(this).clear(); CorrectionLearner(this).clear()
                    ThinkingLog(this).clear(); refresh()
                }.setNegativeButton("Cancel", null).show()
        }

        col.heading("Try it")
        col.add(EditText(this).apply { hint = "Tap here, switch to Mumhy Voice Typing, and speak"; minLines = 3 })

        handleSetupLink(intent)
        refreshServer(check = prefs.serverOn)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSetupLink(intent)
    }

    /** mumhy-stt://setup?url=https://...&token=... (opened from the setup page) fills in the server. */
    private fun handleSetupLink(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "mumhy-stt" || uri.host != "setup") return
        val url = uri.getQueryParameter("url").orEmpty()
        val token = uri.getQueryParameter("token").orEmpty()
        if (!url.startsWith("https://") || token.length < 24) { toast("That setup link is incomplete"); return }
        prefs.serverUrl = url; prefs.serverToken = token; prefs.useServer = true
        toast("Server saved — checking it…")
        refreshServer(check = true)
    }

    private fun refreshServer(check: Boolean) {
        val url = prefs.serverUrl; val token = prefs.serverToken
        if (url.isBlank() || token.isBlank()) {
            serverStatus.text = "❌ No server set. Open the setup link on this phone to add one."
            return
        }
        if (!prefs.useServer) { serverStatus.text = "⏸ $url (switched off: the phone's model is used)"; return }
        if (!check) { serverStatus.text = "$url"; return }
        serverStatus.text = "$url — checking…"
        io.execute {
            val problem = SttServer.check(url, token)
            runOnUiThread {
                serverStatus.text = if (problem == null) "✅ $url — connected" else "⚠️ $url — $problem (the phone's model is used meanwhile)"
            }
        }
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

    private fun sendTrainingData(status: TextView) {
        val url = prefs.serverUrl; val token = prefs.serverToken
        if (url.isBlank() || token.isBlank()) { status.text = "❌ No server set up."; return }
        status.text = "Checking what the server has…"
        io.execute {
            val store = TrainingStore(this)
            val text = runCatching {
                // Only clips whose text you checked: Recording studio, and dictations you corrected
                // (✏️ Correct, or fixed in place). Unchecked dictations stay on the phone.
                val checked = store.all().filter { it.optString("source") in setOf("studio", "corrected") }
                val r = SttServer.syncClips(url, token, checked, store::audio) { done, todo ->
                    runOnUiThread { status.text = if (todo == 0) "Up to date…" else "Sending… $done / $todo" }
                }
                "✅ Server has your ${r.total} checked clips (${r.uploaded} new, ${r.relabelled} changed " +
                    "labels, ${r.removed} removed). Unchecked dictations aren't sent: check them with " +
                    "✏️ Correct in 🧠."
            }.getOrElse { "⚠️ Couldn't send: ${it.message}" }
            runOnUiThread { status.text = text }
        }
    }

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
