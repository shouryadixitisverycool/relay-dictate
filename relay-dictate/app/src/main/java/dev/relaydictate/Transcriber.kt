package dev.relaydictate

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Text already in the field, used as context by T3's cleanup prompt. */
data class Draft(val text: String, val selectionStart: Int, val selectionEnd: Int)

class TranscriptionException(message: String) : IOException(message)

/**
 * Talks to T3 Code's speech API (the same endpoints the T3 Code phone app uses) or to any
 * OpenAI-compatible /v1/audio/transcriptions endpoint.
 *
 * T3 wire format for POST /api/voice/transcribe:
 *   u32 little-endian length of the options JSON, the options JSON, then float32 LE PCM at 16 kHz mono.
 */
class Transcriber(private val settings: Settings) {

    /** Tries each enabled server in order, moving on when one is unreachable or refuses. */
    fun transcribe(audio: Recorder.Audio, onAttempt: (Server) -> Unit = {}): Pair<String, Server> {
        val servers = settings.servers.filter { it.enabled }
        if (servers.isEmpty()) throw TranscriptionException("Add a server in Relay Dictate first.")
        val failures = ArrayList<String>()
        for (server in servers) {
            onAttempt(server)
            try {
                val text = when (server.kind) {
                    ServerKind.T3 -> transcribeT3(server, audio.samples)
                    ServerKind.OPENAI -> transcribeOpenAi(server, audio.samples)
                }
                return text.trim() to server
            } catch (e: IOException) {
                failures += "${server.name}: ${describe(e)}"
            }
        }
        throw TranscriptionException(failures.joinToString("\n"))
    }

    /** Runs T3's transcript cleanup. Only T3 Code servers offer it. */
    fun cleanup(server: Server, transcript: String, draft: Draft?): String {
        val words = settings.customWords
        val prompt = settings.customPrompt.trim()
        val body = JSONObject()
            .put("options", JSONObject()
                .put("speechCustomWords", wordsJson(words))
                .put("speechPostProcessingPrompt", JSONObject()
                    .put("mode", if (prompt.isEmpty()) "default" else "custom")
                    .put("customInstructions", prompt.take(10_000))))
            .put("transcript", transcript.take(100_000))
            .put("draft", JSONObject()
                .put("text", (draft?.text ?: "").take(100_000))
                .put("selection", JSONObject()
                    .put("start", draft?.selectionStart ?: 0)
                    .put("end", draft?.selectionEnd ?: 0)))
        val response = post(
            server, "/api/voice/post-process", body.toString().toByteArray(),
            "application/json", readTimeoutMs = CLEANUP_TIMEOUT_MS,
        )
        return unwrapModelJson(JSONObject(response).optString("text")).ifEmpty { transcript }
    }

    /** Asks T3 to load its model now, so the first transcription after a pause is fast. */
    fun prepare(server: Server) {
        if (server.kind != ServerKind.T3) return
        runCatching { post(server, "/api/voice/models/prepare", ByteArray(0), "application/json", 5_000) }
    }

    /** A one-line description of the server's speech setup, for the Test button. */
    fun status(server: Server): String {
        if (server.kind == ServerKind.OPENAI) {
            // No standard status endpoint; transcribe a short silence instead.
            transcribeOpenAi(server, FloatArray(Recorder.SAMPLE_RATE / 2))
            return "Reachable; transcription works."
        }
        val o = JSONObject(get(server, "/api/voice/status"))
        if (!o.optBoolean("supported")) return "Speech not supported here: ${o.optString("reason")}"
        val model = o.optString("model").ifEmpty { o.optString("modelId") }
        val state = o.optString("state")
        val load = o.optString("modelLoadState")
        return buildString {
            append(model)
            if (state.isNotEmpty()) append(" · ").append(state)
            if (load.isNotEmpty()) append(" · ").append(load)
        }
    }

