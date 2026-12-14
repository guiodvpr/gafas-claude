package dev.david.gafas.trabajo

import android.graphics.BitmapFactory
import android.util.Base64
import dev.david.gafas.datos.Biblioteca
import dev.david.gafas.datos.MemoriaTrabajo
import dev.david.gafas.datos.TipoDoc
import dev.david.gafas.herramientas.Resultado
import dev.david.gafas.ia.ClaudeApi
import dev.david.gafas.ia.Ensamblador
import dev.david.gafas.ia.ErrorApi
import dev.david.gafas.ia.PerfilModelo
import dev.david.gafas.nucleo.Ajustes
import dev.david.gafas.nucleo.Diario
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZonedDateTime
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * EL CEREBRO DE WORK. Tres trabajos, los tres con TODO el contexto a la vez:
 * tu memoria laboral + lo que se ha dicho (con quién lo dijo) + las imágenes + lo que escribes.
 *
 *  - [sugerir]: qué responder ahora, en dos versiones, listas para decir.
 *  - [consultar]: lo que preguntas en privado o qué significa una imagen (un error, una pantalla, código), con la reunión de fondo.
 *  - [resumir]: al terminar, resumen, compromisos y glosario.
 */
class Copiloto(private val ajustes: Ajustes) {

    // ───────────────────────── Respuesta sugerida ─────────────────────────

    /**
     * Pide dos respuestas posibles. Claude escribe en un formato fijo que se puede leer mientras llega:
     *   SUGERIDA: …
     *   ALTERNATIVA: …
     */
    suspend fun sugerir(motivo: String, escrito: String?, alActualizar: (Sugerencia) -> Unit): Sugerencia {
        val idioma = idiomaDeRespuesta(motivo, escrito)
        // Solo lo de la biblioteca que tiene que ver con lo que se habla: todo entero la haría lenta
        val consulta = (escrito ?: motivo) + "\n" + SesionTrabajo.transcripcion(minutos = 2).takeLast(1_500)
        val pertinente = Contexto.relevantes(pedazosBiblioteca(), consulta, presupuesto = 5_000)
        val pedido = buildString {
            if (pertinente.isNotEmpty()) {
                appendLine("<biblioteca_pertinente>")
                appendLine(Contexto.formatear(pertinente))
                appendLine("</biblioteca_pertinente>")
            }
            appendLine("<reunion>")
            appendLine(SesionTrabajo.transcripcion().ifBlank { "(todavía no se ha dicho nada)" })
            appendLine("</reunion>")
            if (escrito != null) {
                appendLine("Te escribo en privado (nadie más lo ve): $escrito")
            } else {
                appendLine("Acaban de decir algo que me toca responder: \"$motivo\"")
            }
            appendLine()
            appendLine("Dame dos opciones de lo que puedo decir ahora, en este formato exacto:")
            appendLine("SUGERIDA: (la mejor respuesta, lista para decirla tal cual)")
            appendLine("ALTERNATIVA: (otra forma, con un enfoque distinto: más corta, más prudente o que pide un dato)")
            idioma?.let {
                appendLine()
                appendLine("IMPORTANTE: escribe las dos opciones en $it, que es el idioma en que se está hablando, aunque yo te escriba en otro idioma.")
            }
        }
        val contenido = JSONArray()
        // Una imagen solo pesa si es de hace muy poco; si no, hace más lenta la respuesta
        imagenesRecientes(maximo = 1, minutos = 2).forEach { contenido.put(it) }
        contenido.put(texto(pedido))

        var actual = Sugerencia(motivo)
        val escrita = StringBuilder()
        transmitir(
            modelo = if (ajustes.workSugerenciasPrecisas) Ajustes.MODELO_EQUILIBRADO else Ajustes.MODELO_RAPIDO,
            esfuerzo = "low",
            maxTokens = 1_500,
            sistema = sistema(MODO_SUGERIR),
            contenido = contenido,
        ) { trozo ->
            escrita.append(trozo)
            val (s, a) = partirSugerencia(escrita.toString())
            actual = actual.copy(sugerida = s, alternativa = a)
            alActualizar(actual)
        }
        val (s, a) = partirSugerencia(escrita.toString())
        return actual.copy(sugerida = s.ifBlank { escrita.toString().trim() }, alternativa = a, lista = true)
    }

