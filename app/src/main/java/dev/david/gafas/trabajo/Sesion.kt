package dev.david.gafas.trabajo

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Una frase de la reunión, ya atribuida a quien la dijo. */
data class Segmento(
    val id: Long,
    /** Índice de hablante que da la transcripción (0, 1, 2…); null si el motor no separa voces. */
    val hablante: Int?,
    val texto: String,
    /** Segundo de la reunión en que empezó (reloj de la transcripción). */
    val inicio: Double,
    val fin: Double,
    val hora: Long = System.currentTimeMillis(),
)

enum class Origen(val etiqueta: String, val descripcion: String) {
    GAFAS("Gafas", "foto tomada con la cámara de las gafas"),
    CELULAR("Celular", "screenshot del celular"),
    MAC("Mac", "screenshot del computador"),
}

/** Una imagen que entró a la sesión: foto de las gafas, captura del celular o del Mac. */
data class Imagen(val id: Long, val ruta: String, val origen: Origen, val hora: Long = System.currentTimeMillis())

/** Lo que el copiloto propone decir. Se va llenando mientras Claude escribe. */
data class Sugerencia(
    /** A qué responde: la pregunta que se oyó o lo que escribiste. */
    val motivo: String,
    val sugerida: String = "",
    val alternativa: String = "",
    val lista: Boolean = false,
    val error: String? = null,
)

/** El análisis visual: imagen + conversación + contexto laboral. */
/** Respuesta a una pregunta privada o a una imagen, con el contexto de la reunión. */
data class Orientacion(val imagenes: List<Imagen>, val pregunta: String, val texto: String = "", val lista: Boolean = false, val error: String? = null)

enum class EstadoReunion(val etiqueta: String) {
    APAGADA("Sin reunión"),
    CONECTANDO("Conectando…"),
    ESCUCHANDO("Escuchando"),
    PAUSADA("En pausa"),
    TERMINANDO("Generando el resumen…"),
    ERROR("Necesita atención"),
    ;

    val activa: Boolean get() = this == CONECTANDO || this == ESCUCHANDO || this == PAUSADA
}

/**
 * LA MEMORIA DE LA REUNIÓN EN CURSO. Es el punto donde se juntan todas las fuentes:
 * lo que se oye (con quién lo dijo), las imágenes que entran y lo que preguntas.
 * El copiloto de respuestas y el visual leen de aquí, por eso nunca analizan una
 * imagen sin saber de qué se venía hablando.
 */
object SesionTrabajo {
    val estado = MutableStateFlow(EstadoReunion.APAGADA)
    val detalle = MutableStateFlow("")
    val segmentos = MutableStateFlow<List<Segmento>>(emptyList())

    /** Lo que se está diciendo ahora mismo y todavía no es definitivo. */
    val parcial = MutableStateFlow<Segmento?>(null)
    val imagenes = MutableStateFlow<List<Imagen>>(emptyList())
    val sugerencia = MutableStateFlow<Sugerencia?>(null)
    val orientacion = MutableStateFlow<Orientacion?>(null)

    /** Nombres que les pusiste a los hablantes (0 → "Meena"). */
    val nombres = MutableStateFlow<Map<Int, String>>(emptyMap())

    /** Cuál hablante eres tú. Se adivina por el volumen (tu voz suena más fuerte en las gafas) o lo marcas tú. */
    val yo = MutableStateFlow<Int?>(null)
    private var yoManual = false

    val inicio = MutableStateFlow(0L)

    private var siguienteId = 1L
    private val volumen = Volumenes()

    fun empezar() {
        segmentos.value = emptyList()
        parcial.value = null
        imagenes.value = emptyList()
        sugerencia.value = null
        orientacion.value = null
        nombres.value = emptyMap()
        yo.value = null
        yoManual = false
        volumen.reiniciar()
        inicio.value = System.currentTimeMillis()
    }

    @Synchronized
    fun nuevoId(): Long = siguienteId++

    fun agregarFinal(hablante: Int?, texto: String, inicioSeg: Double, finSeg: Double): Segmento? {
        val limpio = texto.trim()
        if (limpio.isEmpty()) return null
        val anterior = segmentos.value.lastOrNull()
        // Si el mismo hablante sigue hablando, se pega a su frase anterior: se lee como un párrafo
        if (anterior != null && anterior.hablante == hablante && inicioSeg - anterior.fin < 1.5 && anterior.texto.length < 400) {
            val unido = anterior.copy(texto = anterior.texto + " " + limpio, fin = finSeg)
            segmentos.update { it.dropLast(1) + unido }
            return unido
        }
        val nuevo = Segmento(nuevoId(), hablante, limpio, inicioSeg, finSeg)
        segmentos.update { (it + nuevo).takeLast(MAXIMO_SEGMENTOS) }
        return nuevo
    }

