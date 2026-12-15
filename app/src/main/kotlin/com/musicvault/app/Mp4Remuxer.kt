package com.musicvault.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * Unisce una traccia video MP4/H.264 e una traccia audio M4A/AAC in un unico
 * MP4 usando le API di piattaforma MediaExtractor + MediaMuxer: nessuna
 * ricodifica e nessun ffmpeg esterno.
 *
 * Serve al formato "Video" quando yt-dlp (senza JavaScript runtime) ottiene
 * solo stream separati: il file prodotto e' riproducibile come un normale MP4
 * con audio e video.
 */
object Mp4Remuxer {

    private const val TAG = "Mp4Remuxer"
    private const val MIN_BUFFER_SIZE = 1 shl 20 // 1 MiB

    /**
     * Mux [videoFile] (traccia video) e [audioFile] (traccia audio) in [outFile].
     * Ritorna true se [outFile] e' stato creato e non e' vuoto.
     */
    fun mux(videoFile: File, audioFile: File, outFile: File): Boolean {
        if (!videoFile.isFile || !audioFile.isFile) {
            Log.e(TAG, "mux: file mancanti video=${videoFile.isFile} audio=${audioFile.isFile}")
            return false
        }
        outFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        runCatching { if (outFile.exists()) outFile.delete() }

        var muxer: MediaMuxer? = null
        var muxStarted = false
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        try {
            val v = openTrack(videoFile, "video/") ?: return false
            videoExtractor = v.first
            val videoTrackIndex = v.second
            val a = openTrack(audioFile, "audio/") ?: return false
            audioExtractor = a.first
            val audioTrackIndex = a.second
            val videoEx = v.first
            val audioEx = a.first

            val videoFormat = videoEx.getTrackFormat(videoTrackIndex)
            val audioFormat = audioEx.getTrackFormat(audioTrackIndex)

            val mux = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mux
            val videoMuxTrack = mux.addTrack(videoFormat)
            val audioMuxTrack = mux.addTrack(audioFormat)
            mux.start()
            muxStarted = true

            val bufferSize = maxOf(
                MIN_BUFFER_SIZE,
                videoFormat.intOrZero(MediaFormat.KEY_MAX_INPUT_SIZE),
                audioFormat.intOrZero(MediaFormat.KEY_MAX_INPUT_SIZE),
            )
            val buffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()

            var videoTime = videoEx.sampleTime
            var audioTime = audioEx.sampleTime
            var videoDone = videoTime < 0L
            var audioDone = audioTime < 0L

            while (!videoDone || !audioDone) {
                val takeVideo = !videoDone && (audioDone || videoTime <= audioTime)
                val extractor = if (takeVideo) videoEx else audioEx
                val muxTrack = if (takeVideo) videoMuxTrack else audioMuxTrack

                val sampleSize = extractor.sampleSize
                buffer.clear()
                val read = if (sampleSize > 0) extractor.readSampleData(buffer, 0) else -1
                if (read <= 0) {
                    if (takeVideo) videoDone = true else audioDone = true
                    continue
                }

                val time = extractor.sampleTime
                info.offset = 0
                info.size = read
                info.presentationTimeUs = if (time > 0L) time else 0L
                info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                mux.writeSampleData(muxTrack, buffer, info)

                extractor.advance()
                if (takeVideo) {
                    videoTime = videoEx.sampleTime
                    if (videoTime < 0L) videoDone = true
                } else {
                    audioTime = audioEx.sampleTime
                    if (audioTime < 0L) audioDone = true
                }
            }

            mux.stop()
            muxStarted = false
            val ok = outFile.isFile && outFile.length() > 0L
            Log.i(TAG, "mux ok=$ok out=${outFile.name} size=${outFile.length()}")
            if (!ok) runCatching { outFile.delete() }
            return ok
        } catch (t: Throwable) {
            Log.e(TAG, "mux error: ${t.message}")
            runCatching { if (outFile.exists()) outFile.delete() }
            return false
        } finally {
            if (muxStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audioExtractor?.release() }
        }
    }

    /** Apre [file] e seleziona la prima traccia con MIME che inizia per [mimePrefix]. */
    private fun openTrack(file: File, mimePrefix: String): Pair<MediaExtractor, Int>? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith(mimePrefix)) {
                    extractor.selectTrack(index)
                    return extractor to index
                }
            }
            Log.e(TAG, "openTrack: nessuna traccia '$mimePrefix' in ${file.name}")
        } catch (t: Throwable) {
            Log.e(TAG, "openTrack(${file.name}) error: ${t.message}")
        }
        runCatching { extractor.release() }
        return null
    }

    private fun MediaFormat.intOrZero(key: String): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(0) else 0
}
