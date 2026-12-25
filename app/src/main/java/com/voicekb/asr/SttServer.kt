package com.voicekb.asr

import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Client for the Mumhy STT server (server/stt_server.py): Whisper on a GPU, reached over HTTPS.
 * Every call returns null on any failure, and the keyboard falls back to the on-device model.
 * After a failure the server is skipped for [COOLDOWN_MS], so a dead server never adds a wait to
 * every dictation.
 */
object SttServer {
    data class Reply(val text: String, val language: String, val pThai: Float?, val pEnglish: Float?)

    private const val COOLDOWN_MS = 30_000L
    @Volatile private var downUntil = 0L
    @Volatile var lastError: String? = null
        private set

    fun available(url: String, token: String) =
        url.isNotBlank() && token.isNotBlank() && SystemClock.elapsedRealtime() >= downUntil

    /**
     * Final, full-quality pass on [pcm] (the whole recording).
     * [language]: "auto", "th" or "en".
     */
    fun final(url: String, token: String, pcm: ShortArray, language: String, prompt: String, session: String = ""): Reply? {
        // Long recordings take longer to upload on mobile data; one retry for a dropped connection.
        val timeout = 20_000 + pcm.size / 16  // + 1 s per second of audio (16 samples = 1 ms)
        val q = mapOf("mode" to "final", "language" to language, "prompt" to prompt, "session" to session)
        return post(url, token, q, pcm, 0, timeoutMs = timeout)
            ?: post(url, token, q, pcm, 0, timeoutMs = timeout)
    }

    /**
     * Quick draft while recording. Uploads only the audio after [sent] samples (the server keeps
     * the rest for [session]); returns the reply and how many samples the server now has.
     * If the server lost the session, starts again from 0 next time.
     */
    fun draft(
        url: String, token: String, session: String, pcm: ShortArray, sent: Int, language: String, prompt: String,
    ): Pair<Reply?, Int> {
        val from = sent.coerceIn(0, pcm.size)
        val r = post(url, token, mapOf(
            "mode" to "draft", "language" to language, "prompt" to prompt,
            "session" to session, "offset" to from.toString(),
        ), pcm, from, timeoutMs = 6_000, conflictOk = true)
        return when {
            r === CONFLICT -> null to 0
            r == null -> null to sent
            else -> r to pcm.size
        }
    }

