package dev.david.gafas.trabajo

import java.text.Normalizer
import kotlin.math.ln

/**
 * ESCOGER QUÉ PARTE DE LA BIBLIOTECA LEE CLAUDE. Lógica pura, con pruebas automáticas.
 *
 * El problema: la biblioteca puede tener decenas de documentos, y mandarlo todo en cada
 * sugerencia la haría lenta. La solución clásica (RAG) usa "embeddings"; aquí basta algo más
 * simple y sin red: partir los documentos en pedazos y quedarse con los que comparten más
 * palabras poco comunes con lo que se está hablando. "Sprint" en un documento de sprints no
 * dice nada; "Kubernetes" en uno de 20 pedazos dice mucho. Eso es TF-IDF en una línea.
 */
object Contexto {
    /** Un pedazo de un documento, de unos cientos de caracteres. */
    data class Pedazo(val documento: String, val texto: String)

    /** Parte por párrafos y títulos, juntándolos hasta [tamano] caracteres. */
    fun partir(documento: String, texto: String, tamano: Int = 900): List<Pedazo> {
        val bloques = texto.replace("\r\n", "\n")
            .split(Regex("\n\\s*\n|\n(?=#{1,6} )"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val pedazos = mutableListOf<Pedazo>()
        val actual = StringBuilder()
        for (bloque in bloques) {
            // Un párrafo gigante se corta a la fuerza
            val partes = if (bloque.length > tamano) bloque.chunked(tamano) else listOf(bloque)
            for (parte in partes) {
                if (actual.isNotEmpty() && actual.length + parte.length + 2 > tamano) {
                    pedazos += Pedazo(documento, actual.toString())
                    actual.clear()
                }
                if (actual.isNotEmpty()) actual.append("\n\n")
                actual.append(parte)
            }
        }
        if (actual.isNotEmpty()) pedazos += Pedazo(documento, actual.toString())
        return pedazos
    }

    /** Palabras que sirven para buscar: sin tildes, en minúscula, de 4 letras o más y sin relleno. */
    fun palabras(texto: String): Set<String> {
        val sinTildes = Normalizer.normalize(texto.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return Regex("[a-z0-9][a-z0-9_.-]*[a-z0-9]|[a-z0-9]").findAll(sinTildes)
            .map { it.value }
            .filter { it.length >= 4 && it !in VACIAS }
            .toSet()
    }

    /**
     * Los pedazos más relacionados con [consulta], sin pasar de [presupuesto] caracteres.
     * Si nada coincide, no devuelve nada: mejor sin contexto que con contexto al azar.
     */
    fun relevantes(pedazos: List<Pedazo>, consulta: String, presupuesto: Int): List<Pedazo> {
        val buscadas = palabras(consulta)
        if (buscadas.isEmpty() || pedazos.isEmpty()) return emptyList()
        val porPedazo = pedazos.map { palabras(it.texto) }
        // En cuántos pedazos aparece cada palabra: las raras pesan más
        val frecuencia = HashMap<String, Int>()
        porPedazo.forEach { set -> set.forEach { if (it in buscadas) frecuencia[it] = (frecuencia[it] ?: 0) + 1 } }
        val total = pedazos.size.toDouble()
        val puntajes = porPedazo.map { set ->
            set.filter { it in buscadas }.sumOf { ln(1 + total / (frecuencia[it] ?: 1)) }
        }
        val elegidos = mutableListOf<Pedazo>()
        var usado = 0
        for (i in puntajes.indices.sortedByDescending { puntajes[it] }) {
            if (puntajes[i] <= 0.0) break
            val pedazo = pedazos[i]
            if (usado + pedazo.texto.length > presupuesto) continue
            elegidos += pedazo
            usado += pedazo.texto.length
        }
        return elegidos
    }

    /** Arma el bloque de texto para Claude, agrupado por documento. */
    fun formatear(pedazos: List<Pedazo>): String =
        pedazos.groupBy { it.documento }.entries.joinToString("\n\n") { (documento, lista) ->
            "<documento nombre=\"$documento\">\n" + lista.joinToString("\n…\n") { it.texto } + "\n</documento>"
        }

    /** 75000 → "1:15". */
    fun tiempo(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private val VACIAS = setOf(
        // español
        "para", "como", "pero", "este", "esta", "esto", "estos", "estas", "porque", "cuando", "donde", "tambien",
        "entonces", "tiene", "tienen", "puede", "pueden", "hacer", "sobre", "entre", "desde", "hasta", "todo",
        "todos", "toda", "todas", "algo", "nada", "bueno", "listo", "vamos", "creo", "digo", "pues", "ahora",
        "aqui", "alla", "solo", "bien", "estoy", "esta", "estan", "eso", "seria", "hay", "ser", "muy", "mas",
        // inglés
        "that", "this", "with", "have", "from", "they", "what", "when", "where", "which", "there", "their",
        "about", "would", "could", "should", "will", "just", "like", "know", "think", "yeah", "okay", "right",
        "been", "were", "your", "some", "also", "then", "than", "into", "here", "going", "want", "need",
        "really", "maybe", "thing", "things", "gonna", "kind", "sure", "make", "well", "does", "doing",
    )
}
