package com.musicvault.app

/**
 * Costanti del protocollo "MusicVault" v1.
 *
 * Duplicato volutamente dall'app host (che lo dichiara come VaultPluginContract):
 * le due app sono progetti separati e la specifica di riferimento e' il PROTOCOL.md.
 * NON cambiare i valori stringa senza incrementare PROTOCOL_VERSION e aggiornare
 * entrambi i lati.
 *
 * Nota: il formato di output (audio|video) NON fa parte della richiesta: e'
 * configurazione locale di questa app (VaultPrefs + UI in MainActivity).
 */
object VaultProtocol {

    const val PROTOCOL_VERSION = 1
    const val MIN_PROTOCOL_VERSION = 1

    // request_id: UUID generato dall'host, restituito identico in OGNI esito.
    // Gli host moderni lo usano come token di correlazione/anticheat:
    // gli esiti con un request_id non più pendente vengono scartati. Il plugin
    // deve quindi:
    //  - echoarlo in RESULT_STARTED/PROGRESS/COMPLETED/FAILED;
    //  - inviare RESULT_FAILED anche quando rifiuta una richiesta (altrimenti
    //    l'host resta in stato QUEUED).
    //
    // delivery: gli host attuali inviano SEMPRE "handoff" (file consegnato via
    // FileProvider e importato dall'host). "direct" resta supportato come
    // compatibilità legacy e degrada a handoff se la cartella non è scrivibile.

    // App host -> plugin
    const val ACTION_ENQUEUE = "com.musicvault.action.ENQUEUE"
    const val ACTION_CANCEL  = "com.musicvault.action.CANCEL"

    // Plugin -> app host
    const val ACTION_RESULT_STARTED   = "com.musicvault.action.RESULT_STARTED"
    const val ACTION_RESULT_PROGRESS  = "com.musicvault.action.RESULT_PROGRESS"
    const val ACTION_RESULT_COMPLETED = "com.musicvault.action.RESULT_COMPLETED"
    const val ACTION_RESULT_FAILED    = "com.musicvault.action.RESULT_FAILED"

    // Extra comuni
    const val EXTRA_PROTOCOL_VERSION = "protocol_version"
    const val EXTRA_REQUEST_ID = "request_id"
    const val EXTRA_SONG_ID = "song_id"
    const val EXTRA_CALLBACK_PACKAGE = "callback_package"

    // Extra richiesta
    const val EXTRA_URL = "url"
    const val EXTRA_TITLE = "title"
    const val EXTRA_ARTIST = "artist"
    const val EXTRA_TARGET_DIR = "target_dir"
    const val EXTRA_TARGET_URI = "target_uri"
    const val EXTRA_DELIVERY = "delivery"
    const val DELIVERY_DIRECT = "direct"
    const val DELIVERY_HANDOFF = "handoff"

    // Extra risposta
    const val EXTRA_FILE_NAME = "file_name"
    const val EXTRA_THUMBNAIL_FILE_NAME = "thumbnail_file_name"
    const val EXTRA_FILE_URI = "file_uri"
    const val EXTRA_THUMBNAIL_URI = "thumbnail_uri"
    const val EXTRA_RESULT_TITLE = "result_title"
    const val EXTRA_RESULT_ARTIST = "result_artist"
    const val EXTRA_DURATION_SECONDS = "duration_seconds"
    const val EXTRA_FILE_PATH = "file_path"
    const val EXTRA_ERROR_MESSAGE = "error_message"
    const val EXTRA_PROGRESS = "progress"
}
