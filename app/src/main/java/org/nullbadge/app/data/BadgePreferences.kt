package org.nullbadge.app.data

import android.content.Context
import org.nullbadge.app.media.FitMode
import org.nullbadge.app.media.QualityTier

data class RememberedBadge(
    val address: String,
    val name: String
)

class BadgePreferences(context: Context) {
    private val prefs = context.getSharedPreferences("nullbadge_prefs", Context.MODE_PRIVATE)

    fun getRememberedBadge(): RememberedBadge? {
        val addr = prefs.getString(KEY_LAST_MAC, null) ?: return null
        val name = prefs.getString(KEY_LAST_NAME, "Smart Badge") ?: "Smart Badge"
        return RememberedBadge(addr, name)
    }

    fun saveRememberedBadge(address: String, name: String) {
        prefs.edit()
            .putString(KEY_LAST_MAC, address)
            .putString(KEY_LAST_NAME, name.ifBlank { "Smart Badge" })
            .apply()
    }

    fun clearRememberedBadge() {
        prefs.edit().remove(KEY_LAST_MAC).remove(KEY_LAST_NAME).apply()
    }

    fun getDefaultFps(): Int = prefs.getInt(KEY_FPS, 12)
    fun setDefaultFps(fps: Int) = prefs.edit().putInt(KEY_FPS, fps).apply()

    fun getDefaultQuality(): QualityTier =
        QualityTier.entries.getOrNull(prefs.getInt(KEY_QUALITY, 1)) ?: QualityTier.MEDIUM

    fun setDefaultQuality(q: QualityTier) = prefs.edit().putInt(KEY_QUALITY, q.ordinal).apply()

    fun getDefaultFitMode(): FitMode =
        FitMode.entries.getOrNull(prefs.getInt(KEY_FIT_MODE, 0)) ?: FitMode.CROP

    fun setDefaultFitMode(mode: FitMode) = prefs.edit().putInt(KEY_FIT_MODE, mode.ordinal).apply()

    fun getIncludeSilentAudio(): Boolean = prefs.getBoolean(KEY_SILENT_AUDIO, true)
    fun setIncludeSilentAudio(enabled: Boolean) = prefs.edit().putBoolean(KEY_SILENT_AUDIO, enabled).apply()

    fun getBoostContrast(): Boolean = prefs.getBoolean(KEY_BOOST_CONTRAST, true)
    fun setBoostContrast(enabled: Boolean) = prefs.edit().putBoolean(KEY_BOOST_CONTRAST, enabled).apply()

    companion object {
        private const val KEY_LAST_MAC = "last_mac"
        private const val KEY_LAST_NAME = "last_name"
        private const val KEY_FPS = "default_fps"
        private const val KEY_QUALITY = "default_quality"
        private const val KEY_FIT_MODE = "default_fit_mode"
        private const val KEY_SILENT_AUDIO = "default_silent_audio"
        private const val KEY_BOOST_CONTRAST = "default_boost_contrast"
    }
}
