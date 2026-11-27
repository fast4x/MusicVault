package com.musicvault.app

import android.content.Context

/**
 * Impostazioni locali del plugin: tutta la configurazione vive QUI,
 * non nell'app host (che si limita a mostrare il flag di attivazione).
 *
 * Attualmente l'unica impostazione e' il formato di output richiesto al
 * motore yt-dlp: Audio (bestaudio/best) oppure Video (best[ext=mp4]/best).
 */
object VaultPrefs {

    private const val PREFS_NAME = "musicvault"
    private const val KEY_FORMAT = "format"

    const val FORMAT_AUDIO = "audio"
    const val FORMAT_VIDEO = "video"

    /** Formato corrente (default Audio, come il comportamento storico). */
    fun format(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_FORMAT, FORMAT_AUDIO) ?: FORMAT_AUDIO

    fun setFormat(context: Context, value: String) {
        val safe = if (value == FORMAT_VIDEO) FORMAT_VIDEO else FORMAT_AUDIO
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_FORMAT, safe).apply()
    }
}
