package dev.david.gafas.trabajo

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.david.gafas.datos.Historial
import dev.david.gafas.datos.MemoriaTrabajo
import dev.david.gafas.datos.Rol
import android.util.Base64
import dev.david.gafas.herramientas.CamaraGafas
import dev.david.gafas.ia.ClaudeApi
import dev.david.gafas.nucleo.Ajustes
import dev.david.gafas.nucleo.Diario
import dev.david.gafas.puente.Avisos
import dev.david.gafas.puente.PuenteMac
import dev.david.gafas.servicio.AsistenteService
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * EL TABLERO DE WORK. Todo lo que puedes pedir desde la pantalla pasa por aquí, haya o no
 * una reunión en curso: tomar una foto con las gafas, recibir un screenshot (celular o Mac),
 * pedir una respuesta sugerida o una orientación. La reunión (micrófono + transcripción)
 * vive aparte, en [dev.david.gafas.servicio.ReunionService], y escribe en [SesionTrabajo].
 */
object Work {
    private lateinit var app: Context
    private lateinit var ajustes: Ajustes
    private lateinit var copiloto: Copiloto
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var camaraPropia: CamaraGafas? = null
    private var trabajoSugerencia: Job? = null
    private var trabajoConsulta: Job? = null
    private var servidor: ServidorCapturas? = null

    /** Mensajes cortos para la pantalla ("Foto recibida", "No pude…"). */
    val aviso = MutableStateFlow<String?>(null)
    val tomandoFoto = MutableStateFlow(false)

    /** El Mac está escuchando pedidos de screenshot (corre el script en modo escuchar). */
    val macConectado = MutableStateFlow(false)

    fun iniciar(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        ajustes = Ajustes.de(app)
        copiloto = Copiloto(ajustes)
        actualizarBuzonMac()
        // Una orden al Mac que se demoró más que la espera: cuando llega, se guarda y se lee al oído
        PuenteMac.alTerminarTarde = { orden, texto, ok ->
            val corto = Avisos.paraVoz(texto, 500)
            Historial.agregar(Rol.CLAUDE, if (ok) "Tu Mac terminó: $corto" else "Tu Mac no pudo: $corto", listOf("Usó tu Mac"))
            AsistenteService.instancia?.macTermino(orden, corto)
        }
    }

    val listo: Boolean get() = ::app.isInitialized

    // ───────────────────────── Respuesta sugerida ─────────────────────────

    /** [motivo]: lo que dijeron. [escrito]: lo que tú escribes ("dame una respuesta sobre el bug"). */
    fun sugerir(motivo: String, escrito: String? = null) {
        if (!chequearLlave()) return
        trabajoSugerencia?.cancel() // la anterior ya no sirve: la conversación avanzó
        SesionTrabajo.sugerencia.value = Sugerencia(motivo)
        trabajoSugerencia = scope.launch {
            try {
                val final = withContext(Dispatchers.IO) {
                    copiloto.sugerir(motivo, escrito) { parcial -> SesionTrabajo.sugerencia.value = parcial }
                }
                SesionTrabajo.sugerencia.value = final
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diario.error("Work: no pude sugerir", e)
                SesionTrabajo.sugerencia.value = Sugerencia(motivo, error = ClaudeApi.explicar(e), lista = true)
            }
        }
    }

    /** Sugerir sobre lo último que dijo otra persona (botón "Sugerir"). */
    fun sugerirUltimo() {
        val yo = SesionTrabajo.yo.value
        val ultimo = SesionTrabajo.segmentos.value.lastOrNull { it.hablante == null || it.hablante != yo }
        sugerir(ultimo?.texto ?: "", escrito = if (ultimo == null) "Todavía no hay nada transcrito: dame una forma natural de intervenir." else null)
    }

    // ───────────────────────── Orientación y preguntas ─────────────────────────

    /** Pregunta escrita en privado. Si llegó una imagen en los últimos 3 minutos, va con ella. */
    fun preguntar(texto: String) {
        val desde = System.currentTimeMillis() - 3 * 60_000L
        consultar(SesionTrabajo.imagenes.value.filter { it.hora >= desde }.takeLast(2), texto)
    }

    /** Botón "Orientación visual": la última imagen + lo que se está hablando. */
    fun orientarUltima() {
        val ultima = SesionTrabajo.imagenes.value.lastOrNull()
        if (ultima == null) {
            aviso.value = "Primero toma una foto o manda un screenshot."
            return
        }
        consultar(listOf(ultima), "")
    }