    /**
     * El idioma en que hay que responder: el de la reunión. Si lo fijaste en Ajustes, ese.
     * Si no, el de lo que te preguntaron; y si escribiste tú, el de lo que vienen diciendo los demás
     * (puedes escribirme en español aunque la reunión sea en inglés).
     */
    private fun idiomaDeRespuesta(motivo: String, escrito: String?): String? {
        when (ajustes.workIdioma) {
            "en" -> return Idioma.INGLES
            "es" -> return Idioma.ESPANOL
        }
        if (escrito == null) Idioma.detectar(motivo)?.let { return it }
        val yo = SesionTrabajo.yo.value
        val otros = SesionTrabajo.segmentos.value
            .filter { it.hablante == null || it.hablante != yo }
            .takeLast(6)
            .joinToString(" ") { it.texto }
        return Idioma.detectar(otros)
    }

    // ───────────────────────── Orientación y preguntas ─────────────────────────

    /**
     * Responde una pregunta privada o explica unas imágenes, siempre con la conversación de fondo.
     * Sin imágenes sirve para "¿qué es eso que acaban de mencionar?".
     */
    suspend fun consultar(imagenes: List<Imagen>, pregunta: String, alActualizar: (String) -> Unit): String {
        val contenido = JSONArray()
        // Primero las imágenes de la biblioteca (siempre las mismas: quedan en caché), luego las de la reunión
        val deBiblioteca = imagenesBiblioteca(maximo = 6)
        deBiblioteca.forEachIndexed { i, (nombre, bloqueImagen) ->
            contenido.put(texto("Imagen de la biblioteca: $nombre"))
            if (i == deBiblioteca.lastIndex) {
                bloqueImagen.put("cache_control", JSONObject().put("type", "ephemeral").put("ttl", "1h"))
            }
            contenido.put(bloqueImagen)
        }
        imagenes.takeLast(3).forEach { imagen -> bloque(imagen)?.let { contenido.put(it) } }
        contenido.put(
            texto(
                buildString {
                    appendLine("Ahora es ${ZonedDateTime.now().toLocalDateTime().withNano(0)}.")
                    appendLine("<reunion>")
                    appendLine(SesionTrabajo.transcripcion().ifBlank { "(sin conversación todavía)" })
                    appendLine("</reunion>")
                    if (imagenes.isNotEmpty()) {
                        appendLine("Imágenes adjuntas, de la más vieja a la más nueva: " + imagenes.takeLast(3).joinToString { it.origen.descripcion } + ".")
                    }
                    appendLine(
                        pregunta.ifBlank {
                            if (imagenes.isEmpty()) "Según lo que se está hablando, ¿qué debería saber o decir ahora?"
                            else "¿Qué estoy viendo y qué debería decir o hacer, según lo que se está hablando?"
                        },
                    )
                },
            ),
        )
        val escrita = StringBuilder()
        transmitir(
            modelo = Ajustes.MODELO_EQUILIBRADO,
            esfuerzo = if (imagenes.isEmpty()) "low" else "medium",
            maxTokens = 4_000,
            sistema = sistema(MODO_CONSULTA, conBiblioteca = true),
            contenido = contenido,
        ) { trozo ->
            escrita.append(trozo)
            alActualizar(escrita.toString())
        }
        return escrita.toString().trim()
    }

    // ───────────────────────── Resumen final ─────────────────────────

    data class Revision(val titulo: String, val resumen: String, val compromisos: List<String>, val glosario: List<Pair<String, String>>)

    suspend fun resumir(transcripcion: String): Revision {
        val pedido = """
            Esta es la transcripción completa de una reunión de trabajo. Los nombres de los hablantes pueden ser genéricos ("Persona 2") y puede haber errores de transcripción.

            <transcripcion>
            ${transcripcion.takeLast(150_000)}
            </transcripcion>

            Responde SOLO con un objeto JSON válido, sin texto antes ni después, con esta forma:
            {"titulo": "máximo 8 palabras", "resumen": "5 a 8 frases con lo que se discutió y se decidió", "compromisos": ["Quién: qué, y para cuándo si se dijo"], "glosario": [{"termino": "…", "definicion": "una frase, en el contexto de esta reunión"}]}

            En compromisos incluye primero los míos (los de "Yo"). En el glosario pon términos técnicos, siglas o nombres internos que se mencionaron y que convenga repasar. Escribe en español.
        """.trimIndent()
        val escrita = StringBuilder()
        transmitir(
            modelo = Ajustes.MODELO_EQUILIBRADO,
            esfuerzo = "medium",
            maxTokens = 8_000,
            sistema = sistema(MODO_RESUMEN),
            contenido = JSONArray().put(texto(pedido)),
        ) { escrita.append(it) }
        return leerRevision(escrita.toString())
    }