    fun agregarImagen(ruta: String, origen: Origen): Imagen {
        val imagen = Imagen(nuevoId(), ruta, origen)
        imagenes.update { (it + imagen).takeLast(30) }
        return imagen
    }

    fun nombrar(hablante: Int, nombre: String) {
        nombres.update { it + (hablante to nombre.trim()) }
    }

    fun marcarYo(hablante: Int?) {
        yoManual = hablante != null
        yo.value = hablante
    }

    fun nombreDe(hablante: Int?): String = when {
        hablante == null -> "Alguien"
        hablante == yo.value -> "Yo"
        else -> nombres.value[hablante]?.takeIf { it.isNotBlank() } ?: "Persona ${hablante + 1}"
    }

    /** Lo que pasó en los últimos [minutos], listo para dárselo a Claude. */
    fun transcripcion(minutos: Int = 8, maxCaracteres: Int = 12_000): String {
        val desde = System.currentTimeMillis() - minutos * 60_000L
        val lineas = segmentos.value.filter { it.hora >= desde }.map { "${nombreDe(it.hablante)}: ${it.texto}" }
        val texto = lineas.joinToString("\n")
        return if (texto.length <= maxCaracteres) texto else "…" + texto.takeLast(maxCaracteres)
    }

    /** La transcripción completa, para el resumen final. */
    fun transcripcionCompleta(): String = segmentos.value.joinToString("\n") { "${nombreDe(it.hablante)}: ${it.texto}" }

    // ───── Adivinar quién eres por el volumen ─────

    /** El micrófono reporta el volumen de cada pedazo de 100 ms, con su segundo dentro de la transcripción. */
    fun registrarVolumen(segundo: Double, nivel: Float) = volumen.registrar(segundo, nivel)

    /** Con cada frase definitiva se suma cuánto sonó ese hablante. Tras unas frases, el más fuerte eres tú. */
    fun atribuirVolumen(hablante: Int?, inicioSeg: Double, finSeg: Double) {
        if (hablante == null || yoManual) return
        volumen.atribuir(hablante, inicioSeg, finSeg)
        volumen.masFuerte()?.let { if (it != yo.value) yo.value = it }
    }

    private const val MAXIMO_SEGMENTOS = 2_000
}

/**
 * Lleva la cuenta del volumen por hablante. Lógica pura: tiene pruebas automáticas.
 *
 * La idea: el micrófono de las gafas está a centímetros de tu boca y a metros de los demás,
 * así que tu voz llega mucho más fuerte. Promediando el volumen de lo que dijo cada uno,
 * el más fuerte, con suficiente margen, eres tú.
 */
class Volumenes {
    private val niveles = ArrayDeque<Pair<Double, Float>>()
    private val suma = HashMap<Int, Double>()
    private val cuenta = HashMap<Int, Int>()

    fun reiniciar() {
        niveles.clear()
        suma.clear()
        cuenta.clear()
    }

    @Synchronized
    fun registrar(segundo: Double, nivel: Float) {
        niveles.addLast(segundo to nivel)
        while (niveles.size > 3_000) niveles.removeFirst() // ~5 minutos de historia
    }

    @Synchronized
    fun atribuir(hablante: Int, inicio: Double, fin: Double) {
        val tramo = niveles.filter { it.first >= inicio - 0.05 && it.first <= fin + 0.05 }
        if (tramo.isEmpty()) return
        suma[hablante] = (suma[hablante] ?: 0.0) + tramo.sumOf { it.second.toDouble() }
        cuenta[hablante] = (cuenta[hablante] ?: 0) + tramo.size
    }

    /** El hablante con más volumen, solo si hay datos suficientes y una diferencia clara (×1,6). */
    @Synchronized
    fun masFuerte(): Int? {
        val promedios = cuenta.filter { it.value >= 20 }.mapValues { (h, n) -> (suma[h] ?: 0.0) / n }
        if (promedios.size < 2) return null
        val ordenados = promedios.entries.sortedByDescending { it.value }
        val primero = ordenados[0]
        val segundo = ordenados[1]
        return if (primero.value >= segundo.value * 1.6) primero.key else null
    }
}
