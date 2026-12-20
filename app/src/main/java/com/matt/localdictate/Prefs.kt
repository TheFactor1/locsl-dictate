package com.matt.localdictate

import android.content.Context
import androidx.core.content.edit

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var whisperModel: String
        get() = sp.getString("whisper_model", "small.en") ?: "small.en"
        set(v) = sp.edit { putString("whisper_model", v) }

    var llmModel: String
        get() = sp.getString("llm_model", "qwen2.5-1.5b") ?: "qwen2.5-1.5b"
        set(v) = sp.edit { putString("llm_model", v) }

    /** Run the language-model cleanup pass after Whisper. */
    var cleanupEnabled: Boolean
        get() = sp.getBoolean("cleanup", true)
        set(v) = sp.edit { putBoolean("cleanup", v) }

    /** Whisper language code ("en", "es", ...) or "auto". English-only models ignore this. */
    var language: String
        get() = sp.getString("language", "en") ?: "en"
        set(v) = sp.edit { putString("language", v) }

    /** 1 = greedy (fast). 3-5 = beam search (a bit more accurate, slower). */
    var beamSize: Int
        get() = sp.getInt("beam", 1)
        set(v) = sp.edit { putInt("beam", v) }

    /** Words Whisper and the cleanup model should spell exactly this way. One per line. */
    var vocabulary: String
        get() = sp.getString("vocab", DEFAULT_VOCAB) ?: DEFAULT_VOCAB
        set(v) = sp.edit { putString("vocab", v) }

    val vocabList: List<String>
        get() = vocabulary.lines().map { it.trim() }.filter { it.isNotEmpty() }

    /** Haptic tick when recording starts/stops. */
    var haptics: Boolean
        get() = sp.getBoolean("haptics", true)
        set(v) = sp.edit { putBoolean("haptics", v) }

    companion object {
        const val DEFAULT_VOCAB = "Jellyfin\nJellyseerr\nSonarr\nRadarr\nProwlarr\nDocker\nTailscale\nIMAX"
    }
}
