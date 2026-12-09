package com.voicekb.ime

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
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
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import com.voicekb.asr.ModelManager
import com.voicekb.audio.AudioCapture
import com.voicekb.audio.AudioUtil
import com.voicekb.data.CorrectionLearner
import com.voicekb.data.Prefs
import com.voicekb.data.PromptBuilder
import com.voicekb.data.TrainingStore
import com.voicekb.data.TypingCorpus
import java.util.concurrent.Executors

/**
 * The keyboard. Tap 🎤, speak, tap ■. The text is typed into the app; if you then fix it
 * (with any keys) the fix is saved as the correct label for that audio clip and as a correction rule.
 */
class VoiceImeService : InputMethodService() {

    private lateinit var prefs: Prefs
    private lateinit var store: TrainingStore
    private lateinit var corpus: TypingCorpus
    private lateinit var learner: CorrectionLearner

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var capture: AudioCapture? = null
    private var recordStart = 0L
    private var busy = false

    private lateinit var statusView: TextView
    private lateinit var micKey: TextView
    private lateinit var keyArea: LinearLayout

    private var shifted = false
    /** Field is a password / incognito: never record, log or learn. */
    private var privateField = false

    /** Text typed with keys since the last flush -> corpus. */
    private val typed = StringBuilder()

    /** The last dictation, waiting to see whether you edit it. */
    private data class Pending(val clipId: String?, val committed: String, val before: String)
    private var pending: Pending? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        store = TrainingStore(this)
        corpus = TypingCorpus(this)
        learner = CorrectionLearner(this)
    }

    override fun onDestroy() {
        capture?.stop()
        worker.execute { ModelManager.release() }
        worker.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        privateField = isPrivate(attribute)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        shifted = false
        buildKeys()
        setStatus(
            when {
                privateField -> "🔒 Private field — nothing is recorded or learned"
                !ModelManager.hasModel(this) -> "No speech model yet — open the Voice Keyboard app"
                else -> "Tap 🎤 and speak (${prefs.language})"
            }
        )
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (capture != null) { capture?.stop(); capture = null; updateMic() } // discard
        resolvePending()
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
        keyArea = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(keyArea)
        updateMic()
        buildKeys()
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
        if (typed.isNotBlank() && prefs.learnTyping && !privateField) corpus.append(typed.toString())
        typed.setLength(0)
    }

    // ---------------------------------------------------------------- voice

    private fun onMic() {
        when {
            capture != null -> stopAndTranscribe()
            busy -> Unit
            privateField -> setStatus("🔒 Voice is off in password fields")
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                setStatus("Microphone not allowed — open the Voice Keyboard app and allow it")
            !ModelManager.hasModel(this) -> setStatus("No speech model — open the Voice Keyboard app to import one")
            else -> startListening()
        }
    }

    private fun startListening() {
        resolvePending()
        flushTyped()
        val c = AudioCapture()
        if (!c.start()) { setStatus("Could not open the microphone"); return }
        capture = c
        recordStart = SystemClock.elapsedRealtime()
        updateMic()
        worker.execute { ModelManager.ensureLoaded(this) } // load while you talk
        val meter = object : Runnable {
            override fun run() {
                val cap = capture ?: return
                if (!cap.isRecording) { stopAndTranscribe(); return } // hit max length
                val bars = (cap.level * 12).toInt().coerceIn(0, 8)
                val secs = (SystemClock.elapsedRealtime() - recordStart) / 1000f
                setStatus("● Listening  " + "▮".repeat(bars) + "▯".repeat(8 - bars) + "  %.1fs".format(secs))
                main.postDelayed(this, 100)
            }
        }
        main.post(meter)
    }

    private fun stopAndTranscribe() {
        val c = capture ?: return
        capture = null
        val raw = c.stop()
        busy = true
        updateMic()
        setStatus("Transcribing…")
        val language = prefs.language
        val prompt = PromptBuilder.build(prefs, corpus)
        val keepAudio = prefs.saveVoiceClips && !privateField
        val autoCorrect = prefs.autoCorrect
        worker.execute {
            val pcm = AudioUtil.trimSilence(raw)
            if (AudioUtil.seconds(pcm) < 0.3f) {
                main.post { busy = false; updateMic(); setStatus("Didn't hear anything — try again") }
                return@execute
            }
            val t0 = SystemClock.elapsedRealtime()
            val modelText = ModelManager.transcribe(this, AudioUtil.toFloat(pcm), language, prompt)
            val secs = (SystemClock.elapsedRealtime() - t0) / 1000f
            val text = modelText?.let { if (autoCorrect) learner.apply(it) else it }.orEmpty()
            val clipId = if (keepAudio && text.isNotBlank()) store.addClip(pcm, text, "accepted", modelText) else null
            main.post {
                busy = false
                updateMic()
                when {
                    modelText == null -> setStatus("Speech model failed to load — re-import it in the app")
                    text.isBlank() -> setStatus("Nothing recognised — try again")
                    else -> {
                        commitDictation(text, clipId)
                        setStatus("✓ %.1fs. Fix anything that's wrong — the keyboard learns from it.".format(secs))
                    }
                }
            }
        }
    }

    private fun commitDictation(text: String, clipId: String?) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(64, 0)?.toString().orEmpty()
        val sep = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
        val committed = sep + text
        ic.commitText(committed, 1)
        pending = Pending(clipId, committed, before)
    }

    /**
     * Looks at the field again: whatever now sits where the dictation was is what you really meant.
     * Called on the next 🎤, on ⏎, and when the field closes.
     */
    private fun resolvePending() {
        val p = pending ?: return
        pending = null
        if (privateField) return
        val window = currentInputConnection
            ?.getTextBeforeCursor(p.before.length + p.committed.length + 400, 0)?.toString() ?: return
        val start = if (p.before.isEmpty()) 0 else window.lastIndexOf(p.before).let {
            if (it < 0) return else it + p.before.length
        }
        val finalText = window.substring(start)
        if (prefs.learnTyping && finalText.isNotBlank()) corpus.append(finalText)

        when {
            finalText.startsWith(p.committed) -> Unit // kept as-is (anything after it was new typing)
            finalText.isBlank() -> p.clipId?.let { store.delete(it) } // you deleted it all: unusable clip
            finalText.length <= p.committed.length * 2 + 20 -> {
                val label = finalText.trim()
                p.clipId?.let { store.relabel(it, label, "corrected") }
                learner.learn(p.committed.trim(), label)
            }
            // else: too much changed to know which part was the dictation; leave the label alone
        }
    }
}
