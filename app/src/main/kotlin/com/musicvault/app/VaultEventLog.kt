package com.musicvault.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Una riga del log eventi mostrato nella home. */
data class VaultLogEntry(
    val time: String,
    val message: String
)

/**
 * Log eventi del plugin.
 *
 * Prima era un broadcast locale (`ACTION_LOCAL_EVENT`) ricevuto solo mentre la
 * MainActivity era in primo piano: aprendo l'app durante un salvataggio si perdeva
 * l'evento di avvio. Ora il log vive in questo singleton (stesso processo del
 * VaultService) e viene persistito su SharedPreferences, quindi:
 *  - il servizio scrive l'evento "Salvataggio in corso" appena parte il job;
 *  - la home lo vede anche se viene aperta dopo (storia recente);
 *  - la storia sopravvive al riavvio dell'app (ultime [MAX_ENTRIES] righe).
 */
object VaultEventLog {

    private const val PREFS_NAME = "musicvault_event_log"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 60

    // Separatori non stampabili: i messaggi non possono contenerli.
    private const val ROW_SEPARATOR = '\u001E'
    private const val FIELD_SEPARATOR = '\u001F'

    private val _entries = MutableStateFlow<List<VaultLogEntry>>(emptyList())
    val entries: StateFlow<List<VaultLogEntry>> = _entries.asStateFlow()

    @Volatile
    private var loaded = false

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Carica la storia salvata (idempotente). */
    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        val raw = prefs(context).getString(KEY_ENTRIES, null).orEmpty()
        _entries.value = raw.split(ROW_SEPARATOR)
            .mapNotNull { row ->
                val fields = row.split(FIELD_SEPARATOR, limit = 2)
                if (fields.size == 2 && fields[0].isNotBlank() && fields[1].isNotBlank()) {
                    VaultLogEntry(time = fields[0], message = fields[1])
                } else null
            }
            .take(MAX_ENTRIES)
    }

    /** Aggiunge una riga (in cima) con timestamp corrente e la persiste. */
    @Synchronized
    fun append(context: Context, message: String) {
        ensureLoaded(context)
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val clean = message
            .replace(ROW_SEPARATOR, ' ')
            .replace(FIELD_SEPARATOR, ' ')
            .replace('\n', ' ')
            .trim()
        if (clean.isEmpty()) return

        val updated = (listOf(VaultLogEntry(time, clean)) + _entries.value).take(MAX_ENTRIES)
        _entries.value = updated
        persist(context, updated)
    }

    /** Svuota il log (storia inclusa). */
    @Synchronized
    fun clear(context: Context) {
        ensureLoaded(context)
        _entries.value = emptyList()
        prefs(context).edit().remove(KEY_ENTRIES).apply()
    }

    private fun persist(context: Context, list: List<VaultLogEntry>) {
        val raw = list.joinToString(ROW_SEPARATOR.toString()) { entry ->
            "${entry.time}$FIELD_SEPARATOR${entry.message}"
        }
        prefs(context).edit().putString(KEY_ENTRIES, raw).apply()
    }
}
