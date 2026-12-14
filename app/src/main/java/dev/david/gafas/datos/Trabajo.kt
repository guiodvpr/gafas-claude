package dev.david.gafas.datos

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * Un contexto de trabajo: lo que Claude necesita saber para ayudarte en ese frente.
 * Puedes tener varios (un cliente, otro proyecto…) y uno activo.
 */
data class PerfilTrabajo(val id: Int, val nombre: String, val texto: String, val terminos: String)

/** MEMORIA LABORAL. Se edita en Work → Memoria y viaja en cada pedido al copiloto. */
object MemoriaTrabajo {
    private var almacen: Almacen? = null
    val perfiles = MutableStateFlow<List<PerfilTrabajo>>(emptyList())
    val activoId = MutableStateFlow(0)

    fun iniciar(context: Context) {
        if (almacen != null) return
        val nuevo = Almacen(context, "memoria_trabajo.json")
        almacen = nuevo
        val guardado = nuevo.leer()
        // Posición 0: cuál está activo. Del 1 en adelante, los perfiles.
        activoId.value = guardado.optJSONObject(0)?.optInt("activo") ?: 0
        perfiles.value = (1 until guardado.length()).mapNotNull { i ->
            val o = guardado.optJSONObject(i) ?: return@mapNotNull null
            PerfilTrabajo(o.optInt("id"), o.optString("nombre"), o.optString("texto"), o.optString("terminos"))
        }
        if (perfiles.value.isEmpty()) {
            perfiles.value = listOf(PerfilTrabajo(1, "Mi trabajo", PLANTILLA, ""))
            activoId.value = 1
            persistir()
        }
    }

    fun activo(): PerfilTrabajo? = perfiles.value.firstOrNull { it.id == activoId.value } ?: perfiles.value.firstOrNull()

    /** Nombres, productos y siglas: Deepgram los escribe bien si los conoce de antemano. */
    fun terminos(): List<String> = activo()?.terminos.orEmpty()
        .split(',', '\n').map { it.trim() }.filter { it.length in 2..50 }.distinct()

    fun guardar(perfil: PerfilTrabajo) {
        perfiles.update { lista -> if (lista.any { it.id == perfil.id }) lista.map { if (it.id == perfil.id) perfil else it } else lista + perfil }
        persistir()
    }

    fun nuevo(): PerfilTrabajo {
        val perfil = PerfilTrabajo((perfiles.value.maxOfOrNull { it.id } ?: 0) + 1, "Nuevo contexto", PLANTILLA, "")
        perfiles.update { it + perfil }
        activoId.value = perfil.id
        persistir()
        return perfil
    }

    fun activar(id: Int) {
        activoId.value = id
        persistir()
    }

    fun borrar(id: Int) {
        if (perfiles.value.size <= 1) return
        perfiles.update { lista -> lista.filterNot { it.id == id } }
        if (activoId.value == id) activoId.value = perfiles.value.first().id
        Biblioteca.borrarDe(id)
        persistir()
    }

    private fun persistir() {
        val lista = JSONArray().put(JSONObject().put("activo", activoId.value))
        perfiles.value.forEach {
            lista.put(JSONObject().put("id", it.id).put("nombre", it.nombre).put("texto", it.texto).put("terminos", it.terminos))
        }
        almacen?.guardar(lista)
    }

    private val PLANTILLA = """
        Mi rol:
        Empresa y producto:
        Equipo (nombre — rol):
        Proyecto o sprint actual:
        Tecnologías y herramientas:
        Cómo quiero sonar en reuniones:
    """.trimIndent()
}

/** Una reunión terminada, con su revisión. La transcripción completa va en su propio archivo. */
data class Reunion(
    val id: Long,
    val inicio: Long,
    val fin: Long,
    val titulo: String,
    val resumen: String,
    val compromisos: List<String>,
    val glosario: List<Pair<String, String>>,
    val participantes: List<String>,
)

/** MEETING REVIEW: el archivo de reuniones pasadas. */
object Reuniones {
    private var almacen: Almacen? = null
    private var carpeta: File? = null
    val lista = MutableStateFlow<List<Reunion>>(emptyList())