    // ───────────────────────── Interno ─────────────────────────

    private suspend fun transmitir(
        modelo: String,
        esfuerzo: String,
        maxTokens: Int,
        sistema: String,
        contenido: JSONArray,
        alTexto: (String) -> Unit,
    ) {
        val inicio = System.currentTimeMillis()
        var primera = 0L
        var conAfinacion = true
        while (true) {
            val cuerpo = JSONObject()
                .put("model", modelo)
                .put("stream", true)
                .put("max_tokens", maxTokens)
                // El system casi no cambia entre llamadas: con caché, la respuesta arranca antes
                .put(
                    "system",
                    JSONArray().put(
                        JSONObject().put("type", "text").put("text", sistema)
                            // 1 hora: una reunión dura más que los 5 minutos de la caché normal
                            .put("cache_control", JSONObject().put("type", "ephemeral").put("ttl", "1h")),
                    ),
                )
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", contenido)))
            if (conAfinacion) {
                // Haiku sin pensamiento: lo que más se siente en una reunión es cuánto tarda la primera palabra
                PerfilModelo.de(modelo).pensamiento?.let { cuerpo.put("thinking", it) }
                cuerpo.put("output_config", JSONObject().put("effort", esfuerzo))
            }
            val ensamblador = Ensamblador()
            var emitio = false
            try {
                ClaudeApi.transmitir(ajustes.apiKey, cuerpo, emptyList()) { evento ->
                    val novedad = ensamblador.procesar(evento)
                    if (novedad is Ensamblador.Novedad.Texto) {
                        if (primera == 0L) primera = System.currentTimeMillis() - inicio
                        emitio = true
                        alTexto(novedad.delta)
                    }
                }
            } catch (e: ErrorApi) {
                val mensaje = e.message.orEmpty()
                val esDeAfinacion = e.codigo == 400 && conAfinacion && !emitio &&
                    ("thinking" in mensaje || "effort" in mensaje || "output_config" in mensaje)
                if (!esDeAfinacion) throw e
                Diario.info("Work · el modelo rechazó los ajustes de pensamiento; sigo sin ellos")
                conAfinacion = false
                continue
            }
            Diario.info(
                "Work · $modelo · primera palabra ${primera} ms · total ${System.currentTimeMillis() - inicio} ms · " +
                    "${ensamblador.tokensEntrada}+${ensamblador.tokensSalida} tokens",
            )
            return
        }
    }

    private fun sistema(modo: String, conBiblioteca: Boolean = false): String = buildString {
        appendLine(
            """
            Eres el copiloto de trabajo de ${ajustes.nombre.ifBlank { "la persona" }} durante reuniones y su día laboral. Te llega la transcripción en vivo de lo que se habla (con quién lo dijo; "Yo" es la persona a la que ayudas), imágenes que captura (fotos de pantalla con sus gafas, capturas del celular o del computador) y preguntas que te escribe en privado.

            Reglas que siempre aplican:
            - Usa todo el contexto a la vez: lo que se dijo, quién lo dijo, las imágenes y su memoria laboral. Nunca analices una imagen como si estuviera aislada de la conversación.
            - La transcripción puede tener errores: interpreta la intención.
            - Si algo no se puede saber con lo que tienes, dilo en una frase; no inventes datos, nombres ni cifras.
            """.trimIndent(),
        )
        appendLine()
        appendLine(modo)
        val memoria = MemoriaTrabajo.activo()
        if (memoria != null && memoria.texto.isNotBlank()) {
            appendLine()
            appendLine("<memoria_laboral nombre=\"${memoria.nombre}\">")
            appendLine(memoria.texto.take(60_000))
            appendLine("</memoria_laboral>")
        }
        if (conBiblioteca) {
            val pedazos = pedazosBiblioteca()
            val total = pedazos.sumOf { it.texto.length }
            // Si cabe, va toda (y queda en caché); si no, lo más relacionado con la reunión
            val elegidos = if (total <= PRESUPUESTO_BIBLIOTECA) {
                pedazos
            } else {
                Contexto.relevantes(pedazos, SesionTrabajo.transcripcion(minutos = 10), PRESUPUESTO_BIBLIOTECA)
            }
            if (elegidos.isNotEmpty()) {
                appendLine()
                appendLine("<biblioteca>")
                appendLine(Contexto.formatear(elegidos))
                appendLine("</biblioteca>")
            }
        }
    }

