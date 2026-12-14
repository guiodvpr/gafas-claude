package dev.david.gafas.trabajo

import dev.david.gafas.nucleo.Diario
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/**
 * TRANSCRIPCIÓN EN TIEMPO REAL CON HABLANTES (Deepgram, por WebSocket).
 *
 * Por qué Deepgram: Claude no recibe audio, así que hace falta un motor de voz a texto.
 * Deepgram transcribe mientras se habla, separa las voces (diarización) y con
 * language=multi entiende español e inglés mezclados en la misma reunión.
 *
 * Cómo funciona:
 *  - Se abre un WebSocket y se le mandan los pedazos de audio crudo (PCM 16 kHz) tal cual salen del micrófono.
 *  - Deepgram devuelve "Results": parciales (van cambiando) y finales (ya no cambian), con cada palabra
 *    etiquetada con su hablante (0, 1, 2…).
 *  - "UtteranceEnd" avisa que alguien terminó de hablar: buen momento para sugerir una respuesta.
 *  - En pausa no se manda audio, pero sí un "KeepAlive" cada pocos segundos para que no cierre la conexión.
 */
class Deepgram(
    private val llave: String,
    private val idioma: String,
    private val terminos: List<String>,
    private val alEvento: (Evento) -> Unit,
) {
    sealed interface Evento {
        /** Lo que se está diciendo, provisional. */
        data class Parcial(val trozos: List<Trozo>) : Evento

        /** Texto definitivo, partido por hablante. */
        data class Final(val trozos: List<Trozo>) : Evento

        /** Alguien terminó de hablar (pausa larga). */
        data object FinDeTurno : Evento

        data class Estado(val conectado: Boolean, val mensaje: String) : Evento
    }

    /** Un pedazo continuo de texto dicho por un mismo hablante. */
    data class Trozo(val hablante: Int?, val texto: String, val inicio: Double, val fin: Double)

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // un WebSocket vive todo lo que dure la reunión
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var abierto = false
    @Volatile private var cerrando = false
    /**
     * Si Deepgram rechaza la conexión (400), se va bajando de nivel hasta que acepte:
     * 0 = todo · 1 = parámetro de hablantes anterior · 2 = sin palabras clave · 3 = sin pistas de idioma.
     */
    @Volatile private var compatibilidad = 0
    @Volatile private var intentos = 0

    /** Segundos de audio enviados: es el reloj con el que Deepgram marca las palabras. */
    @Volatile var segundosEnviados = 0.0
        private set
    private var desfase = 0.0

    fun conectar() {
        cerrando = false
        val peticion = Request.Builder()
            .url(direccion(idioma, terminos, compatibilidad))
            .header("Authorization", "Token $llave")
            .build()
        socket = http.newWebSocket(peticion, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                abierto = true
                intentos = 0
                // Cada conexión nueva arranca su reloj en cero: se corrige para que los tiempos sigan creciendo
                desfase = segundosEnviados
                alEvento(Evento.Estado(true, "Transcribiendo"))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                interpretar(text, desfase)?.let(alEvento)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                abierto = false
                val codigo = response?.code
                Diario.error("Deepgram: fallo de conexión (${codigo ?: "sin respuesta"})", t)
                if (cerrando) return
                when {
                    codigo == 401 || codigo == 403 -> {
                        alEvento(Evento.Estado(false, "La llave de Deepgram no es válida. Revísala en Ajustes → Work."))
                        return
                    }
                    // Algún parámetro no le gustó (la API los va cambiando): se reintenta con menos
                    codigo == 400 && compatibilidad < 3 -> {
                        compatibilidad++
                        Diario.info("Deepgram: reintento con compatibilidad $compatibilidad")
                    }
                    codigo == 402 -> {
                        alEvento(Evento.Estado(false, "La cuenta de Deepgram no tiene saldo."))
                        return
                    }
                }
                reconectar()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                abierto = false
                if (!cerrando) reconectar()
            }
        })
    }

    private fun reconectar() {
        intentos++
        if (intentos > 8) {
            alEvento(Evento.Estado(false, "Se perdió la transcripción. Revisa la conexión a internet."))
            return
        }
        alEvento(Evento.Estado(false, "Reconectando la transcripción…"))
        val espera = minOf(500L * intentos * intentos, 15_000L)
        Thread {
            Thread.sleep(espera)
            if (!cerrando) conectar()
        }.start()
    }

    /** Manda un pedazo de audio. Se llama desde el hilo del micrófono. */
    fun enviar(audio: ByteArray, largo: Int) {
        segundosEnviados += largo / BYTES_POR_SEGUNDO
        val activo = socket ?: return
        if (abierto) activo.send(audio.toByteString(0, largo))
    }

    /** En pausa: mantiene viva la conexión sin mandar audio. */
    fun mantenerViva() {
        if (abierto) socket?.send("""{"type":"KeepAlive"}""")
    }

    /** Pide los resultados pendientes y cierra. */
    fun cerrar() {
        cerrando = true
        socket?.let {
            runCatching { it.send("""{"type":"CloseStream"}""") }
            it.close(1000, "fin")
        }
        socket = null
        abierto = false
    }

    companion object {
        private const val BYTES_POR_SEGUNDO = 32_000.0 // 16 kHz × 16 bits mono

        fun direccion(idioma: String, terminos: List<String>, compatibilidad: Int = 0): String = buildString {
            append("wss://api.deepgram.com/v1/listen?model=nova-3")
            append("&language=").append(idioma)
            if (idioma == "multi" && compatibilidad < 3) append("&language_hint=es&language_hint=en")
            append(if (compatibilidad >= 1) "&diarize=true" else "&diarize_model=latest")
            append("&encoding=linear16&sample_rate=16000&channels=1")
            append("&interim_results=true&smart_format=true&punctuate=true")
            append("&endpointing=300&utterance_end_ms=1000&vad_events=true")
            // Palabras propias de tu trabajo (nombres, productos) para que las escriba bien
            if (compatibilidad < 2) terminos.take(40).forEach { append("&keyterm=").append(java.net.URLEncoder.encode(it, "UTF-8")) }
        }

        /**
         * Transcribe un archivo completo (el audio de un video de la biblioteca), de una sola vez.
         * Devuelve líneas "[m:ss] Persona N: texto".
         */
        fun transcribirArchivo(llave: String, archivo: File, tipo: String, idioma: String): String {
            var diarizar = true
            while (true) {
                val direccion = buildString {
                    append("https://api.deepgram.com/v1/listen?model=nova-3&smart_format=true&punctuate=true&utterances=true")
                    append("&language=").append(idioma)
                    if (diarizar) append("&diarize=true")
                }
                val conexion = (URL(direccion).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = 300_000 // una hora de audio puede tardar un rato
                    doOutput = true
                    setRequestProperty("Authorization", "Token $llave")
                    setRequestProperty("Content-Type", tipo)
                    setFixedLengthStreamingMode(archivo.length())
                }
                try {
                    archivo.inputStream().use { entrada -> conexion.outputStream.use { entrada.copyTo(it, 64 * 1024) } }
                    val codigo = conexion.responseCode
                    if (codigo == 400 && diarizar) {
                        diarizar = false
                        continue
                    }
                    if (codigo !in 200..299) {
                        val detalle = runCatching { conexion.errorStream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
                        throw IOException(
                            when (codigo) {
                                401, 403 -> "La llave de Deepgram no es válida."
                                402 -> "La cuenta de Deepgram no tiene saldo."
                                else -> "Deepgram respondió $codigo: ${detalle.take(200)}"
                            },
                        )
                    }
                    return leerArchivo(conexion.inputStream.bufferedReader().readText())
                } finally {
                    conexion.disconnect()
                }
            }
        }

        /** Lee la respuesta de una transcripción de archivo. Lógica pura, con pruebas. */
        fun leerArchivo(json: String): String {
            val resultados = runCatching { JSONObject(json) }.getOrNull()?.optJSONObject("results") ?: return ""
            val frases = resultados.optJSONArray("utterances")
            if (frases != null && frases.length() > 0) {
                return (0 until frases.length()).mapNotNull { i ->
                    val frase = frases.optJSONObject(i) ?: return@mapNotNull null
                    val texto = frase.optString("transcript").trim()
                    if (texto.isEmpty()) return@mapNotNull null
                    val quien = if (frase.has("speaker")) "Persona ${frase.optInt("speaker") + 1}: " else ""
                    "[${Contexto.tiempo((frase.optDouble("start", 0.0) * 1000).toLong())}] $quien$texto"
                }.joinToString("\n")
            }
            return resultados.optJSONArray("channels")?.optJSONObject(0)?.optJSONArray("alternatives")
                ?.optJSONObject(0)?.optString("transcript").orEmpty().trim()
        }

        /**
         * Convierte un mensaje de Deepgram en un evento. Lógica pura, con pruebas automáticas.
         * Las palabras seguidas de un mismo hablante se juntan en un [Trozo].
         */
        fun interpretar(mensaje: String, desfase: Double = 0.0): Evento? {
            val json = runCatching { JSONObject(mensaje) }.getOrNull() ?: return null
            return when (json.optString("type")) {
                "UtteranceEnd" -> Evento.FinDeTurno
                "Results" -> {
                    val alternativa = json.optJSONObject("channel")?.optJSONArray("alternatives")?.optJSONObject(0) ?: return null
                    val palabras = alternativa.optJSONArray("words")
                    val trozos = mutableListOf<Trozo>()
                    if (palabras != null && palabras.length() > 0) {
                        var actual: Int? = null
                        var texto = StringBuilder()
                        var inicio = 0.0
                        var fin = 0.0
                        for (i in 0 until palabras.length()) {
                            val p = palabras.optJSONObject(i) ?: continue
                            val hablante = if (p.has("speaker")) p.optInt("speaker") else null
                            val palabra = p.optString("punctuated_word").ifEmpty { p.optString("word") }
                            if (texto.isNotEmpty() && hablante != actual) {
                                trozos += Trozo(actual, texto.toString(), inicio + desfase, fin + desfase)
                                texto = StringBuilder()
                            }
                            if (texto.isEmpty()) {
                                actual = hablante
                                inicio = p.optDouble("start", 0.0)
                            }
                            if (texto.isNotEmpty()) texto.append(' ')
                            texto.append(palabra)
                            fin = p.optDouble("end", inicio)
                        }
                        if (texto.isNotEmpty()) trozos += Trozo(actual, texto.toString(), inicio + desfase, fin + desfase)
                    } else {
                        val texto = alternativa.optString("transcript").trim()
                        if (texto.isNotEmpty()) {
                            val inicio = json.optDouble("start", 0.0) + desfase
                            trozos += Trozo(null, texto, inicio, inicio + json.optDouble("duration", 0.0))
                        }
                    }
                    if (json.optBoolean("is_final")) Evento.Final(trozos) else Evento.Parcial(trozos)
                }
                else -> null
            }
        }
    }
}
