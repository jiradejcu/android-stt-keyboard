package com.voicekb.ime

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodSubtype
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import com.voicekb.asr.ModelManager
import com.voicekb.asr.SttServer
import com.voicekb.audio.AudioCapture
import com.voicekb.audio.AudioUtil
import com.voicekb.data.CorrectionLearner
import com.voicekb.data.Prefs
import com.voicekb.data.PromptBuilder
import com.voicekb.data.ThinkingLog
import com.voicekb.data.TrainingStore
import com.voicekb.data.TypingCorpus
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The keyboard. Tap 🎤, speak, tap ■. The text is typed into the app; if you then fix it
 * (with any keys) the fix is saved as the correct label for that audio clip and as a correction rule.
 */
open class VoiceImeService : InputMethodService() {

    /** True for [VoiceTypingService]: voice panel only, never the keys. */
    protected open val voiceOnly = false

    private lateinit var prefs: Prefs
    private lateinit var store: TrainingStore
    private lateinit var corpus: TypingCorpus
    private lateinit var learner: CorrectionLearner
    private lateinit var thinking: ThinkingLog

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    /** Server drafts: network waits must never hold up [worker] (the on-device model and final pass). */
    private val net = Executors.newSingleThreadExecutor()
    /** This recording's id on the server, and how many samples of it the server already has. */
    @Volatile private var serverSession = ""
    @Volatile private var serverSent = 0

    private var capture: AudioCapture? = null
    private var recordStart = 0L
    private var busy = false
    /** Voice typing opened while the last dictation was still being written: listen once it's done. */
    private var listenWhenDone = false

    private lateinit var statusView: TextView
    private lateinit var micKey: TextView
    private lateinit var keyArea: LinearLayout
    private lateinit var panel: VoicePanel
    private lateinit var topRow: LinearLayout

    /** Opened as "voice typing" (e.g. the navigation-bar mic): big panel only, no keys. */
    private var voiceMode = false
    /** Bumped on every new recording / cancel, so late results from an old one are dropped. */
    private var session = 0
    private var detecting = false
    private var lastDetectAt = 0L
    /** The recording live passes may still work on; -1 once it has stopped. Read on [worker]. */
    @Volatile private var recordingSession = -1
    private var liveRound = 0
    private var livePrompt = ""
    /** Space to put before the live draft, decided when recording starts. */
    private var draftPrefix = ""
    /** A live draft is showing in the text field as composing (underlined) text. */
    private var hasDraft = false
    /** The live text on screen, typed as is if the final pass fails. */
    private var draftText = ""
    /**
     * Latest live language check: (session, p(Thai), p(English), seconds of speech it covered).
     * Written and read on [worker] only, so the final transcription always sees the last check.
     */
    private class Live(val session: Int, val pTh: Float, val pEn: Float, val secs: Float)
    @Volatile private var live: Live? = null

    private var shifted = false
    /** Field is a password / incognito: never record, log or learn. */
    private var privateField = false

    /** Text typed with keys since the last flush -> corpus. */
    private val typed = StringBuilder()

    /** The last dictation, waiting to see whether you edit it. */
    private data class Pending(val clipId: String?, val committed: String, val before: String, val logId: String?,
                               val field: String)
    /** The text field we're in: app + field id. A dictation is checked again only in the same field. */
    private var fieldKey = ""
    /**
     * Saved to storage as well: Android shuts this service down when you switch to another keyboard
     * (to fix the text), so it must survive until you come back.
     */
    private var pending: Pending? = null
        set(v) {
            field = v
            val sp = getSharedPreferences("pending", MODE_PRIVATE).edit()
            if (v == null) sp.clear() else sp.putString("p", JSONObject()
                .put("clipId", v.clipId ?: "").put("committed", v.committed).put("before", v.before)
                .put("logId", v.logId ?: "").put("field", v.field).put("at", System.currentTimeMillis())
                .toString())
            sp.apply()
        }

