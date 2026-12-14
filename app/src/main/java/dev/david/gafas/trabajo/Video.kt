package dev.david.gafas.trabajo

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * DESARMAR UN VIDEO PARA QUE CLAUDE LO "VEA". Claude no recibe video, así que se le entrega
 * lo que importa por separado: el audio (para transcribirlo) y unos cuadros (para ver la pantalla).
 */
object Video {
    /**
     * Saca la pista de audio sin volver a codificarla (copia los paquetes AAC tal cual a un .m4a).
     * Así se sube a Deepgram una fracción del peso del video. false si el audio no es AAC.
     */
    fun extraerAudio(video: File, destino: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(video.absolutePath)
            val pista = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/mp4a") == true
            } ?: return false
            extractor.selectTrack(pista)
            val salida = MediaMuxer(destino.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = salida
            val indice = salida.addTrack(extractor.getTrackFormat(pista))
            salida.start()
            val buffer = ByteBuffer.allocate(1 shl 20)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val leidos = extractor.readSampleData(buffer, 0)
                if (leidos < 0) break
                info.offset = 0
                info.size = leidos
                info.presentationTimeUs = extractor.sampleTime
                info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                salida.writeSampleData(indice, buffer, info)
                extractor.advance()
            }
            salida.stop()
            destino.length() > 0
        } catch (e: Exception) {
            destino.delete()
            false
        } finally {
            runCatching { muxer?.release() }
            extractor.release()
        }
    }

    /** Duración en milisegundos (0 si no se pudo leer). */
    fun duracion(video: File): Long {
        val lector = MediaMetadataRetriever()
        return try {
            lector.setDataSource(video.absolutePath)
            lector.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { lector.release() }
        }
    }

    /** [cantidad] cuadros repartidos a lo largo del video, como JPEG, con su segundo. */
    fun cuadros(video: File, cantidad: Int = 8, lado: Int = 1024): List<Pair<Long, ByteArray>> {
        val lector = MediaMetadataRetriever()
        return try {
            lector.setDataSource(video.absolutePath)
            val total = lector.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return emptyList()
            (0 until cantidad).mapNotNull { i ->
                // En el centro de cada tramo, para no caer en la pantalla negra del inicio
                val ms = total * (2 * i + 1) / (2 * cantidad)
                val cuadro = runCatching {
                    lector.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, lado, lado)
                }.getOrNull() ?: return@mapNotNull null
                val jpeg = ByteArrayOutputStream().also { cuadro.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
                cuadro.recycle()
                ms to jpeg
            }
        } catch (e: Exception) {
            emptyList()
        } finally {
            runCatching { lector.release() }
        }
    }
}