    private fun transcribeT3(server: Server, samples: FloatArray): String {
        val options = JSONObject()
            .put("speechLanguage", settings.language.trim().ifEmpty { "en" })
            .put("speechTranslateToEnglish", false)
            .put("speechCustomWords", wordsJson(settings.customWords))
            .put("speechRemoveFillerWords", settings.removeFillers)
            .put("speechSilenceFiltering", true)
            .toString().toByteArray()
        val buf = ByteBuffer.allocate(4 + options.size + samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(options.size)
        buf.put(options)
        buf.asFloatBuffer().put(samples)
        val response = post(server, "/api/voice/transcribe", buf.array(), "application/octet-stream")
        return JSONObject(response).optString("text")
    }

    private fun transcribeOpenAi(server: Server, samples: FloatArray): String {
        val boundary = "----relay" + UUID.randomUUID().toString().replace("-", "")
        val out = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("model", server.model.ifBlank { "whisper-1" })
        field("response_format", "json")
        val lang = settings.language.trim()
        if (lang.isNotEmpty() && lang != "auto") field("language", lang)
        val words = settings.customWords
        if (words.isNotEmpty()) field("prompt", words.joinToString(", ") { it.term })
        out.write(("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n" +
            "Content-Type: audio/wav\r\n\r\n").toByteArray())
        out.write(wav16(samples))
        out.write("\r\n--$boundary--\r\n".toByteArray())

        val base = Server.normalizeUrl(server.url)
        val path = if (base.endsWith("/audio/transcriptions")) "" else if (base.endsWith("/v1")) "/audio/transcriptions" else "/v1/audio/transcriptions"
        val response = post(server, path, out.toByteArray(), "multipart/form-data; boundary=$boundary")
        return JSONObject(response).optString("text")
    }

    private fun get(server: Server, path: String): String = request(server, path, "GET", null, null, 15_000)

    private fun post(
        server: Server, path: String, body: ByteArray, contentType: String,
        readTimeoutMs: Int = TRANSCRIBE_TIMEOUT_MS,
    ): String = request(server, path, "POST", body, contentType, readTimeoutMs)

    private fun request(
        server: Server, path: String, method: String, body: ByteArray?, contentType: String?, readTimeoutMs: Int,
    ): String {
        val conn = URL(Server.normalizeUrl(server.url) + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = readTimeoutMs
            if (server.token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${server.token.trim()}")
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", contentType)
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw TranscriptionException(explainError(code, text))
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun explainError(code: Int, body: String): String {
        val o = runCatching { JSONObject(body) }.getOrNull()
        val reason = o?.optString("reason").orEmpty()
        val message = o?.optJSONObject("error")?.optString("message").orEmpty()
        return when {
            code == 401 || reason == "invalid_credential" || reason == "missing_credential" ->
                "token rejected (HTTP $code). Issue a new one with pair-t3.sh."
            reason == "scope_not_granted" -> "token lacks the orchestration:operate scope"
            reason == "speech_busy" -> "busy (a model is downloading or another recording is running)"
            reason == "speech_unavailable" -> "speech is not available on that machine"
            reason == "invalid_audio" -> "the server rejected the audio"
            code == 404 -> "no speech endpoint here (HTTP 404). Is this the right URL and server type?"
            message.isNotEmpty() -> "HTTP $code: $message"
            else -> "HTTP $code ${body.take(200)}"
        }
    }

    companion object {
        /**
         * The cleanup model now and then answers with JSON such as {"transcription": "..."}, or
         * wraps its answer in a ```json fence. Pull the string out so the JSON never gets typed.
         */
        fun unwrapModelJson(raw: String): String {
            var t = raw.trim()
            if (t.startsWith("```")) {
                t = t.removePrefix("```").removePrefix("json").removeSuffix("```").trim()
            }
            if (!(t.startsWith("{") && t.endsWith("}"))) return t
            val o = runCatching { JSONObject(t) }.getOrNull() ?: return t
            for (key in listOf("text", "transcription", "transcript", "cleaned", "output", "result")) {
                val v = o.opt(key)
                if (v is String) return v.trim()
            }
            if (o.length() == 1) {
                val v = o.opt(o.keys().next())
                if (v is String) return v.trim()
            }
            return t
        }

        const val CONNECT_TIMEOUT_MS = 2_500
        const val TRANSCRIBE_TIMEOUT_MS = 90_000
        const val CLEANUP_TIMEOUT_MS = 30_000

        fun describe(e: Throwable): String = when (e) {
            is TranscriptionException -> e.message ?: "failed"
            is ConnectException, is NoRouteToHostException -> "unreachable"
            is SocketTimeoutException -> "timed out"
            is UnknownHostException -> "unknown host"
            else -> e.message ?: e.javaClass.simpleName
        }

        private fun wordsJson(words: List<CustomWord>): JSONArray {
            val arr = JSONArray()
            for (w in words) arr.put(JSONObject().put("term", w.term).put("aliases", JSONArray(w.aliases)))
            return arr
        }

        /** 16-bit PCM WAV, for servers that do not take raw float audio. */
        fun wav16(samples: FloatArray): ByteArray {
            val dataLen = samples.size * 2
            val b = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
            b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                .putInt(Recorder.SAMPLE_RATE).putInt(Recorder.SAMPLE_RATE * 2).putShort(2).putShort(16)
            b.put("data".toByteArray()).putInt(dataLen)
            for (s in samples) b.putShort((s.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
            return b.array()
        }
    }
}
