package dev.relaydictate

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ServerKind(val label: String) {
    T3("T3 Code"),
    OPENAI("OpenAI-compatible"),
}

data class Server(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val kind: ServerKind = ServerKind.T3,
    val token: String = "",
    /** Only used by OpenAI-compatible servers, e.g. "whisper-1" or "whisper-large-v3-turbo". */
    val model: String = "",
    val enabled: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("url", url).put("kind", kind.name)
        .put("token", token).put("model", model).put("enabled", enabled)

    companion object {
        fun fromJson(o: JSONObject) = Server(
            id = o.optString("id").ifEmpty { UUID.randomUUID().toString() },
            name = o.optString("name"),
            url = o.optString("url"),
            kind = runCatching { ServerKind.valueOf(o.optString("kind")) }.getOrDefault(ServerKind.T3),
            token = o.optString("token"),
            model = o.optString("model"),
            enabled = o.optBoolean("enabled", true),
        )

        /** Adds a scheme when missing and drops trailing slashes. */
        fun normalizeUrl(raw: String): String {
            var u = raw.trim()
            if (u.isEmpty()) return u
            if (!u.contains("://")) u = "http://$u"
            return u.trimEnd('/')
        }
    }
}

/** One dictionary entry: the spelling to output and what the recogniser may hear instead. */
data class CustomWord(val term: String, val aliases: List<String>)

class Settings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var servers: List<Server>
        get() {
            val raw = prefs.getString("servers", null) ?: return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                List(arr.length()) { Server.fromJson(arr.getJSONObject(it)) }
            }.getOrDefault(emptyList())
        }
        set(value) {
            val arr = JSONArray()
            value.forEach { arr.put(it.toJson()) }
            prefs.edit().putString("servers", arr.toString()).apply()
        }

    var cleanup: Boolean
        get() = prefs.getBoolean("cleanup", true)
        set(v) = prefs.edit().putBoolean("cleanup", v).apply()

    var removeFillers: Boolean
        get() = prefs.getBoolean("removeFillers", true)
        set(v) = prefs.edit().putBoolean("removeFillers", v).apply()

    /** Sends the text already in the field to the cleanup model so it can resolve names and context. */
    var sendContext: Boolean
        get() = prefs.getBoolean("sendContext", true)
        set(v) = prefs.edit().putBoolean("sendContext", v).apply()

    var language: String
        get() = prefs.getString("language", "en") ?: "en"
        set(v) = prefs.edit().putString("language", v).apply()

    var customPrompt: String
        get() = prefs.getString("customPrompt", "") ?: ""
        set(v) = prefs.edit().putString("customPrompt", v).apply()

    /** Raw dictionary text: one entry per line, "Term" or "Term: alias one, alias two". */
    var customWordsText: String
        get() = prefs.getString("customWords", "") ?: ""
        set(v) = prefs.edit().putString("customWords", v).apply()

    /** "auto": set the field's text, paste if the app refuses. "paste": always paste. */
    var insertMode: String
        get() = prefs.getString("insertMode", "auto") ?: "auto"
        set(v) = prefs.edit().putString("insertMode", v).apply()

    /** "keyboard": show the bubble only while a keyboard is open. "always": always show it. */
    var bubbleMode: String
        get() = prefs.getString("bubbleMode", "keyboard") ?: "keyboard"
        set(v) = prefs.edit().putString("bubbleMode", v).apply()

    /** Which screen edge the bubble rests against. */
    var bubbleRight: Boolean
        get() = prefs.getBoolean("bubbleRight", true)
        set(v) = prefs.edit().putBoolean("bubbleRight", v).apply()

    var bubbleY: Int
        get() = prefs.getInt("bubbleY", -1)
        set(v) = prefs.edit().putInt("bubbleY", v).apply()

    /** Wall-clock millis until which the idle bubble stays hidden. 0 means not snoozed. */
    var snoozeUntil: Long
        get() = prefs.getLong("snoozeUntil", 0L)
        set(v) = prefs.edit().putLong("snoozeUntil", v).apply()

    val snoozed: Boolean get() = snoozeUntil > System.currentTimeMillis()

    val customWords: List<CustomWord> get() = parseCustomWords(customWordsText)

    fun registerListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(l)

    fun unregisterListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(l)

    companion object {
        /**
         * T3 rejects the whole request if any spelling repeats (case-insensitively), is empty or is
         * longer than 50 characters, so invalid entries are dropped here instead of failing dictation.
         */
        fun parseCustomWords(text: String): List<CustomWord> {
            val seen = HashSet<String>()
            val out = ArrayList<CustomWord>()
            fun key(s: String) = s.trim().lowercase()
            for (line in text.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val term = trimmed.substringBefore(':').trim()
                if (term.isEmpty() || term.length > 50 || key(term) in seen) continue
                val aliases = if (':' in trimmed) {
                    trimmed.substringAfter(':').split(',').map { it.trim() }
                        .filter { it.isNotEmpty() && it.length <= 50 }
                        .distinctBy { key(it) }
                        .filter { key(it) != key(term) && key(it) !in seen }
                        .take(8)
                } else emptyList()
                seen += key(term)
                aliases.forEach { seen += key(it) }
                out += CustomWord(term, aliases)
                if (out.size == 100) break
            }
            return out
        }
    }
}
