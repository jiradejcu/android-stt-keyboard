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
import org.json.JSONObject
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
    private lateinit var trainStatus: TextView
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private val pollTraining = Runnable { checkTraining() }

    companion object {
        private const val REQ_MIC = 1
        private const val REQ_MODEL = 2
        private const val REQ_EXPORT = 3
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        prefs.clearOldCorpusOnce(TypingCorpus(this))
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

        // ---- Setup
        col.heading("Setup")
        setupStatus = col.label()
        col.row(
            "Enable" to { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
            "Switch" to { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker() },
            "Mic" to { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC) },
        )

        // ---- Recognition
        col.heading("Recognition")
        serverStatus = col.label()
        modelStatus = col.label()
        col.switch("Use server", prefs.useServer) { prefs.useServer = it; refreshServer(check = it) }
        col.row(
            "Check server" to { refreshServer(check = true) },
            "Forget server" to { prefs.serverUrl = ""; prefs.serverToken = ""; refreshServer(check = false) },
        )
        col.row("Import phone model (.bin)" to {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                REQ_MODEL
            )
        })
        val langs = listOf("auto" to "Auto", "th" to "Thai", "en" to "English")
        col.add(RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            langs.forEachIndexed { i, (code, name) ->
                addView(RadioButton(this@MainActivity).apply {
                    id = 1000 + i; text = name; isChecked = prefs.language == code
                    setPadding(0, 0, dp(16), 0)
                })
            }
            setOnCheckedChangeListener { _, id -> prefs.language = langs[id - 1000].first }
        })

        // ---- Learning
        col.heading("Learning")
        dataStatus = col.label()
        col.switch("Save dictations", prefs.saveVoiceClips) { prefs.saveVoiceClips = it }
        col.switch("Auto-fix", prefs.autoCorrect) { prefs.autoCorrect = it }
        val vocab = col.add(EditText(this).apply {
            setText(prefs.vocabulary); minLines = 1; hint = "My words: Google, กรุงเทพฯ, Python"
        }) as EditText
        col.row(
            "Save words" to { prefs.vocabulary = vocab.text.toString(); toast("Saved") },
            "Auto-fix rules" to {
                val d = CorrectionLearner(this).describe().ifEmpty { "None" }
                AlertDialog.Builder(this).setTitle("Auto-fix rules").setMessage(d)
                    .setPositiveButton("OK", null)
                    .setNegativeButton("Clear all") { _, _ -> CorrectionLearner(this).clear(); refresh() }.show()
            },
        )
        col.row(
            "🎙 Studio" to { startActivity(Intent(this, StudioActivity::class.java)) },
            "🧠 Thinking" to { startActivity(Intent(this, ThinkingActivity::class.java)) },
        )

        // ---- Training
        col.heading("Training")
        val syncStatus = col.label("", 14f).apply { visibility = android.view.View.GONE }
        col.row(
            "⬆ Send to server" to { sendTrainingData(syncStatus) },
            "📋 Clips" to { startActivity(Intent(this, ClipsActivity::class.java)) },
        )
        trainStatus = col.label("", 14f).apply { visibility = android.view.View.GONE }
        col.row("🏋 Train on server" to { confirmTraining() })
        col.row(
            "Export .zip" to { export() },
            "Delete all" to {
                AlertDialog.Builder(this).setTitle("Delete all?")
                    .setMessage("Clips, typed text, auto-fix rules, thinking log")
                    .setPositiveButton("Delete") { _, _ ->
                        TrainingStore(this).clear(); TypingCorpus(this).clear(); CorrectionLearner(this).clear()
                        ThinkingLog(this).clear(); refresh()
                    }.setNegativeButton("Cancel", null).show()
            },
        )

        col.heading("Try it")
        col.add(EditText(this).apply { hint = "Try it"; minLines = 3 })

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
            serverStatus.text = "Server: ❌ not set"
            return
        }
        val host = url.removePrefix("https://")
        if (!prefs.useServer) { serverStatus.text = "Server: ⏸ off"; return }
        if (!check) { serverStatus.text = "Server: $host"; return }
        serverStatus.text = "Server: $host …"
        io.execute {
            val problem = SttServer.check(url, token)
            runOnUiThread {
                serverStatus.text = if (problem == null) "Server: ✅ $host" else "Server: ⚠️ $problem"
            }
        }
    }

    override fun onResume() { super.onResume(); refresh(); checkTraining() }

    override fun onPause() { ui.removeCallbacks(pollTraining); super.onPause() }

    private fun confirmTraining() {
        AlertDialog.Builder(this).setTitle("Train on server?")
            .setMessage("Uses the clips on the server. Deploys only if better.")
            .setPositiveButton("Train") { _, _ -> startTraining() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun startTraining() {
        val url = prefs.serverUrl; val token = prefs.serverToken
        trainStatus.visibility = android.view.View.VISIBLE
        if (url.isBlank() || token.isBlank()) { trainStatus.text = "❌ No server"; return }
        trainStatus.text = "…"
        io.execute {
            val err = runCatching { SttServer.startTraining(url, token) }.exceptionOrNull()
            runOnUiThread {
                if (err != null) trainStatus.text = "⚠️ ${err.message}"
                ui.removeCallbacks(pollTraining); ui.postDelayed(pollTraining, if (err == null) 3_000 else 0)
            }
        }
    }

    /** Shows the newest training run; checks again every 20 s while one is running. */
    private fun checkTraining() {
        ui.removeCallbacks(pollTraining)
        val url = prefs.serverUrl; val token = prefs.serverToken
        if (url.isBlank() || token.isBlank() || !prefs.useServer) return
        io.execute {
            val s = runCatching { SttServer.trainingStatus(url, token) }.getOrNull() ?: return@execute
            val text = trainingText(s)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                trainStatus.visibility = if (text == null) android.view.View.GONE else android.view.View.VISIBLE
                trainStatus.text = text
                if (s.optString("state") == "running") ui.postDelayed(pollTraining, 20_000)
            }
        }
    }

    internal fun trainingText(s: JSONObject): String? {
        val run = s.optString("run")
        val time = if (run.length == 13) "${run.substring(9, 11)}:${run.substring(11)}" else ""
        val day = if (run.length == 13) "${run.substring(6, 8)}/${run.substring(4, 6)}" else ""
        val score = "%.1f%% vs %.1f%% errors · %d test".format(s.optDouble("new_cer"), s.optDouble("old_cer"), s.optInt("test_clips"))
        return when (s.optString("state")) {
            "running" -> "⏳ ${s.optString("stage").replaceFirstChar { it.uppercase() }}… · $time"
            "done" -> when {
                s.optBoolean("deployed") -> "✅ Deployed · $score · $day $time"
                s.optString("verdict") == "better" -> "✅ Better · $score · $day $time"
                else -> "= Not better · $score · $day $time"
            }
            "failed" -> "⚠️ ${s.optString("error").take(90)} · $day $time"
            else -> null
        }
    }

    private fun refresh() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        setupStatus.text = "${mark(enabled)} Enabled   ${mark(mic)} Mic"
        val f = ModelManager.modelFile(this)
        modelStatus.text = if (f.exists()) "Phone model: ✅ %.0f MB".format(f.length() / 1e6)
                           else "Phone model: ❌ none"
        io.execute {
            val s = TrainingStore(this).stats()
            val rules = CorrectionLearner(this).ruleCount()
            val txt = "Clips: ${s.clips} · %.1f min\nAuto-fix rules: $rules".format(s.minutes)
            runOnUiThread { dataStatus.text = txt }
        }
    }

    private fun mark(ok: Boolean) = if (ok) "✅" else "❌"

    private fun sendTrainingData(status: TextView) {
        val url = prefs.serverUrl; val token = prefs.serverToken
        status.visibility = android.view.View.VISIBLE
        if (url.isBlank() || token.isBlank()) { status.text = "❌ No server"; return }
        status.text = "…"
        io.execute {
            val store = TrainingStore(this)
            val text = runCatching {
                // Only clips whose text you checked: Recording studio, and dictations you corrected
                // (✏️ Correct, or fixed in place). Unchecked dictations stay on the phone.
                val checked = store.all().filter { it.optString("source") in setOf("studio", "corrected") }
                val r = SttServer.syncClips(url, token, checked, store::audio) { done, todo ->
                    runOnUiThread { status.text = if (todo == 0) "…" else "⬆ $done / $todo" }
                }
                "✅ ${r.total} on server · +${r.uploaded} · ✎${r.relabelled} · −${r.removed}"
            }.getOrElse { "⚠️ ${it.message}" }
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