    /** Todos los textos de la biblioteca del contexto activo, partidos en pedazos. */
    private fun pedazosBiblioteca(): List<Contexto.Pedazo> {
        val perfil = MemoriaTrabajo.activo()?.id ?: return emptyList()
        return Biblioteca.de(perfil)
            .filter { it.estado == null && !it.fallo }
            .flatMap { doc -> Contexto.partir(doc.nombre, Biblioteca.texto(doc)) }
    }

    /** Las imágenes de la biblioteca del contexto activo, listas para Claude. */
    private fun imagenesBiblioteca(maximo: Int): List<Pair<String, JSONObject>> {
        val perfil = MemoriaTrabajo.activo()?.id ?: return emptyList()
        return Biblioteca.de(perfil)
            .filter { it.tipo == TipoDoc.IMAGEN && it.rutaImagen != null && !it.fallo }
            .take(maximo)
            .mapNotNull { doc ->
                runCatching {
                    doc.nombre to Resultado.bloqueImagen(Base64.encodeToString(File(doc.rutaImagen!!).readBytes(), Base64.NO_WRAP))
                }.getOrNull()
            }
    }

    // ───────────────────────── Preparar la biblioteca ─────────────────────────

    /** Ficha de una imagen de la biblioteca: así se puede encontrar por tema aunque Claude no la vea. */
    suspend fun describirImagen(nombre: String, jpeg: ByteArray): String = completar(
        contenido = JSONArray()
            .put(Resultado.bloqueImagen(Base64.encodeToString(jpeg, Base64.NO_WRAP)))
            .put(
                texto(
                    "Esta imagen es parte del material de trabajo (archivo \"$nombre\"). Escribe una ficha de 3 a 8 líneas: " +
                        "qué es y qué muestra en detalle (textos, nombres, cifras, componentes, flujos). Copia textos importantes tal cual. Sin introducción.",
                ),
            ),
        maxTokens = 1_200,
    )

    /** Un PDF pasado a markdown, una sola vez al cargarlo. */
    suspend fun convertirPdf(nombre: String, pdf: ByteArray): String = completar(
        contenido = JSONArray()
            .put(
                JSONObject().put("type", "document").put(
                    "source",
                    JSONObject().put("type", "base64").put("media_type", "application/pdf")
                        .put("data", Base64.encodeToString(pdf, Base64.NO_WRAP)),
                ),
            )
            .put(
                texto(
                    "Convierte este PDF (\"$nombre\") a markdown fiel y completo: todo el texto, las tablas como tablas de markdown " +
                        "y cada figura descrita en una línea. No resumas ni comentes. Si es muy largo, prioriza el contenido sobre el formato.",
                ),
            ),
        maxTokens = 16_000,
    )

    /** Notas de un video a partir de su transcripción y unos cuadros. */
    suspend fun digerirVideo(nombre: String, transcripcion: String, cuadros: List<Pair<Long, ByteArray>>): String {
        val contenido = JSONArray()
        cuadros.forEach { (ms, jpeg) ->
            contenido.put(texto("Cuadro en ${Contexto.tiempo(ms)}"))
            contenido.put(Resultado.bloqueImagen(Base64.encodeToString(jpeg, Base64.NO_WRAP)))
        }
        contenido.put(
            texto(
                buildString {
                    appendLine("Video: \"$nombre\".")
                    appendLine("<transcripcion>")
                    appendLine(transcripcion.ifBlank { "(sin audio o sin voz)" }.take(120_000))
                    appendLine("</transcripcion>")
                    appendLine(
                        "Escribe notas en markdown para usar como contexto de trabajo: un resumen de 3 a 5 líneas; los puntos clave; " +
                            "decisiones y pendientes si los hay; nombres, productos y términos que aparecen; qué se ve en pantalla en los cuadros " +
                            "(interfaces, diagramas, código, datos) con detalle; y si es un tutorial, los pasos. Usa títulos ##. Sin introducción.",
                    )
                },
            ),
        )
        return completar(contenido, maxTokens = 6_000, esfuerzo = "medium")
    }

