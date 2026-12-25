package com.voicekb

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.test.core.app.ApplicationProvider
import com.voicekb.data.CorrectionLearner
import com.voicekb.data.Prefs
import com.voicekb.data.ThinkingLog
import com.voicekb.data.TrainingStore
import com.voicekb.ime.VoicePanel
import com.voicekb.ui.ClipsActivity
import com.voicekb.ui.MainActivity
import com.voicekb.ui.StudioActivity
import com.voicekb.ui.ThinkingActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * Renders every screen with sample data to app/build/screenshots/<name>.png, so the UI can be
 * looked at without a phone:  ./gradlew :app:testDebugUnitTest --tests '*ScreenshotTest*'
 * Each page is drawn at full scroll height (top part = what fits on the phone screen).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h914dp-xxhdpi")
class ScreenshotTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val out = File("build/screenshots").apply { mkdirs() }

    @Before
    fun sampleData() {
        val prefs = Prefs(ctx)
        prefs.serverUrl = "https://stt.example.com"; prefs.serverToken = "x".repeat(32)
        prefs.vocabulary = "Mumhy, Claude Code, Essence"
        val store = TrainingStore(ctx)
        val pcm = ShortArray(16000 * 3)
        val c1 = store.addClip(pcm, "สรุปแล้วมันแก้ได้มั้ย", "corrected", "สรุปแล้วมันแก้ได้ไหม")
        store.addClip(pcm, "วันนี้อากาศดีมากเลยครับ", "studio")
        store.addClip(pcm, "Can we move the call to Thursday", "accepted", "Can we move the call to Thursday")
        val learner = CorrectionLearner(ctx)
        learner.learn("แก้ได้ไหม", "แก้ได้มั้ย"); learner.learn("อีเมล", "email"); learner.learn("อีเมล", "email")
        val log = ThinkingLog(ctx)
        log.add(JSONObject().put("audioSec", 4.2).put("tookSec", 0.9).put("setting", "auto").put("lang", "th")
            .put("engine", "server").put("pTh", 0.95).put("pEn", 0.03).put("prompt", "Mumhy, Claude Code, Essence")
            .put("heard", "สรุปแล้วมันแก้ได้ไหม").put("typed", "สรุปแล้วมันแก้ได้ไหม").put("fixes", JSONArray())
            .put("outcome", "corrected").put("final", "สรุปแล้วมันแก้ได้มั้ย").put("clipId", c1)
            .put("learned", JSONArray(listOf("ไหม", "มั้ย", 1))))
        log.add(JSONObject().put("audioSec", 2.1).put("tookSec", 0.4).put("setting", "auto").put("lang", "en")
            .put("engine", "server").put("pTh", 0.01).put("pEn", 0.97).put("prompt", "Mumhy, Claude Code, Essence")
            .put("heard", "send the อีเมล tonight").put("typed", "send the email tonight")
            .put("fixes", JSONArray().put(JSONArray(listOf("อีเมล", "email")))).put("outcome", "kept"))
        log.add(JSONObject().put("audioSec", 1.1).put("tookSec", 0.3).put("setting", "auto").put("lang", "th")
            .put("engine", "phone").put("prompt", "").put("heard", "").put("typed", "").put("outcome", "empty"))
    }

    @Test fun main() = shoot("main", MainActivity::class.java) { a ->
        // What the Training line shows after a run (the test has no server to ask).
        val f = MainActivity::class.java.getDeclaredField("trainStatus").apply { isAccessible = true }
        (f.get(a) as android.widget.TextView).apply {
            visibility = View.VISIBLE
            text = a.trainingText(org.json.JSONObject(
                """{"state":"done","run":"20261222-1540","deployed":true,"verdict":"better","new_cer":4.2,"old_cer":13.8,"test_clips":3}"""))
        }
    }
    @Test fun thinking() = shoot("thinking", ThinkingActivity::class.java)
    @Test fun clips() = shoot("clips", ClipsActivity::class.java)
    @Test fun studio() = shoot("studio", StudioActivity::class.java)

    @Test fun voicePanel() {
        val panel = VoicePanel(ctx, {}, {}, {})
        panel.idle("Tap 🎤"); draw("panel-idle", panel)
        panel.listening("auto"); repeat(60) { panel.tick((it % 7) / 7f, it / 10f) }
        panel.liveLanguage(0.92f, 0.05f, 2.4f); panel.draft("สรุปแล้วมันแก้ได้"); draw("panel-listening", panel)
        panel.done("th", 0.95f, 0.03f, "สรุปแล้วมันแก้ได้ไหม", "สรุปแล้วมันแก้ได้มั้ย", listOf("ไหม → มั้ย"), 0.9f, "server")
        draw("panel-done", panel)
        panel.done("en", null, null, "It's similar to the previous method", "It's similar to the previous method", emptyList(), 21.3f, "draft")
        draw("panel-draft-kept", panel)
    }

    @Test fun voiceTypingInputView() {
        val svc = Robolectric.buildService(com.voicekb.ime.VoiceTypingService::class.java).create().get()
        val v = svc.onCreateInputView()
        ShadowLooper.idleMainLooper()
        draw("ime-voice-typing", v)
    }

    private fun <T : Activity> shoot(name: String, cls: Class<T>, prepare: (T) -> Unit = {}) {
        val a = Robolectric.buildActivity(cls).setup().get()
        repeat(20) { Thread.sleep(50); ShadowLooper.idleMainLooper() } // background loads post back
        prepare(a)
        ShadowLooper.idleMainLooper()
        val root = a.window.decorView
        // Full height: grow the scroll view's content to its natural height.
        val scroll = findScroll(root)
        val extra = scroll?.let { (it.getChildAt(0).height - it.height).coerceAtLeast(0) } ?: 0
        draw(name, root, root.width, root.height + extra, scroll)
    }

    private fun draw(name: String, v: View, w: Int = 1080, h: Int = 0, scroll: ScrollView? = null) {
        if (scroll != null) {
            // Lay out again with room for the whole content.
            scroll.layoutParams = scroll.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, w, h)
        } else {
            v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            v.layout(0, 0, w, v.measuredHeight)
        }
        val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(if (v is VoicePanel) Color.rgb(30, 31, 36) else Color.WHITE); v.draw(c)
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun findScroll(v: View): ScrollView? = when (v) {
        is ScrollView -> v
        is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { findScroll(v.getChildAt(it)) }
        else -> null
    }
}
