package dev.david.gafas.trabajo

/**
 * ¿En qué idioma va la reunión? Cuenta palabras muy comunes de cada idioma.
 * Sirve para decirle a Claude de forma explícita en qué idioma responder: si solo se lo
 * sugiere, el pedido (escrito en español) lo arrastra al español. Lógica pura, con pruebas.
 */
object Idioma {
    const val INGLES = "inglés"
    const val ESPANOL = "español"

    // Sin palabras que existen en los dos ("a", "no", "me", "son"…) para que no confundan
    private val ingles = setOf(
        "the", "you", "your", "to", "is", "are", "was", "were", "what", "how", "why", "when", "where", "who",
        "which", "can", "could", "would", "should", "will", "we", "it", "this", "that", "do", "does", "did",
        "for", "of", "and", "on", "with", "have", "has", "be", "about", "there", "they", "think", "if", "just",
        "so", "i'm", "it's", "don't", "let's", "our", "any", "all", "us", "here", "update", "thanks", "okay",
    )
    private val espanol = setOf(
        "el", "la", "los", "las", "de", "del", "que", "qué", "y", "en", "por", "para", "con", "una", "un", "es",
        "está", "están", "se", "lo", "como", "cómo", "pero", "mi", "tu", "nos", "al", "ya", "sí", "muy",
        "también", "cuál", "cuándo", "dónde", "porque", "hay", "eso", "esto", "vamos", "tienes", "puedes",
        "gracias", "listo", "bueno", "entonces",
    )

    fun detectar(texto: String): String? {
        val palabras = Regex("[\\p{L}'’]+").findAll(texto.lowercase()).map { it.value.replace('’', '\'') }.toList()
        val en = palabras.count { it in ingles }
        val es = palabras.count { it in espanol }
        return when {
            en == 0 && es == 0 -> null
            en > 0 && es == 0 -> INGLES
            es > 0 && en == 0 -> ESPANOL
            en >= es * 2 -> INGLES
            es >= en * 2 -> ESPANOL
            else -> null
        }
    }
}