    /** Checks the server and the token: null if fine, otherwise what is wrong. */
    fun check(url: String, token: String): String? = try {
        val c = open("$url/health", token, 8_000).apply { requestMethod = "GET" }
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }
        c.disconnect()
        when (code) {
            200 -> { downUntil = 0; null }
            401 -> "the server refused the token"
            else -> "HTTP $code ${body.orEmpty().take(120)}"
        }
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }

    // ---------------------------------------------------------------- training data

    data class SyncResult(val uploaded: Int, val relabelled: Int, val removed: Int, val total: Int)

    /**
     * Makes the server's copy of your training clips match the phone's: uploads new clips, sends
     * changed labels (e.g. after ✏️ Correct), and removes clips you deleted. [clips] are the
     * phone's clip metadata; [audio] finds a clip's WAV. [progress] gets (done, todo).
     * Throws with a readable message on failure.
     */
    fun syncClips(
        url: String, token: String, clips: List<JSONObject>, audio: (String) -> File?,
        progress: (Int, Int) -> Unit,
    ): SyncResult {
        val base = url.trimEnd('/')
        val remote = JSONObject(listClips(url, token))
        val local = clips.associateBy { it.getString("id") }
        val newOnes = local.keys.filter { !remote.has(it) && audio(it) != null }
        val changed = local.keys.filter { remote.has(it) && remote.getString(it) != hash(local.getValue(it)) }
        val gone = remote.keys().asSequence().filter { it !in local }.toList()
        val todo = newOnes.size + changed.size + gone.size
        var done = 0
        progress(0, todo)
        for (id in newOnes) {
            send("PUT", "$base/v1/clips/$id.wav", token, audio(id)!!.readBytes(), "audio/wav")
            send("PUT", "$base/v1/clips/$id.json", token, local.getValue(id).toString().encodeToByteArray(), "application/json")
            progress(++done, todo)
        }
        for (id in changed) {
            send("PUT", "$base/v1/clips/$id.json", token, local.getValue(id).toString().encodeToByteArray(), "application/json")
            progress(++done, todo)
        }
        for (id in gone) {
            send("DELETE", "$base/v1/clips/$id", token, null, null)
            progress(++done, todo)
        }
        return SyncResult(newOnes.size, changed.size, gone.size, local.size)
    }

    /** The server's clips: id -> label hash (compare with [hash]). Throws with a readable message. */
    fun listClips(url: String, token: String): Map<String, String> {
        val c = open("${url.trimEnd('/')}/v1/clips", token, 15_000).apply { requestMethod = "GET" }
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        c.disconnect()
        if (code != 200) throw IllegalStateException(
            if (code == 401) "the server refused the token" else "HTTP $code ${body.take(120)}")
        val o = JSONObject(body).getJSONObject("clips")
        return o.keys().asSequence().associateWith { o.getString(it) }
    }

    /** Starts retraining on the server. Throws with a readable message (409: already running). */
    fun startTraining(url: String, token: String) {
        val c = open("${url.trimEnd('/')}/v1/train", token, 40_000).apply {
            requestMethod = "POST"; doOutput = true; setFixedLengthStreamingMode(0)
        }
        c.outputStream.close()
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        c.disconnect()
        if (code != 200) throw IllegalStateException(when (code) {
            401 -> "the server refused the token"
            409 -> "already training"
            404 -> "the server can't train"
            else -> runCatching { JSONObject(body).optString("error") }.getOrNull()?.ifEmpty { null } ?: "HTTP $code"
        })
    }

    /** The newest training run, as GET /v1/train returns it. Throws with a readable message. */
    fun trainingStatus(url: String, token: String): JSONObject {
        val c = open("${url.trimEnd('/')}/v1/train", token, 15_000).apply { requestMethod = "GET" }
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        c.disconnect()
        if (code != 200) throw IllegalStateException(when (code) {
            401 -> "the server refused the token"; 404 -> "the server can't train"; else -> "HTTP $code"
        })
        return JSONObject(body)
    }

    /** Same formula as clip_hash() in stt_server.py. */
    fun hash(meta: JSONObject): String =
        MessageDigest.getInstance("SHA-1")
            .digest("${meta.optString("text")}\n${meta.optString("source")}".encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun send(method: String, u: String, token: String, bytes: ByteArray?, type: String?) {
        val c = open(u, token, 30_000).apply {
            requestMethod = method
            if (bytes != null) {
                doOutput = true
                setRequestProperty("Content-Type", type)
                setFixedLengthStreamingMode(bytes.size)
            }
        }
        bytes?.let { b -> c.outputStream.use { it.write(b) } }
        val code = c.responseCode
        if (code != 200) {
            val err = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
            c.disconnect()
            throw IllegalStateException("HTTP $code ${err.take(120)}")
        }
        c.inputStream.use { it.readBytes() }
        c.disconnect()
    }

    // ---------------------------------------------------------------- plumbing

    private val CONFLICT = Reply("", "", null, null)

    private fun open(u: String, token: String, timeoutMs: Int) = (URL(u).openConnection() as HttpURLConnection).apply {
        connectTimeout = 4_000
        readTimeout = timeoutMs
        setRequestProperty("Authorization", "Bearer $token")
        useCaches = false
    }

    private fun post(
        url: String, token: String, query: Map<String, String>, pcm: ShortArray, from: Int,
        timeoutMs: Int, conflictOk: Boolean = false,
    ): Reply? {
        if (!available(url, token)) return null
        val qs = query.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val bytes = ByteBuffer.allocate((pcm.size - from) * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { asShortBuffer().put(pcm, from, pcm.size - from) }.array()
        return try {
            val c = open("${url.trimEnd('/')}/v1/transcribe?$qs", token, timeoutMs).apply {
                requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", "application/octet-stream")
                setFixedLengthStreamingMode(bytes.size)
            }
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode
            if (code == 409 && conflictOk) { c.disconnect(); return CONFLICT }
            if (code != 200) {
                val err = c.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                c.disconnect()
                fail("HTTP $code ${err.take(120)}")
                return null
            }
            val o = JSONObject(c.inputStream.use { it.readBytes().decodeToString() })
            c.disconnect()
            lastError = null
            fun prob(k: String) = if (o.isNull(k)) null else o.optDouble(k).toFloat()
            Reply(o.optString("text").trim(), o.optString("language", "th"), prob("p_th"), prob("p_en"))
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
            null
        }
    }

    private fun fail(why: String) {
        lastError = why
        downUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS
    }
}