    /** Una llamada sin streaming visible: devuelve el texto completo. */
    private suspend fun completar(contenido: JSONArray, maxTokens: Int, esfuerzo: String = "low"): String {
        val escrita = StringBuilder()
        transmitir(
            modelo = Ajustes.MODELO_EQUILIBRADO,
            esfuerzo = esfuerzo,
            maxTokens = maxTokens,
            sistema = "Preparas material de contexto de trabajo para un copiloto de reuniones. Escribe en español, salvo los textos que copies tal cual.",
            contenido = contenido,
        ) { escrita.append(it) }
        return escrita.toString().trim()
    }

    /** Las imágenes de los últimos [minutos], de la más reciente hacia atrás. */
    private fun imagenesRecientes(maximo: Int, minutos: Int = 10): List<JSONObject> {
        val desde = System.currentTimeMillis() - minutos * 60_000L
        return SesionTrabajo.imagenes.value.filter { it.hora >= desde }.takeLast(maximo).mapNotNull { bloque(it) }
    }

    private fun bloque(imagen: Imagen): JSONObject? = runCatching {
        Resultado.bloqueImagen(Base64.encodeToString(jpegListo(File(imagen.ruta)), Base64.NO_WRAP))
    }.onFailure { Diario.error("No pude leer la imagen", it) }.getOrNull()

    private fun texto(contenido: String) = JSONObject().put("type", "text").put("text", contenido)

