package dev.david.gafas.trabajo

import android.content.Context
import dev.david.gafas.datos.Biblioteca
import dev.david.gafas.datos.DocContexto
import dev.david.gafas.datos.TipoDoc
import dev.david.gafas.ia.ClaudeApi
import dev.david.gafas.nucleo.Ajustes
import dev.david.gafas.nucleo.Diario
import java.io.File

/**
 * CARGAR UN ARCHIVO A LA BIBLIOTECA. Todo termina como texto que Claude puede leer y buscar:
 *  - .md / .txt / .csv / .json → tal cual
 *  - PDF → Claude lo pasa a markdown una vez
 *  - imagen → se guarda reducida y Claude le escribe una ficha
 *  - video → audio transcrito (Deepgram) + 8 cuadros → Claude escribe las notas
 *
 * El trabajo pesado pasa una sola vez, al cargar; en la reunión solo se lee el resultado.
 */
class Importador(private val context: Context, private val ajustes: Ajustes) {
    private val copiloto = Copiloto(ajustes)

    /** [archivo] es una copia temporal; se borra al terminar. */
    suspend fun importar(archivo: File, nombre: String, mime: String?, perfil: Int) {
        val tipo = tipoDe(nombre, mime)
        if (tipo == null) {
            Diario.info("Biblioteca: no sé leer \"$nombre\" (${mime ?: "sin tipo"})")
            val doc = Biblioteca.reservar(perfil, nombre, TipoDoc.TEXTO, "")
            Biblioteca.fallar(doc, "Este tipo de archivo no se puede usar")
            archivo.delete()
            return
        }
        val doc = Biblioteca.reservar(perfil, nombre, tipo, if (tipo == TipoDoc.TEXTO) "Guardando…" else "Procesando…")
        try {
            when (tipo) {
                TipoDoc.TEXTO -> Biblioteca.terminar(doc, archivo.readText().take(MAXIMO_TEXTO))
                TipoDoc.PDF -> pdf(doc, archivo)
                TipoDoc.IMAGEN -> imagen(doc, archivo)
                TipoDoc.VIDEO -> video(doc, archivo, mime)
            }
            Diario.info("Biblioteca: \"$nombre\" listo")
        } catch (e: Exception) {
            Diario.error("Biblioteca: falló \"$nombre\"", e)
            Biblioteca.fallar(doc, if (e is java.io.IOException && e.message != null) ClaudeApi.explicar(e) else "No se pudo procesar")
        } finally {
            archivo.delete()
        }
    }

    private suspend fun pdf(doc: DocContexto, archivo: File) {
        if (archivo.length() > 30L * 1024 * 1024) {
            Biblioteca.fallar(doc, "El PDF pesa más de 30 MB")
            return
        }
        Biblioteca.actualizar(doc.copy(estado = "Convirtiendo el PDF a texto…"))
        Biblioteca.terminar(doc, copiloto.convertirPdf(doc.nombre, archivo.readBytes()))
    }

    private suspend fun imagen(doc: DocContexto, archivo: File) {
        val jpeg = Copiloto.jpegListo(archivo)
        val destino = Biblioteca.archivo("${doc.id}.jpg").apply { writeBytes(jpeg) }
        Biblioteca.actualizar(doc.copy(rutaImagen = destino.absolutePath, estado = "Describiendo la imagen…"))
        // Sin llave de Claude igual queda guardada; solo falta la ficha para encontrarla por tema
        val ficha = if (ajustes.apiKey.isBlank()) "Imagen: ${doc.nombre}" else copiloto.describirImagen(doc.nombre, jpeg)
        Biblioteca.terminar(doc, "Imagen \"${doc.nombre}\":\n$ficha", destino.absolutePath)
    }

    private suspend fun video(doc: DocContexto, archivo: File, mime: String?) {
        // 1. El audio: se separa del video para subir mucho menos
        var transcripcion = ""
        val llave = ajustes.deepgramKey
        if (llave.isNotBlank()) {
            Biblioteca.actualizar(doc.copy(estado = "Sacando el audio…"))
            val audio = File(context.cacheDir, "audio_${doc.id}.m4a")
            val (subir, tipo) = if (Video.extraerAudio(archivo, audio)) audio to "audio/mp4" else archivo to (mime ?: "video/mp4")
            if (subir.length() > MAXIMO_SUBIDA) {
                audio.delete()
                Biblioteca.fallar(doc, "El video es demasiado pesado para transcribirlo")
                return
            }
            Biblioteca.actualizar(doc.copy(estado = "Transcribiendo el audio…"))
            transcripcion = runCatching { Deepgram.transcribirArchivo(llave, subir, tipo, ajustes.workIdioma) }
                .onFailure { Diario.error("Biblioteca: no pude transcribir el video", it) }
                .getOrDefault("")
            audio.delete()
        }
        // 2. Lo que se ve
        Biblioteca.actualizar(doc.copy(estado = "Mirando el video…"))
        val cuadros = Video.cuadros(archivo)
        if (transcripcion.isBlank() && cuadros.isEmpty()) {
            Biblioteca.fallar(doc, if (llave.isBlank()) "Sin llave de Deepgram y sin cuadros legibles" else "No pude leer el video")
            return
        }
        // 3. Las notas
        Biblioteca.actualizar(doc.copy(estado = "Escribiendo las notas…"))
        val notas = copiloto.digerirVideo(doc.nombre, transcripcion, cuadros)
        val texto = buildString {
            appendLine("# Video: ${doc.nombre} (${Contexto.tiempo(Video.duracion(archivo))})")
            appendLine()
            appendLine(notas)
            if (transcripcion.isNotBlank()) {
                appendLine()
                appendLine("## Transcripción")
                appendLine(transcripcion.take(MAXIMO_TEXTO / 2))
            }
        }
        Biblioteca.terminar(doc, texto)
    }

    companion object {
        private const val MAXIMO_TEXTO = 400_000
        private const val MAXIMO_SUBIDA = 1_500L * 1024 * 1024

        private val EXTENSIONES_TEXTO = setOf("md", "markdown", "txt", "csv", "tsv", "json", "yaml", "yml", "xml", "html", "log", "kt", "ts", "js", "java", "py", "sql")

        /** Qué tipo de archivo es, por su tipo MIME o su extensión. Lógica pura, con pruebas. */
        fun tipoDe(nombre: String, mime: String?): TipoDoc? {
            val extension = nombre.substringAfterLast('.', "").lowercase()
            val m = mime.orEmpty().lowercase()
            return when {
                m == "application/pdf" || extension == "pdf" -> TipoDoc.PDF
                m.startsWith("image/") || extension in setOf("png", "jpg", "jpeg", "webp", "heic", "heif", "gif", "bmp") -> TipoDoc.IMAGEN
                m.startsWith("video/") || extension in setOf("mp4", "mov", "m4v", "webm", "mkv", "3gp") -> TipoDoc.VIDEO
                m.startsWith("text/") || extension in EXTENSIONES_TEXTO || m == "application/json" -> TipoDoc.TEXTO
                else -> null
            }
        }
    }
}
