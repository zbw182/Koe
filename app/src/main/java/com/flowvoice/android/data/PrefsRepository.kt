package com.flowvoice.android.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class HistoryEntry(
    val timestampMs: Long,
    val appName: String,
    val action: String,
    val text: String
)

class PrefsRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var modelName: String
        get() = prefs.getString(KEY_MODEL_NAME, DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(value) = prefs.edit().putString(KEY_MODEL_NAME, value.trim().ifEmpty { DEFAULT_MODEL }).apply()

    var overlayAlwaysVisible: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY_ALWAYS_VISIBLE, false)
        set(value) = prefs.edit().putBoolean(KEY_OVERLAY_ALWAYS_VISIBLE, value).apply()

    var volumeKeyTriggerEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOLUME_KEY_TRIGGER, true)
        set(value) = prefs.edit().putBoolean(KEY_VOLUME_KEY_TRIGGER, value).apply()

    var screenContextEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_CONTEXT, true)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_CONTEXT, value).apply()

    var autoCommandModeEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_COMMAND_MODE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_COMMAND_MODE, value).apply()

    var customStylePrompt: String
        get() = prefs.getString(KEY_CUSTOM_STYLE_PROMPT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_STYLE_PROMPT, value.trim()).apply()

    var pillX: Int
        get() = prefs.getInt(KEY_PILL_X, Int.MIN_VALUE)
        set(value) = prefs.edit().putInt(KEY_PILL_X, value).apply()

    var pillY: Int
        get() = prefs.getInt(KEY_PILL_Y, Int.MIN_VALUE)
        set(value) = prefs.edit().putInt(KEY_PILL_Y, value).apply()

    fun getCustomDictionary(): List<String> {
        val raw = prefs.getString(KEY_CUSTOM_DICTIONARY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.getString(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setCustomDictionary(words: List<String>) {
        val cleaned = words.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val arr = JSONArray()
        cleaned.forEach { arr.put(it) }
        prefs.edit().putString(KEY_CUSTOM_DICTIONARY, arr.toString()).apply()
    }

    fun addDictionaryWord(word: String): List<String> {
        val trimmed = word.trim()
        if (trimmed.isEmpty()) return getCustomDictionary()
        val updated = (getCustomDictionary() + trimmed).distinct()
        setCustomDictionary(updated)
        return updated
    }

    fun removeDictionaryWord(word: String): List<String> {
        val updated = getCustomDictionary().filterNot { it == word }
        setCustomDictionary(updated)
        return updated
    }

    fun getHistory(): List<HistoryEntry> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        HistoryEntry(
                            timestampMs = obj.optLong("timestampMs", 0L),
                            appName = obj.optString("appName", ""),
                            action = obj.optString("action", "append"),
                            text = obj.optString("text", "")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addHistoryEntry(entry: HistoryEntry) {
        val updated = (listOf(entry) + getHistory()).take(MAX_HISTORY)
        val arr = JSONArray()
        updated.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("timestampMs", item.timestampMs)
                    put("appName", item.appName)
                    put("action", item.action)
                    put("text", item.text)
                }
            )
        }
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    fun clearHistory() {
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    companion object {
        private const val PREFS_NAME = "flowvoice_prefs"
        const val DEFAULT_MODEL = "gemini-3.8-flash"
        private const val MAX_HISTORY = 25

        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL_NAME = "model_name"
        private const val KEY_OVERLAY_ALWAYS_VISIBLE = "overlay_always_visible"
        private const val KEY_VOLUME_KEY_TRIGGER = "volume_key_trigger"
        private const val KEY_SCREEN_CONTEXT = "screen_context"
        private const val KEY_AUTO_COMMAND_MODE = "auto_command_mode"
        private const val KEY_CUSTOM_STYLE_PROMPT = "custom_style_prompt"
        private const val KEY_CUSTOM_DICTIONARY = "custom_dictionary"
        private const val KEY_HISTORY = "history"
        private const val KEY_PILL_X = "pill_x"
        private const val KEY_PILL_Y = "pill_y"
    }
}