    private fun loadPending(): Pending? = runCatching {
        val o = JSONObject(getSharedPreferences("pending", MODE_PRIVATE).getString("p", null) ?: return null)
        if (System.currentTimeMillis() - o.getLong("at") > 30 * 60_000L) return null // too old to match up
        Pending(o.getString("clipId").ifEmpty { null }, o.getString("committed"), o.getString("before"),
            o.getString("logId").ifEmpty { null }, o.getString("field"))
    }.getOrNull()

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        store = TrainingStore(this)
        corpus = TypingCorpus(this)
        prefs.clearOldCorpusOnce(corpus)
        learner = CorrectionLearner(this)
        thinking = ThinkingLog(this)
        loadPending()?.let { pending = it }
    }

    override fun onDestroy() {
        capture?.stop()
        worker.execute { ModelManager.release() }
        worker.shutdown()
        net.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        privateField = isPrivate(attribute)
        fieldKey = "${attribute?.packageName}/${attribute?.fieldId}"
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // Voice typing: you fix mistakes with your other keyboard, so the last dictation is checked
        // when you come back to the same field (see onFinishInputView).
        pending?.let { if (it.field == fieldKey) resolvePending() else leftPending() }
        shifted = false
        buildKeys()
        setStatus(
            when {
                privateField -> "🔒 Password field"
                !ModelManager.hasModel(this) -> "❌ No model"
                else -> "Tap 🎤 · ${languageLabel(prefs.language)}"
            }
        )
        enterMode(isVoice(currentInputMethodSubtypeOrNull()))
    }

    override fun onCurrentInputMethodSubtypeChanged(newSubtype: InputMethodSubtype?) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        if (::panel.isInitialized && isInputViewShown) enterMode(isVoice(newSubtype))
    }

    private fun currentInputMethodSubtypeOrNull(): InputMethodSubtype? =
        runCatching { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).currentInputMethodSubtype }.getOrNull()

    private fun isVoice(s: InputMethodSubtype?) = s?.mode == "voice"

    /** Voice typing: show the big panel and start listening straight away. Keyboard: show the keys. */
    private fun enterMode(voice: Boolean) {
        voiceMode = voice || voiceOnly
        if (!::panel.isInitialized) return
        if (voiceMode) {
            showPanel(true)
            when {
                capture != null -> Unit
                busy -> { panel.working("Finishing…"); listenWhenDone = true }
                else -> { panel.idle("Tap 🎤"); onMic() }
            }
        } else if (capture == null && !busy) {
            showPanel(false)
        }
    }

    private fun showPanel(show: Boolean) {
        if (!::panel.isInitialized) return
        panel.visibility = if (show) View.VISIBLE else View.GONE
        keyArea.visibility = if (show) View.GONE else View.VISIBLE
        topRow.visibility = if (show) View.GONE else View.VISIBLE // the panel has its own mic and status
    }

    /** Status line, and the panel too when it is showing. */
    private fun say(s: String) {
        setStatus(s)
        if (::panel.isInitialized && panel.visibility == View.VISIBLE) panel.error(s)
    }

    /** ⌨ on the panel: back to the keys, or in voice-typing mode back to the keyboard you came from. */
    private fun backToKeyboard() {
        if (capture != null) cancelListening()
        if (!voiceMode) { showPanel(false); return }
        val switched = if (Build.VERSION.SDK_INT >= 28) switchToPreviousInputMethod()
        else @Suppress("DEPRECATION") (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .switchToLastInputMethod(window.window?.attributes?.token)
        if (!switched) {
            if (voiceOnly) requestHideSelf(0) // nothing to go back to: just close
            else { voiceMode = false; showPanel(false) }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        listenWhenDone = false
        if (capture != null) { capture?.stop(); capture = null; session++; recordingSession = -1; updateMic() } // discard
        clearDraft()
        // In voice typing the fixes happen after you leave (with your other keyboard): wait until you
        // come back to this field. The Thinking screen's ✏️ Correct covers the case where you never do.
        if (!voiceOnly) resolvePending()
        flushTyped()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        flushTyped()
        super.onFinishInput()
    }

    private fun isPrivate(ei: EditorInfo?): Boolean {
        if (ei == null) return false
        if (ei.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return true
        val cls = ei.inputType and InputType.TYPE_MASK_CLASS
        val variation = ei.inputType and InputType.TYPE_MASK_VARIATION
        return (cls == InputType.TYPE_CLASS_TEXT && variation in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        )) || (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    // ---------------------------------------------------------------- view

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun keyBg(color: Int, pressed: Int) = StateListDrawable().apply {
        fun shape(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(6).toFloat() }
        addState(intArrayOf(android.R.attr.state_pressed), shape(pressed))
        addState(intArrayOf(), shape(color))
    }

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(30, 31, 34))
            setPadding(dp(3), dp(4), dp(3), dp(6))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusView = TextView(this).apply {
            setTextColor(Color.rgb(200, 200, 205)); textSize = 13f
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
        }
        micKey = TextView(this).apply {
            gravity = Gravity.CENTER; textSize = 22f; setTextColor(Color.WHITE)
            setOnClickListener { onMic() }
        }
        top.addView(statusView, LinearLayout.LayoutParams(0, dp(52), 1f))
        top.addView(micKey, LinearLayout.LayoutParams(dp(96), dp(48)).apply { setMargins(dp(3), dp(2), dp(3), dp(2)) })
        root.addView(top)
        topRow = top
        keyArea = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(keyArea)
        panel = VoicePanel(this, onMic = { onMic() }, onCancel = { cancelListening() },
            onKeyboard = { backToKeyboard() })
        panel.visibility = View.GONE
        // about the height of the keys, so the keyboard doesn't jump when the panel opens
        root.addView(panel, LinearLayout.LayoutParams(-1, dp(270)))
        updateMic()
        buildKeys()
        // Voice typing has no keys: start with the panel, so letter keys never flash up.
        if (voiceOnly && capture == null && !busy) { showPanel(true); panel.idle("Tap 🎤") }
        return root
    }

    private fun key(
        label: String, weight: Float = 1f, special: Boolean = false, onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        textSize = if (label.length > 2) 14f else 19f
        background = if (special) keyBg(Color.rgb(48, 49, 54), Color.rgb(90, 92, 100))
                     else keyBg(Color.rgb(62, 63, 68), Color.rgb(100, 102, 110))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, dp(48), weight).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) }
    }

    private fun row(vararg keys: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        keys.forEach { addView(it) }
    }

    private fun buildKeys() {
        if (!::keyArea.isInitialized) return
        keyArea.removeAllViews()
        val thai = prefs.thaiLayout
        val rows = Layouts.rows(thai, shifted)
        rows.forEachIndexed { i, r ->
            val chars = r.codePoints().toArray().map { String(Character.toChars(it)) }
            val keys = chars.map { c -> key(Layouts.label(c)) { onChar(c) } }.toMutableList<View>()
            if (i == rows.lastIndex) {
                keys.add(0, key(if (shifted) "⬆" else "⇧", 1.4f, true) { shifted = !shifted; buildKeys() })
                keys.add(backspaceKey())
            }
            keyArea.addView(row(*keys.toTypedArray()))
        }
        val lang = key(if (thai) "ไทย" else "EN", 1.4f, true) {
            prefs.thaiLayout = !prefs.thaiLayout; shifted = false; buildKeys()
        }.apply {
            // long-press: switch to another keyboard (every IME must offer a way out)
            setOnLongClickListener {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker(); true
            }
        }
        keyArea.addView(
            row(
                lang,
                key(",") { onChar(",") },
                key("space", 4.5f) { onChar(" ") },
                key(".") { onChar(".") },
                key("⏎", 1.6f, true) { onEnter() },
            )
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun backspaceKey(): View = key("⌫", 1.4f, true) {}.apply {
        val repeat = object : Runnable {
            override fun run() { onBackspace(); main.postDelayed(this, 50) }
        }
        setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; onBackspace(); main.postDelayed(repeat, 400) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; main.removeCallbacks(repeat) }
            }
            true
        }
    }

    private fun setStatus(s: String) { if (::statusView.isInitialized) statusView.text = s }

    private fun updateMic() {
        if (!::micKey.isInitialized) return
        val (label, color) = when {
            capture != null -> "■" to Color.rgb(200, 50, 50)
            busy -> "…" to Color.rgb(80, 80, 90)
            else -> "🎤" to Color.rgb(40, 110, 220)
        }
        micKey.text = label
        micKey.background = keyBg(color, Color.rgb(120, 120, 130))
    }

    // ---------------------------------------------------------------- typing

    private fun onChar(s: String) {
        val ic = currentInputConnection ?: return
        ic.commitText(s, 1)
        if (pending == null) typed.append(s)
        if (shifted) { shifted = false; buildKeys() }
    }

    private fun onBackspace() {
        val ic = currentInputConnection ?: return
        val sel = ic.getSelectedText(0)
        if (!sel.isNullOrEmpty()) ic.commitText("", 1) else ic.deleteSurroundingText(1, 0)
        if (pending == null && typed.isNotEmpty()) typed.setLength(typed.length - 1)
    }

    private fun onEnter() {
        resolvePending()
        flushTyped()
        val ic = currentInputConnection ?: return
        val ei = currentInputEditorInfo
        val action = (ei?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (ei?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        if (!noEnterAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action)
        } else {
            val t = SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
            ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
        }
    }

    private fun flushTyped() {
        typed.setLength(0)
    }

    // ---------------------------------------------------------------- voice

    private fun onMic() {
        when {
            capture != null -> stopAndTranscribe()
            busy -> Unit
            privateField -> say("🔒 Password field")
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                say("❌ Mic not allowed")
            !ModelManager.hasModel(this) -> say("❌ No model")
            else -> startListening()
        }
    }

    private fun startListening(attempt: Int = 0) {
        val c = AudioCapture()
        if (!c.start()) {
            // The mic is often still held for a moment by the keyboard or app you came from.
            if (attempt < 6 && isInputViewShown) {
                if (voiceMode) panel.working("Mic…")
                val s = session
                main.postDelayed({ if (s == session && capture == null && !busy && isInputViewShown) startListening(attempt + 1) }, 250)
            } else say("❌ Mic busy")
            return
        }
        resolvePending()
        flushTyped()
        capture = c
        val s = ++session
        recordingSession = s
        recordStart = SystemClock.elapsedRealtime()
        lastDetectAt = recordStart
        liveRound = 0
        livePrompt = PromptBuilder.build(prefs)
        val before = currentInputConnection?.getTextBeforeCursor(1, 0)?.toString().orEmpty()
        draftPrefix = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
        hasDraft = false; draftText = ""
        serverSession = java.util.UUID.randomUUID().toString()
        serverSent = 0
        updateMic()
        // The big panel is only for voice typing (the navigation-bar mic); the normal keyboard
        // keeps its keys and shows a small meter in the status line.
        if (voiceMode) panel.listening(prefs.language)
        setStatus("● Listening…")
        worker.execute { ModelManager.ensureLoaded(this) } // load while you talk
        val meter = object : Runnable {
            override fun run() {
                val cap = capture ?: return
                if (s != session) return
                if (!cap.isRecording) { stopAndTranscribe(); return } // hit max length
                val now = SystemClock.elapsedRealtime()
                val secs = (now - recordStart) / 1000f
                if (voiceMode) panel.tick(cap.level, secs)
                else if ((now - recordStart) / 50 % 2 == 0L) { // status line: 10 updates a second is plenty
                    val bars = (cap.level * 12).toInt().coerceIn(0, 8)
                    setStatus("● Listening  " + "▮".repeat(bars) + "▯".repeat(8 - bars) + "  %.1fs".format(secs))
                }
                // Voice typing: live draft text + language. Normal keyboard: language only, nothing
                // new on screen, but the final transcription can reuse the answer.
                maybeLive(cap, s, now)
                main.postDelayed(this, 50)
            }
        }
        main.post(meter)
    }

    /**
     * While you talk, one pass at a time on the audio so far:
     *  - language check (Thai vs English): first, then every 4th round; on the normal keyboard
     *    that is all it does, about once a second
     *  - voice typing only: a quick draft transcription, shown in the panel and in the text field
     *    as underlined composing text, replaced by the full-quality pass when you stop.
     */
    private fun maybeLive(cap: AudioCapture, s: Int, now: Long) {
        val draft = voiceMode
        val url = prefs.serverUrl; val token = prefs.serverToken
        if (prefs.serverOn && SttServer.available(url, token)) {
            // The server checks the language itself at the end, so the normal keyboard needs no
            // live passes; voice typing gets drafts from the server.
            if (draft) maybeServerDraft(cap, s, now, url, token)
            return
        }
        val rest = if (draft) 150 else 1000
        if (detecting || now - recordStart < (if (draft) 800 else 1200) || now - lastDetectAt < rest) return
        detecting = true
        val round = liveRound++
        val snap = cap.snapshot()
        val setting = prefs.language
        val prompt = livePrompt
        worker.execute {
            val pcm = AudioUtil.trimSilence(snap)
            val secs = AudioUtil.seconds(pcm)
            var p: Pair<Float, Float>? = null
            var text: String? = null
            if (secs >= 0.5f && recordingSession == s) {
                val samples = AudioUtil.toFloat(pcm)
                val known = live?.takeIf { it.session == s }
                if (setting == "auto" && (known == null || round % 4 == 0 || !draft) && secs >= 0.8f) {
                    p = runCatching { ModelManager.detectLanguage(this, samples) }.getOrNull()
                    if (p != null) live = Live(s, p.first, p.second, secs)
                }
                if (draft && recordingSession == s) {
                    val l = live?.takeIf { it.session == s }
                    val lang = if (setting != "auto") setting else if (l != null && l.pEn > l.pTh) "en" else "th"
                    text = runCatching { ModelManager.transcribeLive(this, samples, lang, prompt) }.getOrNull()
                }
            }
            main.post {
                detecting = false
                lastDetectAt = SystemClock.elapsedRealtime()
                if (s != session || capture == null || !voiceMode) return@post
                p?.let { panel.liveLanguage(it.first, it.second, secs) }
                text?.takeIf { it.isNotBlank() }?.let { t ->
                    panel.draft(t)
                    if (!privateField) {
                        currentInputConnection?.setComposingText(draftPrefix + t, 1)
                        hasDraft = true; draftText = t
                    }
                }
            }
        }
    }

    /** Live draft from the server: uploads only the new audio, one request at a time. */
    private fun maybeServerDraft(cap: AudioCapture, s: Int, now: Long, url: String, token: String) {
        if (detecting || now - recordStart < 1000 || now - lastDetectAt < 250) return
        detecting = true
        val snap = cap.snapshot()
        val setting = prefs.language
        val prompt = livePrompt
        val sid = serverSession
        net.execute {
            val (reply, sent) = if (recordingSession == s)
                SttServer.draft(url, token, sid, snap, serverSent, setting, prompt) else null to serverSent
            if (sid == serverSession) serverSent = sent
            main.post {
                detecting = false
                lastDetectAt = SystemClock.elapsedRealtime()
                if (s != session || capture == null || !voiceMode || reply == null) return@post
                val pTh = reply.pThai; val pEn = reply.pEnglish
                if (pTh != null && pEn != null) panel.liveLanguage(pTh, pEn, AudioUtil.seconds(snap))
                reply.text.takeIf { it.isNotBlank() }?.let { t ->
                    panel.draft(t)
                    if (!privateField) {
                        currentInputConnection?.setComposingText(draftPrefix + t, 1)
                        hasDraft = true; draftText = t
                    }
                }
            }
        }
    }

    /** Removes the live draft from the text field (the final text, if any, is committed after). */
    private fun clearDraft() {
        if (!hasDraft) return
        hasDraft = false
        currentInputConnection?.let { it.setComposingText("", 1); it.finishComposingText() }
    }

    /** Opened voice typing while busy: start listening now that the last dictation is written. */
    private fun listenAgain() {
        if (!listenWhenDone) return
        listenWhenDone = false
        if (voiceMode && isInputViewShown && capture == null && !busy) onMic()
    }

    /** ✕ on the panel: throw the recording away. */
    private fun cancelListening() {
        val c = capture ?: return
        capture = null
        session++
        recordingSession = -1
        ModelManager.abortLive()
        c.stop()
        clearDraft()
        updateMic()
        setStatus("Cancelled")
        if (voiceMode) panel.idle("Cancelled") else showPanel(false)
    }

    private fun languageLabel(code: String) = when (code) { "th" -> "Thai"; "en" -> "English"; else -> "Auto" }

    private fun stopAndTranscribe() {
        val c = capture ?: return
        capture = null
        recordingSession = -1
        ModelManager.abortLive() // a live pass still running would make the final one wait
        val raw = c.stop()
        busy = true
        updateMic()
        val setting = prefs.language
        val s = session
        val url = prefs.serverUrl; val token = prefs.serverToken
        // Always try the server for the final pass, even if a live draft just failed: a blip
        // on mobile data shouldn't send you to the phone model (often not installed).
        val onServer = prefs.serverOn && url.isNotBlank() && token.isNotBlank()
        val shownDraft = draftText
        val sid = serverSession
        val working = when {
            onServer -> "Server…"
            setting == "auto" -> "Phone…"
            else -> "Phone…"
        }
        setStatus(working)
        if (voiceMode) panel.working(working)
        val prompt = PromptBuilder.build(prefs)
        val keepAudio = prefs.saveVoiceClips && !privateField
        val autoCorrect = prefs.autoCorrect
        val logIt = !privateField
        worker.execute {
            val pcm = AudioUtil.trimSilence(raw)
            val audioSec = AudioUtil.seconds(pcm)
            if (AudioUtil.seconds(pcm) < 0.3f) {
                main.post {
                    busy = false; updateMic(); clearDraft()
                    if (listenWhenDone) main.postDelayed(::listenAgain, 1200)
                    setStatus("Nothing heard")
                    if (voiceMode) panel.error("Nothing heard")
                }
                return@execute
            }
            // Reuse the live check made while you talked (it ran on this worker, so it's done by now)
            // when it heard enough of the recording: that saves a whole extra model pass after you stop.
            val heardLive = live?.takeIf { setting == "auto" && it.session == s }
            val reuse = heardLive != null && heardLive.secs >= minOf(3f, audioSec * 0.6f)
            val language = when {
                !reuse -> setting
                heardLive!!.pEn > heardLive.pTh -> "en"
                else -> "th"
            }
            val t0 = SystemClock.elapsedRealtime()
            // The server (big model on a GPU) when it answers; otherwise the on-device model.
            val fromServer = if (onServer) SttServer.final(url, token, pcm, setting, prompt, sid) else null
            val onPhone = if (fromServer == null) ModelManager.transcribe(this, AudioUtil.toFloat(pcm), language, prompt)
                ?.let { if (reuse) it.copy(pThai = heardLive!!.pTh, pEnglish = heardLive.pEn) else it } else null
            // Both failed: keep the live text you were looking at rather than lose it.
            val fromDraft = if (fromServer == null && onPhone == null && shownDraft.isNotBlank())
                ModelManager.Result(shownDraft, if (shownDraft.any { it in '\u0E00'..'\u0E7F' }) "th" else "en", null, null)
                else null
            val result = fromServer?.let { ModelManager.Result(it.text, it.language, it.pThai, it.pEnglish) }
                ?: onPhone ?: fromDraft
            val engine = when {
                fromServer != null -> "server"
                fromDraft != null -> "draft (server failed: ${SttServer.lastError ?: "?"})"
                onServer -> "phone (server failed: ${SttServer.lastError ?: "?"})"
                else -> "phone"
            }
            val modelText = result?.text
            val secs = (SystemClock.elapsedRealtime() - t0) / 1000f
            val (text, fixes) = when {
                modelText == null -> "" to emptyList()
                autoCorrect -> learner.applyExplained(modelText)
                else -> modelText to emptyList()
            }
            val clipId = if (keepAudio && text.isNotBlank()) store.addClip(pcm, text, "accepted", modelText) else null
            val logId = if (logIt && result != null) thinking.add(JSONObject().apply {
                put("audioSec", audioSec.toDouble()); put("tookSec", secs.toDouble())
                put("setting", setting); put("lang", result.language)
                put("engine", engine)
                clipId?.let { put("clipId", it) }
                if (reuse && fromServer == null) put("langFrom", "live check of the first %.1fs".format(heardLive!!.secs))
                result.pThai?.let { put("pTh", it.toDouble()) }
                result.pEnglish?.let { put("pEn", it.toDouble()) }
                put("prompt", prompt); put("heard", result.text)
                put("fixes", JSONArray(fixes.map { JSONArray(listOf(it.wrong, it.right)) }))
                put("typed", text)
                put("outcome", if (text.isBlank()) "empty" else "waiting")
            }) else null
            main.post {
                busy = false
                updateMic()
                if (listenWhenDone) main.postDelayed(::listenAgain, 1200) // after a look at the result
                if (modelText == null || text.isBlank()) clearDraft()
                if (voiceMode) {
                    if (result == null) panel.error("❌ Model failed")
                    else panel.done(result.language, result.pThai, result.pEnglish, result.text, text,
                        fixes.map { "${it.wrong} → ${it.right}" }, secs,
                        when { fromServer != null -> "server"; fromDraft != null -> "draft"; else -> "phone" })
                }
                when {
                    modelText == null -> setStatus("❌ Model failed")
                    text.isBlank() -> setStatus("Nothing heard")
                    else -> {
                        commitDictation(text, clipId, logId)
                        val heardAs = if (result?.language == "en") "English" else "Thai"
                        setStatus("✓ %.1fs · $heardAs".format(secs))
                    }
                }
            }
        }
    }

    private fun commitDictation(text: String, clipId: String?, logId: String?) {
        clearDraft()
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(64, 0)?.toString().orEmpty()
        val sep = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
        val committed = sep + text
        ic.commitText(committed, 1)
        pending = Pending(clipId, committed, before, logId, fieldKey)
    }

    /**
     * Looks at the field again: whatever now sits where the dictation was is what you really meant.
     * Called on the next 🎤, on ⏎, and when the field closes.
     */
    /** You went to another field before we could check the last dictation: say so in the Thinking screen. */
    private fun leftPending() {
        val p = pending ?: return
        pending = null
        val id = p.logId ?: return
        worker.execute { thinking.update(id) { e -> if (e.optString("outcome") == "waiting") e.put("outcome", "left") } }
    }

    private fun resolvePending() {
        val p = pending ?: return
        pending = null
        if (privateField) return
        val ic = currentInputConnection ?: return
        // Before and after the cursor: after fixing a word with another keyboard, the cursor is
        // often left in the middle of the dictation.
        val window = (ic.getTextBeforeCursor(p.before.length + p.committed.length + 400, 0)?.toString() ?: return) +
            (ic.getTextAfterCursor(p.committed.length + 400, 0)?.toString().orEmpty())
        val start = if (p.before.isEmpty()) 0 else window.lastIndexOf(p.before).let {
            if (it < 0) return else it + p.before.length
        }
        val finalText = window.substring(start)

        fun log(outcome: String, final: String? = null, learned: CorrectionLearner.Rule? = null) {
            val id = p.logId ?: return
            worker.execute {
                thinking.update(id) { e ->
                    e.put("outcome", outcome)
                    final?.let { e.put("final", it) }
                    learned?.let { e.put("learned", JSONArray(listOf(it.wrong, it.right, it.count))) }
                }
            }
        }
        when {
            // kept as-is (anything after it was new typing)
            finalText.startsWith(p.committed) -> log("kept")
            // you deleted it all: unusable clip
            // Voice typing: an empty field usually means the message was sent, not that the
            // dictation was wrong, so keep the clip and leave it to ✏️ Correct.
            finalText.isBlank() && voiceOnly -> log("left")
            finalText.isBlank() -> { p.clipId?.let { store.delete(it) }; log("deleted") }
            finalText.length <= p.committed.length * 2 + 20 -> {
                val label = finalText.trim()
                p.clipId?.let { store.relabel(it, label, "corrected") }
                log("corrected", label, learner.learn(p.committed.trim(), label))
            }
            // too much changed to know which part was the dictation; leave the label alone
            else -> log("unclear", finalText.trim())
        }
    }
}