    fun consultar(imagenes: List<Imagen>, pregunta: String) {
        if (!chequearLlave()) return
        trabajoConsulta?.cancel()
        SesionTrabajo.orientacion.value = Orientacion(imagenes, pregunta)
        trabajoConsulta = scope.launch {
            try {
                val texto = withContext(Dispatchers.IO) {
                    copiloto.consultar(imagenes, pregunta) { parcial ->
                        SesionTrabajo.orientacion.value = Orientacion(imagenes, pregunta, parcial)
                    }
                }
                SesionTrabajo.orientacion.value = Orientacion(imagenes, pregunta, texto, lista = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diario.error("Work: no pude orientar", e)
                SesionTrabajo.orientacion.value = Orientacion(imagenes, pregunta, error = ClaudeApi.explicar(e), lista = true)
            }
        }
    }

    // ───────────────────────── Imágenes ─────────────────────────

    /** Botón "Foto": una foto con la cámara de las gafas. Es una foto física de lo que tienes al frente. */
    fun fotoGafas() {
        if (tomandoFoto.value) return
        tomandoFoto.value = true
        scope.launch {
            try {
                // Si el asistente está prendido, su cámara ya tiene sesión con las gafas: se usa esa
                val camara = AsistenteService.instancia?.camara ?: (camaraPropia ?: CamaraGafas(app).also { camaraPropia = it })
                camara.capturar(nitida = true).fold(
                    onSuccess = { captura ->
                        val ruta = captura.archivo ?: withContext(Dispatchers.IO) {
                            guardarBytes(Base64.decode(captura.jpegBase64, Base64.DEFAULT), "jpg")
                        }
                        recibida(ruta, Origen.GAFAS)
                    },
                    onFailure = { aviso.value = it.message ?: "No pude tomar la foto." },
                )
            } finally {
                tomandoFoto.value = false
            }
        }
    }

    /** Un screenshot que llegó del selector de fotos o de "Compartir" en el celular. */
    fun recibirUri(uri: Uri, origen: Origen = Origen.CELULAR) {
        scope.launch {
            val ruta = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("vacía")
                    guardarBytes(bytes, "img")
                }.onFailure { Diario.error("Work: no pude leer la imagen compartida", it) }.getOrNull()
            }
            if (ruta == null) aviso.value = "No pude abrir esa imagen." else recibida(ruta, origen)
        }
    }

    private fun recibida(ruta: String, origen: Origen) {
        val imagen = SesionTrabajo.agregarImagen(ruta, origen)
        aviso.value = "${origen.etiqueta}: imagen recibida"
        if (ajustes.workOrientarAlCapturar && ajustes.apiKey.isNotBlank()) consultar(listOf(imagen), "")
    }

    private fun guardarBytes(bytes: ByteArray, extension: String): String {
        val carpeta = File(app.filesDir, "work").apply { mkdirs() }
        // Se guardan las últimas 60; las más viejas se borran
        carpeta.listFiles()?.sortedByDescending { it.lastModified() }?.drop(60)?.forEach { it.delete() }
        val archivo = File(carpeta, "img_${System.currentTimeMillis()}.$extension")
        archivo.writeBytes(bytes)
        return archivo.absolutePath
    }

    // ───────────────────────── Biblioteca ─────────────────────────

    /** Archivos elegidos en el celular (o en Drive) para la biblioteca del contexto activo. */
    fun importarContexto(uris: List<Uri>) {
        val perfil = MemoriaTrabajo.activo()?.id ?: return
        if (uris.isEmpty()) return
        aviso.value = if (uris.size == 1) "Cargando el archivo…" else "Cargando ${uris.size} archivos…"
        uris.forEach { uri ->
            scope.launch(Dispatchers.IO) {
                val (nombre, mime) = nombreYTipo(uri)
                val copia = runCatching {
                    val destino = File(app.cacheDir, "importar_${System.nanoTime()}")
                    app.contentResolver.openInputStream(uri)?.use { entrada -> destino.outputStream().use { entrada.copyTo(it) } }
                        ?: error("vacío")
                    destino
                }.onFailure { Diario.error("Biblioteca: no pude leer $nombre", it) }.getOrNull()
                if (copia == null) {
                    aviso.value = "No pude abrir $nombre"
                } else {
                    Importador(app, ajustes).importar(copia, nombre, mime, perfil)
                }
            }
        }
    }

    /** Un archivo que llegó del Mac. */
    private fun importarBytes(nombre: String, mime: String?, bytes: ByteArray) {
        val perfil = MemoriaTrabajo.activo()?.id ?: return
        scope.launch(Dispatchers.IO) {
            val copia = File(app.cacheDir, "importar_${System.nanoTime()}").apply { writeBytes(bytes) }
            Importador(app, ajustes).importar(copia, nombre, mime, perfil)
        }
        aviso.value = "Mac: $nombre a la biblioteca"
    }

    private fun nombreYTipo(uri: Uri): Pair<String, String?> {
        val mime = app.contentResolver.getType(uri)
        val nombre = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "archivo"
        return nombre to mime
    }

    // ───────────────────────── Mac ─────────────────────────

    /** Prende o apaga el buzón que recibe screenshots del Mac según el ajuste. */
    fun actualizarBuzonMac() {
        if (!::app.isInitialized) return
        if (ajustes.workRecibirMac) {
            if (servidor?.activo != true) {
                servidor = ServidorCapturas(
                    token = ajustes.workTokenMac,
                    alRecibir = { bytes ->
                        scope.launch {
                            val ruta = withContext(Dispatchers.IO) { guardarBytes(bytes, "img") }
                            recibida(ruta, Origen.MAC)
                        }
                    },
                    alCambiarConexion = { macConectado.value = it },
                    alRecibirContexto = { nombre, mime, bytes -> scope.launch { importarBytes(nombre, mime, bytes) } },
                ).also { it.iniciar() }
            }
        } else {
            servidor?.detener()
            servidor = null
            macConectado.value = false
        }
    }

    /** Botón "Screenshot": si el Mac está escuchando, le pide uno. Si no, devuelve false (la UI abre las fotos del celular). */
    fun pedirScreenshotMac(): Boolean {
        val activo = servidor ?: return false
        if (!macConectado.value) return false
        activo.pedirCaptura()
        aviso.value = "Pidiendo screenshot al Mac…"
        return true
    }

    private fun chequearLlave(): Boolean {
        if (ajustes.apiKey.isBlank()) {
            aviso.value = "Falta tu llave de Claude (Ajustes)."
            return false
        }
        return true
    }
}
