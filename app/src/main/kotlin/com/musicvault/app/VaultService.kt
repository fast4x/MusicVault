package com.musicvault.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Service esportato che implementa il protocollo "MusicVault" v1.
 *
 *   host -> ACTION_ENQUEUE (startForegroundService esplicito): accoda il job
 *   host -> ACTION_CANCEL  (startService esplicito): annulla coda/lavoro
 *   plugin -> RESULT_*     (broadcast espliciti verso callback_package)
 *
 * La coda e' seriale (un lavoro per volta) per non saturare rete/disco.
 * L'annullamento non interrompe la chiamata yt-dlp (non interrompibile da
 * Kotlin): il lavoro viene lasciato finire, i file prodotti eliminati e
 * NESSUN esito viene notificato all'app host.
 *
 * La configurazione (formato audio/video) e' locale a questa app: VaultPrefs.
 */
class VaultService : Service() {

    data class VaultJob(
        val requestId: String,
        val songId: String,
        val url: String,
        val title: String,
        val deliveryHint: String,
        val targetDir: String,
        val targetUri: String,
        val callbackPackage: String
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ConcurrentLinkedQueue<VaultJob>()

    /**
     * requestId attivi per songId.
     *
     * Un CANCEL rimuove l'intero set: i job già in corso per quel brano non
     * devono più notificare esiti (nemmeno se yt-dlp non è interrompibile).
     * Un nuovo ENQUEUE crea un nuovo set: il vecchio requestId non è più
     * "attivo" e il suo eventuale COMPLETED tardivo viene scartato, anche se
     * l'host non li correlasse tramite request_id.
     */
    private val activeRequests =
        java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    private val processing = AtomicBoolean(false)

    private var notificationManager: NotificationManager? = null

    // ---------------------------------------------------------------------
    // Ciclo di vita
    // ---------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        // Job rimasti attivi da un processo precedente: il servizio non è
        // sticky, quindi il lavoro è andato perso. Notifichiamo FAILED: l'host
        // ha la richiesta persistita e può far riprovare l'utente.
        reconcileOrphanJobs()
        // I file consegnati in handoff sono solo una copia temporanea: l'host
        // importa subito. Senza pulizia resterebbero per sempre in filesDir.
        pruneHandoffDir()
        // Avvio protetto del runtime Python: se fallisce i lavori andranno
        // in errore con messaggio leggibile, senza crash del processo.
        val err = PythonEngine.safeStart(this)
        if (err != null) Log.e(TAG, "onCreate: $err")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            VaultProtocol.ACTION_ENQUEUE -> {
                when (val parsed = parseRequestIntent(intent)) {
                    is ParseResult.Rejected -> {
                        Log.e(TAG, "intent ENQUEUE invalido: ${parsed.reason}")
                        // L'host ha già scritto lo stato QUEUED: senza un esito
                        // il brano resterebbe "in coda" per sempre.
                        notifyRejectedRequest(intent, parsed.reason)
                        // Contratto startForegroundService: va comunque chiamato
                        // startForeground, anche se la richiesta viene scartata.
                        startInForeground(null)
                        stopSelfIfIdle()
                        return START_NOT_STICKY
                    }
                    is ParseResult.Ok -> {
                        val job = parsed.job
                        Log.i(TAG, "ENQUEUE ${job.songId} (${job.deliveryHint}) da ${job.callbackPackage}")

                        // Obbligatorio dopo startForegroundService: entro 5s
                        startInForeground(job)

                        queue.add(job)
                        activeRequests
                            .getOrPut(job.songId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
                            .add(job.requestId)
                        persistActiveJob(job)
                        notifyLocal(getString(R.string.local_event_queued, job.songId))
                        ensureProcessing()
                    }
                }
            }

            VaultProtocol.ACTION_CANCEL -> {
                val songId = intent.getStringExtra(VaultProtocol.EXTRA_SONG_ID).orEmpty()
                if (songId.isNotBlank()) {
                    Log.i(TAG, "CANCEL $songId")
                    // Invalida TUTTI i requestId del brano (coda + eventuale
                    // lavoro in corso): nessun esito verrà più notificato.
                    activeRequests.remove(songId)?.forEach { forgetActiveJob(it) }
                    queue.removeAll { it.songId == songId }
                    notifyLocal(getString(R.string.local_event_cancelled, songId))
                }
                stopSelfIfIdle()
            }

            else -> {
                Log.w(TAG, "azione ignota: ${intent?.action}")
                stopSelfIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        // Il servizio può essere ricreato nello stesso processo: fermiamo i
        // coroutine così non restano job "zombie" fuori dal ciclo di vita.
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    // ---------------------------------------------------------------------
    // Parsing e validazione della richiesta
    // ---------------------------------------------------------------------

    private sealed class ParseResult {
        data class Ok(val job: VaultJob) : ParseResult()
        data class Rejected(val reason: String) : ParseResult()
    }

    private fun parseRequestIntent(intent: Intent): ParseResult {
        val version = intent.getIntExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, 0)
        val requestId = intent.getStringExtra(VaultProtocol.EXTRA_REQUEST_ID).orEmpty()
        val songId = intent.getStringExtra(VaultProtocol.EXTRA_SONG_ID).orEmpty()
        val url = intent.getStringExtra(VaultProtocol.EXTRA_URL).orEmpty()
        val callbackPackage = intent.getStringExtra(VaultProtocol.EXTRA_CALLBACK_PACKAGE).orEmpty()

        if (version < VaultProtocol.MIN_PROTOCOL_VERSION) {
            return ParseResult.Rejected("protocollo non supportato v$version")
        }
        if (requestId.isBlank() || songId.isBlank() || callbackPackage.isBlank()) {
            return ParseResult.Rejected("request_id/song_id/callback_package mancanti")
        }
        // Consenti solo URL https (YouTube & simili): il service e' esportato.
        if (!url.startsWith("https://", ignoreCase = true)) {
            return ParseResult.Rejected("url non https")
        }

        return ParseResult.Ok(
            VaultJob(
                requestId = requestId,
                songId = songId,
                url = url,
                title = intent.getStringExtra(VaultProtocol.EXTRA_TITLE).orEmpty(),
                // `direct` resta supportato come compatibilità legacy (non
                // sollecitato: l'app non chiede più "Tutti i file"). Gli host
                // attuali inviano SEMPRE `handoff`.
                deliveryHint = intent.getStringExtra(VaultProtocol.EXTRA_DELIVERY)
                    ?: VaultProtocol.DELIVERY_DIRECT,
                targetDir = intent.getStringExtra(VaultProtocol.EXTRA_TARGET_DIR).orEmpty(),
                targetUri = intent.getStringExtra(VaultProtocol.EXTRA_TARGET_URI).orEmpty(),
                callbackPackage = callbackPackage
            )
        )
    }

    /**
     * Notifica FAILED per una richiesta rifiutata, se l'intent contiene i dati
     * minimi per rispondere. Evita che l'host resti in stato QUEUED per sempre
     * (il suo stato è già stato scritto prima del dispatch).
     */
    private fun notifyRejectedRequest(intent: Intent, reason: String) {
        val callbackPackage = intent.getStringExtra(VaultProtocol.EXTRA_CALLBACK_PACKAGE).orEmpty()
        val requestId = intent.getStringExtra(VaultProtocol.EXTRA_REQUEST_ID).orEmpty()
        val songId = intent.getStringExtra(VaultProtocol.EXTRA_SONG_ID).orEmpty()
        if (callbackPackage.isBlank() || requestId.isBlank() || songId.isBlank()) {
            Log.w(TAG, "richiesta rifiutata senza dati di callback: nessun esito inviato")
            return
        }

        sendResult(callbackPackage, VaultProtocol.ACTION_RESULT_FAILED) {
            putExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, VaultProtocol.PROTOCOL_VERSION)
            putExtra(VaultProtocol.EXTRA_REQUEST_ID, requestId)
            putExtra(VaultProtocol.EXTRA_SONG_ID, songId)
            putExtra(VaultProtocol.EXTRA_ERROR_MESSAGE, "Richiesta non valida: $reason")
        }
    }

    // ---------------------------------------------------------------------
    // Coda seriale
    // ---------------------------------------------------------------------

    private fun ensureProcessing() {
        if (processing.compareAndSet(false, true)) {
            serviceScope.launch {
                try {
                    while (true) {
                        val job = queue.poll() ?: break
                        processJob(job)
                    }
                } finally {
                    processing.set(false)
                    // Al termine del ciclo pruna i file di handoff più vecchi
                    // (quello appena consegnato è più recente della soglia).
                    pruneHandoffDir()
                    stopSelfIfIdle()
                }
            }
        }
    }

    private fun stopSelfIfIdle() {
        if (queue.isEmpty() && !processing.get()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun isActive(job: VaultJob): Boolean =
        activeRequests[job.songId]?.contains(job.requestId) == true

    /** Rimuove il job dagli id attivi e dalla persistenza di riconciliazione. */
    private fun finishJob(job: VaultJob) {
        activeRequests[job.songId]?.let { ids ->
            ids.remove(job.requestId)
            if (ids.isEmpty()) activeRequests.remove(job.songId, ids)
        }
        forgetActiveJob(job.requestId)
    }

    // ---------------------------------------------------------------------
    // Persistenza job attivi / pulizia handoff
    // ---------------------------------------------------------------------

    private fun activeJobsPrefs() =
        getSharedPreferences(PREFS_ACTIVE_JOBS, Context.MODE_PRIVATE)

    private fun persistActiveJob(job: VaultJob) {
        // commit() e non apply(): la richiesta deve essere su disco prima che
        // parta il lavoro, per poterla riconciliare se il processo muore.
        activeJobsPrefs().edit()
            .putString(job.requestId, "${job.songId}\n${job.callbackPackage}")
            .commit()
    }

    private fun forgetActiveJob(requestId: String) {
        activeJobsPrefs().edit().remove(requestId).apply()
    }

    /**
     * Job rimasti attivi da un processo precedente: il servizio non è sticky,
     * quindi il lavoro è perso. Inviamo FAILED (l'host ha la richiesta
     * persistita e può far riprovare l'utente) invece di lasciarlo in QUEUED.
     */
    private fun reconcileOrphanJobs() {
        val prefs = activeJobsPrefs()
        val entries = prefs.all
        if (entries.isEmpty()) return

        Log.w(TAG, "Riconciliazione ${entries.size} job interrotti da un processo precedente")
        entries.forEach { (requestId, value) ->
            val parts = (value as? String)?.split('\n', limit = 2).orEmpty()
            val songId = parts.getOrNull(0).orEmpty()
            val callbackPackage = parts.getOrNull(1).orEmpty()
            if (songId.isNotBlank() && callbackPackage.isNotBlank()) {
                sendResult(callbackPackage, VaultProtocol.ACTION_RESULT_FAILED) {
                    putExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, VaultProtocol.PROTOCOL_VERSION)
                    putExtra(VaultProtocol.EXTRA_REQUEST_ID, requestId)
                    putExtra(VaultProtocol.EXTRA_SONG_ID, songId)
                    putExtra(VaultProtocol.EXTRA_ERROR_MESSAGE, getString(R.string.local_event_interrupted_song, songId))
                }
                notifyLocal(getString(R.string.local_event_interrupted_song, songId))
            }
        }
        prefs.edit().clear().apply()
    }

    /**
     * Elimina i file di handoff già consegnati: l'host ne conserva una copia
     * nella propria cartella Vault, quindi il file del plugin è temporaneo.
     * La soglia ampia evita di toccare l'ultimo file consegnato (che l'host sta
     * importando in quel momento); i `.part` hanno una soglia più lunga.
     */
    private fun pruneHandoffDir() {
        val now = System.currentTimeMillis()
        val deliveredCutoff = now - HANDOFF_RETENTION_MS
        val partialCutoff = now - PART_RETENTION_MS

        handoffDir().listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val cutoff = if (file.name.endsWith(".part", ignoreCase = true)) partialCutoff else deliveredCutoff
            if (file.lastModified() < cutoff) {
                val deleted = runCatching { file.delete() }.getOrDefault(false)
                if (deleted) Log.d(TAG, "prune handoff: ${file.name}")
            }
        }
    }

    // ---------------------------------------------------------------------
    // Elaborazione di un job
    // ---------------------------------------------------------------------

    private fun processJob(job: VaultJob) {
        if (!isActive(job)) {
            Log.d(TAG, "job ${job.songId} (${job.requestId}) annullato/superseded prima dell'avvio")
            return
        }

        sendResult(job.callbackPackage, VaultProtocol.ACTION_RESULT_STARTED) {
            putExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, VaultProtocol.PROTOCOL_VERSION)
            putExtra(VaultProtocol.EXTRA_REQUEST_ID, job.requestId)
            putExtra(VaultProtocol.EXTRA_SONG_ID, job.songId)
        }

        updateNotification(getString(R.string.notification_text_prefix) + job.songId)

        // Formato: impostazione locale del plugin (Audio/Video), non della richiesta.
        val format = VaultPrefs.format(this)
        val displayTitle = job.title.ifBlank { job.songId }

        // Evento immediato nel log della home: "Salvataggio in corso di ...".
        notifyLocal(getString(R.string.local_event_saving, displayTitle))
        updateNotification(getString(R.string.notification_text_prefix) + displayTitle)

        // 1) Cartella di lavoro: direct (legacy, se scrivibile) altrimenti handoff
        val work = resolveWorkDir(job)
        Log.d(TAG, "workDir=${work.dir.absolutePath} mode=${work.mode} format=$format")

        // 2) Esecuzione via yt-dlp (stessa logica dello script MusicVault.py)
        val result = PythonEngine.execute(job.url, work.dir.absolutePath, format)

        if (!isActive(job)) {
            // L'utente ha annullato (o la richiesta è stata superseded) durante
            // l'esecuzione: pulizia completa, nessun esito.
            Log.d(TAG, "job ${job.songId} (${job.requestId}) annullato durante l'esecuzione")
            cleanupFiles(result, work)
            finishJob(job)
            return
        }

        when (result) {
            is PythonEngine.EngineResult.Failure -> {
                cleanupFiles(result, work)
                sendResult(job.callbackPackage, VaultProtocol.ACTION_RESULT_FAILED) {
                    putExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, VaultProtocol.PROTOCOL_VERSION)
                    putExtra(VaultProtocol.EXTRA_REQUEST_ID, job.requestId)
                    putExtra(VaultProtocol.EXTRA_SONG_ID, job.songId)
                    putExtra(VaultProtocol.EXTRA_ERROR_MESSAGE, result.message)
                }
                notifyLocal(
                    getString(
                        R.string.local_event_failed,
                        "${job.title.ifBlank { job.songId }}: ${result.message}"
                    )
                )
                finishJob(job)
            }

            is PythonEngine.EngineResult.Success -> {
                // deliverResult invia COMPLETED (o FAILED se in handoff non è
                // possibile esporre il file) e notifica il log locale.
                deliverResult(job, work, result)
                finishJob(job)
            }
        }
    }

    private class WorkDir(val dir: File, val mode: String)

    /** Directory di consegna (handoff) mappata nel FileProvider (file_paths.xml). */
    private fun handoffDir(): File = File(filesDir, "handoff").apply { mkdirs() }

    /**
     * Sceglie dove yt-dlp deve scrivere:
     *  - DIRECT su targetDir (cartella pubblica / path SAF risolto) se scrivibile;
     *  - HANDOFF nella memoria interna dell'app ("handoff/") altrimenti.
     */
    private fun resolveWorkDir(job: VaultJob): WorkDir {
        if (job.deliveryHint == VaultProtocol.DELIVERY_DIRECT && job.targetDir.isNotBlank()) {
            val dir = File(job.targetDir)
            try {
                if (!dir.exists()) dir.mkdirs()
                val writable = dir.isDirectory && dir.canWrite() && testWrite(dir)
                if (writable) return WorkDir(dir, VaultProtocol.DELIVERY_DIRECT)
                Log.w(TAG, "targetDir non scrivibile (${job.targetDir}), fallback a handoff")
            } catch (e: Exception) {
                Log.w(TAG, "targetDir non utilizzabile (${e.message}), fallback a handoff")
            }
        }
        return WorkDir(handoffDir(), VaultProtocol.DELIVERY_HANDOFF)
    }

    private fun testWrite(dir: File): Boolean = try {
        val probe = File(dir, ".vault_probe_${System.currentTimeMillis()}")
        val ok = probe.createNewFile() && probe.delete()
        ok
    } catch (e: Exception) {
        false
    }

    /** Elimina i file prodotti (es. job annullato o esecuzione fallita). */
    private fun cleanupFiles(result: PythonEngine.EngineResult, work: WorkDir) {
        val names = when (result) {
            is PythonEngine.EngineResult.Success ->
                listOfNotNull(
                    result.fileName.takeIf { it.isNotBlank() },
                    result.thumbnailFileName.takeIf { it.isNotBlank() }
                )
            is PythonEngine.EngineResult.Failure -> emptyList()
        }
        names.forEach { name ->
            try {
                val f = File(work.dir, name)
                if (f.exists()) f.delete()
                // File .part residui dello stesso contenuto
                File(work.dir, "$name.part").delete()
            } catch (e: Exception) {
                Log.w(TAG, "cleanup error: ${e.message}")
            }
        }
    }

    /**
     * Consegna l'esito all'app host:
     *  - HANDOFF (percorso usato dagli host attuali): il file
     *    viene esposto come URI FileProvider con grant verso il package
     *    chiamante. Se l'URI non è disponibile l'esito è FAILED: un COMPLETED
     *    senza `file_uri` non è importabile dall'host;
     *  - DIRECT (legacy, non sollecitato): nomi file relativi, il file è già
     *    scritto in EXTRA_TARGET_DIR.
     * I nomi (EXTRA_FILE_NAME) vengono inviati in entrambe le modalità perché
     * l'host li usa come nome suggerito durante l'import.
     */
    private fun deliverResult(
        job: VaultJob,
        work: WorkDir,
        result: PythonEngine.EngineResult.Success
    ): Boolean {
        Log.i(TAG, "COMPLETED ${job.songId} file=${result.fileName} mode=${work.mode}")

        val direct = work.mode == VaultProtocol.DELIVERY_DIRECT

        val fileUri = if (!direct) handoffUri(result.fileName) else null
        val thumbUri = if (!direct && result.thumbnailFileName.isNotBlank())
            handoffUri(result.thumbnailFileName) else null

        if (!direct) {
            if (fileUri == null) {
                // Handoff senza URI = host non può importare nulla.
                val message = "FileProvider URI non disponibile per ${result.fileName}"
                Log.e(TAG, message)
                sendResult(job.callbackPackage, VaultProtocol.ACTION_RESULT_FAILED) {
                    putExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, VaultProtocol.PROTOCOL_VERSION)
                    putExtra(VaultProtocol.EXTRA_REQUEST_ID, job.requestId)
                    putExtra(VaultProtocol.EXTRA_SONG_ID, job.songId)
                    putExtra(VaultProtocol.EXTRA_ERROR_MESSAGE, message)
                }
                notifyLocal(
                    getString(
                        R.string.local_event_failed,
                        "${job.title.ifBlank { job.songId }}: $message"
                    )
                )
                return false
            }
            grantRead(fileUri, job.callbackPackage)
            thumbUri?.let { grantRead(it, job.callbackPackage) }
        }

        // In handoff, se la thumbnail non è consegnabile non inviare un nome
        // senza URI (l'host lo memorizzerebbe senza file corrispondente).
        val thumbnailName = if (!direct && thumbUri == null) "" else result.thumbnailFileName

        sendResult(
            callbackPackage = job.callbackPackage,
            action = VaultProtocol.ACTION_RESULT_COMPLETED,
            grantUris = if (direct) emptyList() else listOfNotNull(fileUri, thumbUri)
        ) {
            putExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, VaultProtocol.PROTOCOL_VERSION)
            putExtra(VaultProtocol.EXTRA_REQUEST_ID, job.requestId)
            putExtra(VaultProtocol.EXTRA_SONG_ID, job.songId)
            putExtra(VaultProtocol.EXTRA_RESULT_TITLE, result.title)
            putExtra(VaultProtocol.EXTRA_RESULT_ARTIST, result.artist)
            putExtra(VaultProtocol.EXTRA_DURATION_SECONDS, result.duration)
            putExtra(VaultProtocol.EXTRA_FILE_PATH, result.filePath)
            putExtra(VaultProtocol.EXTRA_FILE_NAME, result.fileName)
            putExtra(VaultProtocol.EXTRA_THUMBNAIL_FILE_NAME, thumbnailName)
            if (!direct) {
                putExtra(VaultProtocol.EXTRA_FILE_URI, fileUri!!.toString())
                thumbUri?.let { putExtra(VaultProtocol.EXTRA_THUMBNAIL_URI, it.toString()) }
            }
        }
        notifyLocal(getString(R.string.local_event_completed, result.title.ifBlank { job.title.ifBlank { job.songId } }))
        return true
    }

    private fun handoffUri(fileName: String): android.net.Uri? = try {
        val file = File(handoffDir(), fileName)
        if (!file.exists()) null
        else FileProvider.getUriForFile(this, "$packageName.files", file)
    } catch (e: Exception) {
        Log.e(TAG, "handoffUri error: ${e.message}")
        null
    }

    private fun grantRead(uri: android.net.Uri, targetPackage: String) {
        try {
            grantUriPermission(targetPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            Log.e(TAG, "grantUriPermission error: ${e.message}")
        }
    }

    // ---------------------------------------------------------------------
    // Risposte verso l'app host e verso la UI locale
    // ---------------------------------------------------------------------

    private inline fun sendResult(
        callbackPackage: String,
        action: String,
        grantUris: List<android.net.Uri> = emptyList(),
        buildExtras: Intent.() -> Unit
    ) {
        val intent = Intent(action).apply {
            setPackage(callbackPackage)
            buildExtras()
            if (grantUris.isNotEmpty()) {
                // Handoff: allega gli URI al broadcast con il flag di lettura
                // temporanea. Il sistema concede l'accesso al receiver dell'host
                // gia' al dispatch, senza dipendere solo da grantUriPermission()
                // (che su Android 11+ e' un no-op se l'host non e' visibile).
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val clip = ClipData.newUri(contentResolver, "handoff", grantUris.first())
                grantUris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                clipData = clip
            }
        }
        try {
            sendBroadcast(intent)
        } catch (e: Exception) {
            Log.e(TAG, "sendBroadcast($action) error: ${e.message}")
        }
    }

    private fun notifyLocal(text: String) {
        // Log persistente condiviso con la home (funziona anche quando
        // l'Activity non è in primo piano: l'evento viene ritrovato al rientro).
        VaultEventLog.append(this, text)
    }

    // ---------------------------------------------------------------------
    // Notifiche
    // ---------------------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun startInForeground(job: VaultJob?) {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text_prefix) + (job?.songId ?: "-"))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val TAG = "VaultService"
        private const val CHANNEL_ID = "musicvault_queue"
        private const val NOTIFICATION_ID = 1001

        /** Preferenze dei job attivi, per la riconciliazione dopo un kill. */
        private const val PREFS_ACTIVE_JOBS = "musicvault_active_jobs"

        /** Età minima prima di eliminare un file handoff già consegnato. */
        private const val HANDOFF_RETENTION_MS = 60L * 60L * 1000L // 1 ora

        /** Età minima prima di eliminare i file `.part` residui. */
        private const val PART_RETENTION_MS = 24L * 60L * 60L * 1000L // 24 ore
    }
}
