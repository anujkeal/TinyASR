package com.tinyasr.flow.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class FlowTone(val label: String) {
    AUTO("Auto"),
    CLEAN("Clean"),
    CASUAL("Casual"),
    FORMAL("Formal"),
    RAW("Raw")
}

data class DictionaryEntry(
    val id: String,
    val word: String,
    val spokenAs: String = ""
)

data class SnippetEntry(
    val id: String,
    val trigger: String,
    val expansion: String
)

data class DictationRecord(
    val id: String,
    val timestampMs: Long,
    val rawText: String,
    val cleanedText: String,
    val targetApp: String,
    val tone: String,
    val durationMs: Long,
    val wordCount: Int
)

class FlowPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("wispr_flow_prefs", Context.MODE_PRIVATE)

    var removeFillers: Boolean
        get() = prefs.getBoolean("remove_fillers", true)
        set(v) = prefs.edit().putBoolean("remove_fillers", v).apply()

    var selfCorrections: Boolean
        get() = prefs.getBoolean("self_corrections", true)
        set(v) = prefs.edit().putBoolean("self_corrections", v).apply()

    var spokenFormatting: Boolean
        get() = prefs.getBoolean("spoken_formatting", true)
        set(v) = prefs.edit().putBoolean("spoken_formatting", v).apply()

    var holdToTalk: Boolean
        get() = prefs.getBoolean("hold_to_talk", false)
        set(v) = prefs.edit().putBoolean("hold_to_talk", v).apply()

    var floatingPillEnabled: Boolean
        get() = prefs.getBoolean("floating_pill_enabled", false)
        set(v) = prefs.edit().putBoolean("floating_pill_enabled", v).apply()

    var tone: FlowTone
        get() = runCatching {
            FlowTone.valueOf(prefs.getString("flow_tone", FlowTone.AUTO.name) ?: FlowTone.AUTO.name)
        }.getOrDefault(FlowTone.AUTO)
        set(v) = prefs.edit().putString("flow_tone", v.name).apply()

    var totalWords: Long
        get() = prefs.getLong("total_words", 0L)
        private set(v) = prefs.edit().putLong("total_words", v).apply()

    var totalSessions: Int
        get() = prefs.getInt("total_sessions", 0)
        private set(v) = prefs.edit().putInt("total_sessions", v).apply()

    fun getDictionary(): List<DictionaryEntry> {
        val raw = prefs.getString("dictionary_json", null) ?: return defaultDictionary()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                DictionaryEntry(
                    id = o.getString("id"),
                    word = o.getString("word"),
                    spokenAs = o.optString("spokenAs", "")
                )
            }
        }.getOrElse { defaultDictionary() }
    }

    fun saveDictionary(entries: List<DictionaryEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("word", e.word)
                put("spokenAs", e.spokenAs)
            })
        }
        prefs.edit().putString("dictionary_json", arr.toString()).apply()
    }

    fun getSnippets(): List<SnippetEntry> {
        val raw = prefs.getString("snippets_json", null) ?: return defaultSnippets()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                SnippetEntry(
                    id = o.getString("id"),
                    trigger = o.getString("trigger"),
                    expansion = o.getString("expansion")
                )
            }
        }.getOrElse { defaultSnippets() }
    }

    fun saveSnippets(entries: List<SnippetEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("trigger", e.trigger)
                put("expansion", e.expansion)
            })
        }
        prefs.edit().putString("snippets_json", arr.toString()).apply()
    }

    fun getHistory(): List<DictationRecord> {
        val raw = prefs.getString("history_json", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                DictationRecord(
                    id = o.getString("id"),
                    timestampMs = o.getLong("ts"),
                    rawText = o.getString("raw"),
                    cleanedText = o.getString("cleaned"),
                    targetApp = o.optString("app", "App"),
                    tone = o.optString("tone", "Auto"),
                    durationMs = o.optLong("dur", 0L),
                    wordCount = o.optInt("wc", 0)
                )
            }
        }.getOrDefault(emptyList())
    }

    fun recordDictation(
        rawText: String,
        cleanedText: String,
        targetApp: String,
        tone: FlowTone,
        durationMs: Long
    ) {
        if (cleanedText.isBlank()) return
        val wc = cleanedText.trim().split(Regex("\\s+")).size
        totalWords += wc
        totalSessions += 1

        val current = getHistory().toMutableList()
        current.add(
            0,
            DictationRecord(
                id = "${System.currentTimeMillis()}_${current.size}",
                timestampMs = System.currentTimeMillis(),
                rawText = rawText,
                cleanedText = cleanedText,
                targetApp = targetApp,
                tone = tone.label,
                durationMs = durationMs,
                wordCount = wc
            )
        )
        val trimmed = current.take(100)
        val arr = JSONArray()
        trimmed.forEach { r ->
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("ts", r.timestampMs)
                put("raw", r.rawText)
                put("cleaned", r.cleanedText)
                put("app", r.targetApp)
                put("tone", r.tone)
                put("dur", r.durationMs)
                put("wc", r.wordCount)
            })
        }
        prefs.edit().putString("history_json", arr.toString()).apply()
    }

    fun clearHistory() {
        prefs.edit().remove("history_json").apply()
    }

    private fun defaultDictionary() = listOf(
        DictionaryEntry("1", "TinyASR", "tiny a s r"),
        DictionaryEntry("2", "Wispr Flow", "whisper flow")
    )

    private fun defaultSnippets() = listOf(
        SnippetEntry("1", "my email", "you@example.com"),
        SnippetEntry("2", "on my way", "Hey, I'm on my way! Will be there shortly.")
    )
}