    fun iniciar(context: Context) {
        if (almacen != null) return
        carpeta = File(context.filesDir, "reuniones").apply { mkdirs() }
        val nuevo = Almacen(context, "reuniones.json")
        almacen = nuevo
        val guardadas = nuevo.leer()
        lista.value = (0 until guardadas.length()).mapNotNull { i -> guardadas.optJSONObject(i)?.let(::leer) }
    }

    fun guardar(reunion: Reunion, transcripcion: String) {
        carpeta?.let { runCatching { File(it, "${reunion.id}.txt").writeText(transcripcion) } }
        lista.update { anteriores -> (listOf(reunion) + anteriores.filterNot { it.id == reunion.id }).take(200) }
        persistir()
    }

    fun transcripcion(id: Long): String = carpeta?.let { runCatching { File(it, "$id.txt").readText() }.getOrNull() }.orEmpty()

    fun borrar(id: Long) {
        carpeta?.let { File(it, "$id.txt").delete() }
        lista.update { anteriores -> anteriores.filterNot { it.id == id } }
        persistir()
    }

    /** Texto plano para compartir (correo, Slack, notas). */
    fun comoTexto(r: Reunion): String = buildString {
        appendLine(r.titulo)
        appendLine()
        appendLine(r.resumen)
        if (r.compromisos.isNotEmpty()) {
            appendLine()
            appendLine("Compromisos:")
            r.compromisos.forEach { appendLine("• $it") }
        }
        if (r.glosario.isNotEmpty()) {
            appendLine()
            appendLine("Glosario:")
            r.glosario.forEach { (termino, definicion) -> appendLine("• $termino: $definicion") }
        }
    }.trim()

    private fun leer(o: JSONObject): Reunion {
        val compromisos = o.optJSONArray("compromisos") ?: JSONArray()
        val glosario = o.optJSONArray("glosario") ?: JSONArray()
        val participantes = o.optJSONArray("participantes") ?: JSONArray()
        return Reunion(
            id = o.optLong("id"),
            inicio = o.optLong("inicio"),
            fin = o.optLong("fin"),
            titulo = o.optString("titulo"),
            resumen = o.optString("resumen"),
            compromisos = (0 until compromisos.length()).map { compromisos.optString(it) },
            glosario = (0 until glosario.length()).mapNotNull { i ->
                glosario.optJSONObject(i)?.let { it.optString("termino") to it.optString("definicion") }
            },
            participantes = (0 until participantes.length()).map { participantes.optString(it) },
        )
    }

    private fun persistir() {
        val arreglo = JSONArray()
        lista.value.forEach { r ->
            arreglo.put(
                JSONObject()
                    .put("id", r.id).put("inicio", r.inicio).put("fin", r.fin)
                    .put("titulo", r.titulo).put("resumen", r.resumen)
                    .put("compromisos", JSONArray(r.compromisos))
                    .put("glosario", JSONArray().apply { r.glosario.forEach { (t, d) -> put(JSONObject().put("termino", t).put("definicion", d)) } })
                    .put("participantes", JSONArray(r.participantes)),
            )
        }
        almacen?.guardar(arreglo)
    }
}

/** Qué es cada archivo de la biblioteca. */
enum class TipoDoc(val etiqueta: String) { TEXTO("Texto"), PDF("PDF"), IMAGEN("Imagen"), VIDEO("Video") }

/**
 * Un archivo de la biblioteca de un contexto. Todo termina siendo texto que Claude puede leer:
 * los PDF se convierten, los videos se resumen y las imágenes llevan una ficha que las describe.
 */
data class DocContexto(
    val id: Long,
    val perfil: Int,
    val nombre: String,
    val tipo: TipoDoc,
    /** El texto (o la ficha de la imagen). */
    val rutaTexto: String,
    /** Solo imágenes: el JPEG. */
    val rutaImagen: String? = null,
    val caracteres: Int = 0,
    /** Mientras se procesa ("Transcribiendo el video…") o si falló. null = listo. */
    val estado: String? = null,
    val fallo: Boolean = false,
)