    companion object {
        /** Cuánto de la biblioteca cabe entero en Orientar y preguntas (~40 mil tokens). */
        private const val PRESUPUESTO_BIBLIOTECA = 160_000

        /** 1568 px es lo máximo que Claude aprovecha; más grande solo pesa más. */
        private const val LADO = 1568

        /** Reduce y convierte a JPEG si hace falta (un screenshot de Mac en PNG pesa varios MB). */
        fun jpegListo(archivo: File): ByteArray {
            val bytes = archivo.readBytes()
            val limites = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, limites)
            val esJpeg = bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
            if (esJpeg && max(limites.outWidth, limites.outHeight) <= LADO && bytes.size < 1_500_000) return bytes
            var muestreo = 1
            while (max(limites.outWidth, limites.outHeight) / (muestreo * 2) >= LADO) muestreo *= 2
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = muestreo })
                ?: return bytes
            val escala = minOf(1f, LADO.toFloat() / max(bitmap.width, bitmap.height))
            val final = if (escala < 1f) {
                android.graphics.Bitmap.createScaledBitmap(bitmap, (bitmap.width * escala).toInt(), (bitmap.height * escala).toInt(), true)
            } else {
                bitmap
            }
            return ByteArrayOutputStream().also { final.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
        }

        private val MODO_SUGERIR = """
            Tarea ahora: proponer qué decir en la reunión, ya mismo.
            - Escribe como habla esta persona: natural, humano, con interés genuino. Nada que suene a texto generado por IA: sin frases de relleno, sin "¡Excelente pregunta!", sin listas.
            - Responde en el idioma en que se está hablando la reunión (si la pregunta fue en inglés, en inglés).
            - Cada opción: una a tres frases, que se puedan decir tal cual en voz alta.
            - Si falta un dato para responder bien, la alternativa puede ser una pregunta corta para pedirlo.
            - Respeta el formato SUGERIDA: / ALTERNATIVA: sin nada más.
        """.trimIndent()

        private val MODO_CONSULTA = """
            Tarea ahora: responder lo que la persona te pregunta en privado y, si hay imágenes, explicarlas en el contexto de la reunión.
            - Empieza por lo útil: qué es, qué está mal o qué importa, y qué decir o hacer. Máximo 6 frases o 5 viñetas cortas; se lee de reojo en medio de una reunión.
            - Si es código, un error, una petición HTTP, un log, una pantalla de Azure DevOps, Figma o una terminal: identifica el problema concreto y la causa más probable.
            - Una foto de las gafas es una foto física de una pantalla o del entorno (puede tener reflejos o ángulo): lee con cuidado y avisa si algo no se alcanza a leer. Un screenshot del celular o del Mac son los píxeles exactos.
            - Si al final conviene, agrega en una línea "Para decir:" con una frase lista para la reunión, en el idioma de la reunión.
            - Responde en español salvo que te pidan otro idioma.
        """.trimIndent()

        private val MODO_RESUMEN = "Tarea ahora: revisar la reunión ya terminada y devolver solo el JSON pedido."

        /** Parte el texto "SUGERIDA: … ALTERNATIVA: …" aunque llegue a medias. Lógica pura, con pruebas. */
        fun partirSugerencia(texto: String): Pair<String, String> {
            val marcaSugerida = Regex("(?i)\\*{0,2}sugerida\\*{0,2}\\s*:\\*{0,2}")
            val marcaAlternativa = Regex("(?i)\\*{0,2}alternativa\\*{0,2}\\s*:\\*{0,2}")
            val inicioS = marcaSugerida.find(texto)
            val inicioA = marcaAlternativa.find(texto)
            val sugerida = when {
                inicioS == null -> if (inicioA == null) "" else texto.substring(0, inicioA.range.first)
                inicioA != null && inicioA.range.first > inicioS.range.last -> texto.substring(inicioS.range.last + 1, inicioA.range.first)
                else -> texto.substring(inicioS.range.last + 1)
            }
            val alternativa = inicioA?.let { texto.substring(it.range.last + 1) }.orEmpty()
            return limpiar(sugerida) to limpiar(alternativa)
        }

        private fun limpiar(texto: String) = texto.trim().trim('"', '“', '”', '*', ' ', '\n').trim()

        /** Lee el JSON del resumen aunque venga con texto alrededor o en un bloque de código. */
        fun leerRevision(texto: String): Revision {
            val inicio = texto.indexOf('{')
            val fin = texto.lastIndexOf('}')
            val json = (if (inicio >= 0 && fin > inicio) runCatching { JSONObject(texto.substring(inicio, fin + 1)) }.getOrNull() else null)
                ?: return Revision("Reunión", texto.trim(), emptyList(), emptyList())
            val compromisos = json.optJSONArray("compromisos")
            val glosario = json.optJSONArray("glosario")
            return Revision(
                titulo = json.optString("titulo").ifBlank { "Reunión" },
                resumen = json.optString("resumen"),
                compromisos = if (compromisos == null) emptyList() else (0 until compromisos.length()).map { compromisos.optString(it) }.filter { it.isNotBlank() },
                glosario = if (glosario == null) {
                    emptyList()
                } else {
                    (0 until glosario.length()).mapNotNull { i ->
                        val o = glosario.optJSONObject(i) ?: return@mapNotNull null
                        o.optString("termino") to o.optString("definicion")
                    }.filter { it.first.isNotBlank() }
                },
            )
        }

        /**
         * ¿Vale la pena sugerir una respuesta a lo que se acaba de decir? Lógica pura, con pruebas.
         * Sí cuando parece una pregunta o te mencionan por tu nombre; no si lo dijiste tú.
         */
        fun ameritaSugerencia(texto: String, esMio: Boolean, nombre: String): Boolean {
            if (esMio) return false
            val t = texto.lowercase()
            if (t.split(' ').count { it.isNotBlank() } < 3) return false
            if ('?' in t || '¿' in t) return true
            val nombreCorto = nombre.trim().split(' ').firstOrNull()?.lowercase().orEmpty()
            if (nombreCorto.length >= 3 && Regex("\\b${Regex.escape(nombreCorto)}\\b").containsMatchIn(t)) return true
            return PREGUNTAS.any { it.containsMatchIn(t) }
        }

        private val PREGUNTAS = listOf(
            Regex("^(what|how|why|when|where|who|which|can you|could you|would you|do you|did you|are you|is there|any thoughts|thoughts on)\\b"),
            Regex("\\b(can you|could you|would you mind|do you think|what do you think|any update|any updates|let us know|walk us through)\\b"),
            Regex("^(qué|que|cómo|como|por qué|cuándo|dónde|quién|cuál|puedes|podrías|me cuentas|tienes)\\b"),
            Regex("\\b(qué opinas|qué piensas|nos cuentas|me puedes|puedes revisar|tienes alguna)\\b"),
        )
    }
}
