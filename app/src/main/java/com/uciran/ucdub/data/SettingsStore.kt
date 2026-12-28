package com.uciran.ucdub.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

/**
 * App settings. API keys live in the app's private storage (not readable by other apps,
 * and not included in backups because allowBackup is false).
 */
class SettingsStore(context: Context) {
    private val plain: SharedPreferences =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val secure: SharedPreferences =
        context.getSharedPreferences("keys", Context.MODE_PRIVATE)

    /** Gemini API keys, used in order. A key that hits its limit is skipped automatically. */
    var geminiKeys: List<String>
        get() {
            val raw = secure.getString("gemini_keys", null)
            if (raw != null) {
                return runCatching {
                    val arr = JSONArray(raw)
                    (0 until arr.length()).map { arr.getString(it) }
                }.getOrDefault(emptyList())
            }
            // Older versions stored a single key.
            val legacy = secure.getString("api_key", "").orEmpty()
            return if (legacy.isNotBlank()) listOf(legacy) else emptyList()
        }
        set(value) {
            val clean = value.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            secure.edit()
                .putString("gemini_keys", JSONArray(clean).toString())
                .remove("api_key")
                .apply()
        }

    var targetLanguage: String
        get() = plain.getString("target_lang", "ar") ?: "ar"
        set(value) = plain.edit().putString("target_lang", value).apply()

    /** Languages whose speech stays as the original: not dubbed and not subtitled. Empty by default: everything is translated. */
    var keepLanguages: Set<String>
        get() = plain.getStringSet("keep_langs_v2", emptySet())?.toSet() ?: emptySet()
        set(value) = plain.edit().putStringSet("keep_langs_v2", value.toSet()).apply()

    /** Silences the dubbed voice. Subtitles and translation keep working. */
    var dubMuted: Boolean
        get() = plain.getBoolean("dub_muted", false)
        set(value) = plain.edit().putBoolean("dub_muted", value).apply()

    /** "female", "male" or "both" (both = the voice follows each speaker). */
    var dubVoice: String
        get() = plain.getString("dub_voice", "both") ?: "both"
        set(value) = plain.edit().putString("dub_voice", value).apply()

    /** How the dub should sound, in the user's words. */
    var dubStyle: String
        get() = plain.getString("dub_style", "").orEmpty()
        set(value) = plain.edit().putString("dub_style", value).apply()

    /** true = the original 3.5 model, false = the new one (voice choice and style). */
    var useOldModel: Boolean
        get() = plain.getBoolean("old_model", true)
        set(value) = plain.edit().putBoolean("old_model", value).apply()

    var output: OutputMode
        get() = runCatching {
            OutputMode.valueOf(plain.getString("output", OutputMode.BOTH.name) ?: OutputMode.BOTH.name)
        }.getOrDefault(OutputMode.BOTH)
        set(value) = plain.edit().putString("output", value.name).apply()

}