/** LA BIBLIOTECA: archivos de contexto de cada perfil de trabajo. */
object Biblioteca {
    private var almacen: Almacen? = null
    private var carpeta: java.io.File? = null
    val docs = MutableStateFlow<List<DocContexto>>(emptyList())
    private val textos = java.util.concurrent.ConcurrentHashMap<Long, String>()

    fun iniciar(context: Context) {
        if (almacen != null) return
        carpeta = java.io.File(context.filesDir, "contexto").apply { mkdirs() }
        val nuevo = Almacen(context, "biblioteca.json")
        almacen = nuevo
        val guardados = nuevo.leer()
        docs.value = (0 until guardados.length()).mapNotNull { i ->
            val o = guardados.optJSONObject(i) ?: return@mapNotNull null
            DocContexto(
                id = o.optLong("id"),
                perfil = o.optInt("perfil"),
                nombre = o.optString("nombre"),
                tipo = runCatching { TipoDoc.valueOf(o.optString("tipo")) }.getOrDefault(TipoDoc.TEXTO),
                rutaTexto = o.optString("texto"),
                rutaImagen = o.optString("imagen").ifBlank { null },
                caracteres = o.optInt("caracteres"),
                estado = when {
                    o.optString("error").isNotBlank() -> o.optString("error")
                    // Si la app se cerró a mitad de un proceso, ese archivo quedó incompleto
                    o.optString("estado").isNotBlank() -> "Se interrumpió; vuelve a cargarlo"
                    else -> null
                },
                fallo = o.optString("error").isNotBlank() || o.optString("estado").isNotBlank(),
            )
        }
    }

    fun de(perfil: Int): List<DocContexto> = docs.value.filter { it.perfil == perfil }

    /** Carpeta donde se guardan los archivos de la biblioteca. */
    fun archivo(nombre: String): java.io.File = java.io.File(carpeta!!, nombre)

    /** Crea la entrada (para mostrarla mientras se procesa) y devuelve su id. */
    fun reservar(perfil: Int, nombre: String, tipo: TipoDoc, estado: String): DocContexto {
        val id = System.currentTimeMillis() * 10 + (docs.value.size % 10)
        val doc = DocContexto(id, perfil, nombre, tipo, rutaTexto = archivo("$id.md").absolutePath, estado = estado)
        docs.update { it + doc }
        persistir()
        return doc
    }

    fun actualizar(doc: DocContexto) {
        docs.update { lista -> lista.map { if (it.id == doc.id) doc else it } }
        persistir()
    }

    /** Guarda el texto final y marca el archivo como listo. */
    fun terminar(doc: DocContexto, texto: String, rutaImagen: String? = doc.rutaImagen) {
        java.io.File(doc.rutaTexto).writeText(texto)
        textos[doc.id] = texto
        actualizar(doc.copy(rutaImagen = rutaImagen, caracteres = texto.length, estado = null, fallo = false))
    }

    fun fallar(doc: DocContexto, mensaje: String) = actualizar(doc.copy(estado = mensaje, fallo = true))

    fun texto(doc: DocContexto): String = textos.getOrPut(doc.id) {
        runCatching { java.io.File(doc.rutaTexto).readText() }.getOrDefault("")
    }

    fun borrar(id: Long) {
        docs.value.firstOrNull { it.id == id }?.let { doc ->
            java.io.File(doc.rutaTexto).delete()
            doc.rutaImagen?.let { java.io.File(it).delete() }
        }
        textos.remove(id)
        docs.update { lista -> lista.filterNot { it.id == id } }
        persistir()
    }

    /** Al borrar un perfil, se van sus archivos. */
    fun borrarDe(perfil: Int) = de(perfil).forEach { borrar(it.id) }

    private fun persistir() {
        val arreglo = JSONArray()
        docs.value.forEach { d ->
            arreglo.put(
                JSONObject()
                    .put("id", d.id).put("perfil", d.perfil).put("nombre", d.nombre).put("tipo", d.tipo.name)
                    .put("texto", d.rutaTexto).put("imagen", d.rutaImagen ?: "").put("caracteres", d.caracteres)
                    .put("estado", if (d.fallo) "" else d.estado ?: "")
                    .put("error", if (d.fallo) d.estado ?: "Falló" else ""),
            )
        }
        almacen?.guardar(arreglo)
    }
}
