package com.musicvault.app

import android.content.Context
import android.os.Build
import android.util.Log
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

/**
 * Ponte verso il motore Python (Chaquopy + yt-dlp).
 *
 * La logica di esecuzione e' quella dello script MusicVault.py incluso nel
 * build (outtmpl '%(title)s [%(id)s].%(ext)s', header/UA, player_client,
 * thumbnail accanto al file).
 *
 *  - avvio protetto del runtime (niente crash su ABI non coperte dai binari);
 *  - ogni fallimento Python e' convertito in un risultato/errore Kotlin
 *    ordinario, mai in un crash del processo.
 */
object PythonEngine {

    private const val TAG = "PythonEngine"

    /** ABI per cui i binari Chaquopy sono inclusi nel build (Python 3.13 = 64-bit only). */
    val SUPPORTED_ABIS = listOf("arm64-v8a", "x86_64")

    fun isAbiSupported(): Boolean =
        Build.SUPPORTED_ABIS.any { it in SUPPORTED_ABIS }

    /** Avvia il runtime Python una sola volta; null se ok, altrimenti il motivo. */
    fun safeStart(context: Context): String? {
        if (Python.isStarted()) return null
        if (!isAbiSupported()) {
            val abis = Build.SUPPORTED_ABIS.joinToString(", ")
            val msg = "Motore Python non supportato su questo dispositivo (ABI: $abis)"
            Log.e(TAG, msg)
            return msg
        }
        return try {
            Python.start(AndroidPlatform(context.applicationContext))
            Log.i(TAG, "Runtime Python avviato correttamente")
            null
        } catch (t: Throwable) {
            val msg = "Motore Python non disponibile: ${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, "Chaquopy start failed", t)
            msg
        }
    }

    fun pythonVersion(): String = try {
        Python.getInstance().getModule("sys")["version"].toString()
    } catch (t: Throwable) {
        ""
    }

    fun ytDlpVersion(): String = try {
        Python.getInstance().getModule("yt_dlp")["version"]?.get("__version__").toString()
    } catch (t: Throwable) {
        ""
    }

    /** Esito dell'elaborazione: riuscito (con i metadati del protocollo) o fallito. */
    sealed class EngineResult {
        data class Success(
            val filePath: String,
            val fileName: String,
            val thumbnailFileName: String,
            val title: String,
            val duration: Int,
            val artist: String
        ) : EngineResult()

        data class Failure(val message: String) : EngineResult()
    }

    /**
     * Esegue il prelievo di [url] (audio o video, secondo [format]) in [outputDir]
     * tramite lo script MusicVault.py.
     */
    fun execute(url: String, outputDir: String, format: String): EngineResult {
        return try {
            val py = Python.getInstance()
            val result: PyObject = py.getModule("MusicVault")
                .callAttr("download", url, outputDir, format)

            val errorObj = result.callAttr("get", "error")
            if (errorObj != null) {
                return EngineResult.Failure("Python Script Error: $errorObj")
            }

            val path = result.callAttr("get", "path")?.toString().orEmpty()
            val fileName = result.callAttr("get", "filename")?.toString().orEmpty()
            val thumbnailFileName = result.callAttr("get", "thumbnail_filename")?.toString().orEmpty()
            val title = result.callAttr("get", "title")?.toString().orEmpty()
            val duration = result.callAttr("get", "duration")?.toInt() ?: 0
            val artist = result.callAttr("get", "artist")?.toString().orEmpty()

            if (fileName.isBlank()) {
                return EngineResult.Failure("L'elaborazione non ha prodotto un file valido")
            }

            // Formato video senza MP4 progressivo: lo script restituisce due
            // tracce separate (video MP4/H.264 + audio M4A/AAC) da unire con
            // MediaMuxer, senza ffmpeg. I pezzi sono temporanei e vanno
            // rimossi in ogni caso.
            val mergeVideo = result.callAttr("get", "merge_video")?.toString().orEmpty()
            val mergeAudio = result.callAttr("get", "merge_audio")?.toString().orEmpty()
            if (mergeVideo.isNotBlank() && mergeAudio.isNotBlank()) {
                val videoPart = java.io.File(mergeVideo)
                val audioPart = java.io.File(mergeAudio)
                val finalFile = java.io.File(path.ifBlank { fileName })
                val merged = finalFile.parentFile != null &&
                    Mp4Remuxer.mux(videoPart, audioPart, finalFile)
                runCatching { videoPart.delete() }
                runCatching { audioPart.delete() }
                if (!merged) {
                    return EngineResult.Failure("Unione audio/video non riuscita")
                }
            }

            EngineResult.Success(
                filePath = path,
                fileName = fileName,
                thumbnailFileName = thumbnailFileName,
                title = title,
                duration = duration,
                artist = artist
            )
        } catch (t: Throwable) {
            EngineResult.Failure(
                "MusicVault engine failure: ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }
}
