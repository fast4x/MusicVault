package com.musicvault.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
        val deliveryHint: String,
        val targetDir: String,
        val targetUri: String,
        val callbackPackage: String
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ConcurrentLinkedQueue<VaultJob>()
    private val cancelled = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val processing = AtomicBoolean(false)

    private var notificationManager: NotificationManager? = null

    // ---------------------------------------------------------------------
    // Ciclo di vita
    // ---------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        // Avvio protetto del runtime Python: se fallisce i lavori andranno
        // in errore con messaggio leggibile, senza crash del processo.
        val err = PythonEngine.safeStart(this)
        if (err != null) Log.e(TAG, "onCreate: $err")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            VaultProtocol.ACTION_ENQUEUE -> {
                val job = parseRequestIntent(intent) ?: run {
                    Log.e(TAG, "intent ENQUEUE invalido, ignoro")
                    // Contratto startForegroundService: va comunque chiamato
                    // startForeground, anche se la richiesta viene scartata.
                    startInForeground(null)
                    stopSelfIfIdle()
                    return START_NOT_STICKY
                }
                Log.i(TAG, "ENQUEUE ${job.songId} (${job.deliveryHint}) da ${job.callbackPackage}")

                // Obbligatorio dopo startForegroundService: entro 5s
                startInForeground(job)

                queue.add(job)
                cancelled.remove(job.songId)
                notifyLocal(getString(R.string.local_event_queued, job.songId))
                ensureProcessing()
            }

            VaultProtocol.ACTION_CANCEL -> {
                val songId = intent.getStringExtra(VaultProtocol.EXTRA_SONG_ID).orEmpty()
                if (songId.isNotBlank()) {
                    Log.i(TAG, "CANCEL $songId")
                    cancelled[songId] = true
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
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    // ---------------------------------------------------------------------
    // Parsing e validazione della richiesta
    // ---------------------------------------------------------------------

    private fun parseRequestIntent(intent: Intent): VaultJob? {
        val version = intent.getIntExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, 0)
        val requestId = intent.getStringExtra(VaultProtocol.EXTRA_REQUEST_ID).orEmpty()
        val songId = intent.getStringExtra(VaultProtocol.EXTRA_SONG_ID).orEmpty()
        val url = intent.getStringExtra(VaultProtocol.EXTRA_URL).orEmpty()
        val callbackPackage = intent.getStringExtra(VaultProtocol.EXTRA_CALLBACK_PACKAGE).orEmpty()

        if (version < VaultProtocol.MIN_PROTOCOL_VERSION) {
            Log.e(TAG, "protocollo non supportato v$version")
            return null
        }
        if (requestId.isBlank() || songId.isBlank() || callbackPackage.isBlank()) {
            return null
        }
        // Consenti solo URL https (YouTube & simili): il service e' esportato.
        if (!url.startsWith("https://", ignoreCase = true)) {
            Log.e(TAG, "url non https rifiutato")
            return null
        }

        return VaultJob(
            requestId = requestId,
            songId = songId,
            url = url,
            deliveryHint = intent.getStringExtra(VaultProtocol.EXTRA_DELIVERY)
                ?: VaultProtocol.DELIVERY_DIRECT,
            targetDir = intent.getStringExtra(VaultProtocol.EXTRA_TARGET_DIR).orEmpty(),
            targetUri = intent.getStringExtra(VaultProtocol.EXTRA_TARGET_URI).orEmpty(),
            callbackPackage = callbackPackage
        )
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

    private fun isCancelled(songId: String): Boolean = cancelled.remove(songId) == true

    // ---------------------------------------------------------------------
    // Elaborazione di un job
    // ---------------------------------------------------------------------

    private fun processJob(job: VaultJob) {
        if (isCancelled(job.songId)) {
            Log.d(TAG, "job ${job.songId} gia' annullato prima dell'avvio")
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

        // 1) Cartella di lavoro: direct se possibile, altrimenti handoff
        val work = resolveWorkDir(job)
        Log.d(TAG, "workDir=${work.dir.absolutePath} mode=${work.mode} format=$format")

        // 2) Esecuzione via yt-dlp (stessa logica dello script MusicVault.py)
        val result = PythonEngine.execute(job.url, work.dir.absolutePath, format)

        if (isCancelled(job.songId)) {
            // L'utente ha annullato durante l'esecuzione: pulizia completa, nessun esito.
            Log.d(TAG, "job ${job.songId} annullato durante l'esecuzione")
            cleanupFiles(result, work)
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
                notifyLocal(getString(R.string.local_event_failed, job.songId))
            }

            is PythonEngine.EngineResult.Success -> {
                val delivered = deliverResult(job, work, result)
                if (delivered) notifyLocal(getString(R.string.local_event_completed, result.title))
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
     * Consegna l'esito COMPLETED all'app host:
     *  - DIRECT: nomi file relativi (file gia' scritti in EXTRA_TARGET_DIR);
     *  - HANDOFF: file lasciati in handoff/ e consegnati come URI FileProvider
     *    con grantUriPermission verso il package chiamante.
     * I nomi (EXTRA_FILE_NAME) vengono comunque inviati in entrambe le mode'
     * perche' l'host li usa come nome suggerito durante l'import.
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
            fileUri?.let { grantRead(it, job.callbackPackage) }
            thumbUri?.let { grantRead(it, job.callbackPackage) }
        }

        sendResult(job.callbackPackage, VaultProtocol.ACTION_RESULT_COMPLETED) {
            putExtra(VaultProtocol.EXTRA_PROTOCOL_VERSION, VaultProtocol.PROTOCOL_VERSION)
            putExtra(VaultProtocol.EXTRA_REQUEST_ID, job.requestId)
            putExtra(VaultProtocol.EXTRA_SONG_ID, job.songId)
            putExtra(VaultProtocol.EXTRA_RESULT_TITLE, result.title)
            putExtra(VaultProtocol.EXTRA_RESULT_ARTIST, result.artist)
            putExtra(VaultProtocol.EXTRA_DURATION_SECONDS, result.duration)
            putExtra(VaultProtocol.EXTRA_FILE_PATH, result.filePath)
            putExtra(VaultProtocol.EXTRA_FILE_NAME, result.fileName)
            putExtra(VaultProtocol.EXTRA_THUMBNAIL_FILE_NAME, result.thumbnailFileName)
            if (!direct) {
                fileUri?.let { putExtra(VaultProtocol.EXTRA_FILE_URI, it.toString()) }
                thumbUri?.let { putExtra(VaultProtocol.EXTRA_THUMBNAIL_URI, it.toString()) }
            }
        }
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
        buildExtras: Intent.() -> Unit
    ) {
        val intent = Intent(action).apply {
            setPackage(callbackPackage)
            buildExtras()
        }
        try {
            sendBroadcast(intent)
        } catch (e: Exception) {
            Log.e(TAG, "sendBroadcast($action) error: ${e.message}")
        }
    }

    private fun notifyLocal(text: String) {
        val intent = Intent(VaultProtocol.ACTION_LOCAL_EVENT).apply {
            setPackage(packageName)
            putExtra(VaultProtocol.EXTRA_LOCAL_EVENT_TEXT, text)
        }
        sendBroadcast(intent)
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
    }
}
