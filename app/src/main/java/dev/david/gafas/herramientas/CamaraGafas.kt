package dev.david.gafas.herramientas

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import androidx.exifinterface.media.ExifInterface
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.removeCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import dev.david.gafas.gafas.Gafas
import dev.david.gafas.nucleo.Diario
import dev.david.gafas.nucleo.Estado
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * LOS OJOS. Toma una foto con la cámara de las gafas usando el SDK de Meta.
 *
 * La secuencia que exige el SDK es siempre la misma:
 *   sesión con las gafas → agregar cámara → arrancar el video → capturePhoto() → soltar todo
 *
 * Después de una foto el video sigue unos segundos: si hace falta otra (la primera salió
 * borrosa), sale al instante del mismo video. Luego se suelta TODO: cámara y sesión.
 * Soltar solo la cámara y reutilizar la sesión deja al SDK creyendo que las gafas están
 * apagadas hasta reiniciar la app; por eso una sesión que ya tuvo cámara nunca se reutiliza.
 */
class CamaraGafas(private val context: Context) : Herramienta {
    override val nombre = "ver_camara"
    override val descripcion =
        "Toma una foto con la cámara de las gafas: muestra exactamente lo que la persona tiene al frente " +
            "en este momento. Úsala cuando la respuesta dependa de lo que está viendo (identificar algo, " +
            "leer un texto, describir un lugar, comparar productos)."
    override val parametros: JSONObject get() = Esquema.objeto()
    override val enCurso = "Mirando por las gafas…"
    override val hecho = "Miró por las gafas"

    /** Una foto lista para mandarle a Claude y para mostrar en el chat. */
    class Captura(val jpegBase64: String, val archivo: String?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val candado = Mutex()
    private var sesion: DeviceSession? = null
    private val estadoSesion = MutableStateFlow<DeviceSessionState?>(null)
    private var vigias: List<Job> = emptyList()
    private var cierreProgramado: Job? = null
    private var camara: Camera? = null
    private val estadoVideo = MutableStateFlow<StreamState?>(null)
    private var vigiaVideo: Job? = null

    /**
     * En modo parcial la sesión con las gafas se queda abierta mientras dure el modo:
     * abrirla cuesta uno o dos segundos que no queremos pagar en cada foto.
     */
    @Volatile var mantenerSesion = false

    /** ¿Está todo listo para tomar una foto sin pedirle nada a la persona? */
    val disponible: Boolean
        get() = Gafas.listo && Estado.gafas.value.registrada && Estado.gafas.value.camaraPermitida

    override suspend fun ejecutar(entrada: JSONObject): Resultado =
        capturar().fold(
            onSuccess = { Resultado("Foto tomada ahora mismo con las gafas.", imagenJpegBase64 = it.jpegBase64, archivoFoto = it.archivo) },
            onFailure = { Resultado.error(it.message ?: "No pude tomar la foto.") },
        )

    /**
     * Toma la foto. Si falla, el mensaje del error ya viene redactado para decírselo a la persona.
     * [nitida] la deja más grande y con menos compresión: hace falta para leer letra de pantalla.
     */
    suspend fun capturar(nitida: Boolean = false): Result<Captura> = withContext(Dispatchers.Main) {
        candado.withLock {
            try {
                Result.success(tomar(nitida))
            } catch (e: Falla) {
                Diario.error("Cámara: ${e.message}")
                Result.failure(e)
            }
        }
    }

    /** Abre la sesión con las gafas por adelantado, para que la primera foto salga más rápido. */
    suspend fun precalentar() {
        if (!disponible) return
        withContext(Dispatchers.Main) {
            candado.withLock {
                if (camara != null) return@withLock // el video sigue de la foto anterior: ya está caliente
                cierreProgramado?.cancel()
                if (sesionLista() != null) Diario.info("Sesión con las gafas lista de antemano")
                programarCierre(trasFoto = false)
            }
        }
    }

    private class Falla(mensaje: String) : Exception(mensaje)

    private suspend fun tomar(nitida: Boolean): Captura {
        cierreProgramado?.cancel()
        // Si el video sigue andando desde la foto anterior, la foto sale de inmediato
        val cam = camara?.takeIf { estadoVideo.value == StreamState.STREAMING } ?: abrirCamara()
        try {
            var detalle = ""
            var foto: PhotoData? = null
            cam.stream.capturePhoto()
                .onSuccess { foto = it }
                .onFailure { error, _ -> detalle = error.description }
            val datos = foto ?: run {
                fallo() // la próxima vez se arranca de cero
                throw Falla("No pude tomar la foto. $detalle".trim())
            }

            return withContext(Dispatchers.Default) {
                val bitmap = decodificar(datos) ?: throw Falla("La foto llegó dañada.")
                val jpeg = if (nitida) aJpeg(bitmap, LADO_NITIDO, 90) else aJpeg(bitmap, LADO_MAXIMO, 85)
                Captura(Base64.encodeToString(jpeg, Base64.NO_WRAP), guardar(jpeg))
            }
        } finally {
            programarCierre(trasFoto = true)
        }
    }

    /** Sesión, cámara y video andando. Si algo falla, suelta todo y explica qué pasó. */
    private suspend fun abrirCamara(): Camera {
        if (!Gafas.listo) throw Falla("El enlace con las gafas no está listo. Abre la app y acepta el permiso de Bluetooth.")
        if (!Estado.gafas.value.registrada) {
            throw Falla("La cámara no está conectada todavía: en la app, toca Conectar con Meta AI.")
        }
        // Si las gafas confirmaron el permiso hace poco no se les vuelve a preguntar: es una ida y
        // vuelta menos. Si no contestan se intenta igual con lo último que se supo.
        if (!Gafas.permisoReciente()) {
            Gafas.consultarPermisoDeCamara()
                .onSuccess { if (!it) throw Falla("Falta el permiso de cámara de las gafas: en la app, toca Permitir cámara.") }
                .onFailure {
                    if (!Estado.gafas.value.camaraPermitida) {
                        throw Falla("No pude comprobar el permiso de cámara con las gafas (${it.message}). ¿Están puestas y conectadas?")
                    }
                }
        }

        val activa = sesionLista() ?: throw Falla("No logré conectarme a las gafas. ¿Están puestas y encendidas?")

        var detalle = ""
        var nueva: Camera? = null
        activa.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 15))
            .onSuccess { nueva = it }
            .onFailure { error, _ -> detalle = error.description }
        val cam = nueva ?: run {
            fallo()
            throw Falla("No pude activar la cámara. $detalle".trim())
        }
        camara = cam
        vigiaVideo = scope.launch { cam.stream.state.collect { estadoVideo.value = it } }

        cam.stream.start().onFailure { error, _ -> detalle = error.description }
        val enVivo = withTimeoutOrNull(10_000) { estadoVideo.first { it == StreamState.STREAMING } }
        if (enVivo == null) {
            fallo()
            throw Falla("La cámara no arrancó a tiempo. $detalle".trim())
        }
        delay(200) // un instante para que la exposición se acomode
        return cam
    }

    /** Algo salió mal: se suelta todo y la próxima vez se le vuelve a preguntar el permiso a las gafas. */
    private fun fallo() {
        cerrarSesion()
        Gafas.olvidarPermiso()
    }

    /** Ya no hará falta otra foto: suelta la cámara ya (se apaga el LED) en vez de esperar. */
    fun soltar() {
        if (camara != null) programarCierre(trasFoto = true, ya = true)
    }

    /**
     * Tras una foto el video sigue [CAMARA_ABIERTA_MS] por si hace falta otra (o hasta que
     * avisen con [soltar]); después se suelta todo y, en modo parcial, se abre una sesión
     * NUEVA (sin cámara) para la próxima. Sin foto de por medio, una sesión ociosa se cierra
     * sola para no ocupar las gafas.
     */
    private fun programarCierre(trasFoto: Boolean, ya: Boolean = false) {
        cierreProgramado?.cancel()
        cierreProgramado = scope.launch {
            if (!ya) delay(if (trasFoto) CAMARA_ABIERTA_MS else if (mantenerSesion) SESION_PARCIAL_MS else SESION_OCIOSA_MS)
            candado.withLock { cerrarSesion() }
            if (trasFoto && mantenerSesion) {
                // Las gafas rechazan una sesión nueva abierta apenas se soltó la cámara: hay que darles un respiro
                delay(PAUSA_ANTES_DE_PRECALENTAR_MS)
                precalentar()
            }
        }
    }

    private suspend fun sesionLista(): DeviceSession? {
        sesion?.let { if (estadoSesion.value == DeviceSessionState.STARTED) return it }
        cerrarSesion()

        var nueva: DeviceSession? = null
        Wearables.createSession(AutoDeviceSelector()).onSuccess { nueva = it }
        val creada = nueva ?: return null

        // Primero escuchamos y después arrancamos: así no se escapa ningún cambio de estado
        vigias = listOf(
            scope.launch { creada.state.collect { estadoSesion.value = it } },
            scope.launch { creada.errors.collect { Diario.error("Sesión con las gafas: ${it.description}") } },
        )
        sesion = creada
        creada.start()
        val arranco = withTimeoutOrNull(12_000) { estadoSesion.first { it == DeviceSessionState.STARTED } }
        if (arranco == null) {
            cerrarSesion()
            return null
        }
        return creada
    }

    private fun cerrarSesion() {
        vigiaVideo?.cancel()
        vigiaVideo = null
        runCatching { camara?.stop() }
        runCatching { sesion?.removeCamera() }
        camara = null
        estadoVideo.value = null
        vigias.forEach { it.cancel() }
        vigias = emptyList()
        runCatching { sesion?.stop() }
        sesion = null
        estadoSesion.value = null
    }

    fun cerrar() {
        cierreProgramado?.cancel()
        cerrarSesion()
        scope.cancel()
    }

    private fun decodificar(foto: PhotoData): Bitmap? = when (foto) {
        is PhotoData.Bitmap -> foto.bitmap
        is PhotoData.HEIC -> {
            val buffer = foto.data.duplicate().apply { rewind() }
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { enderezar(it, bytes) }
        }
    }

    /** Las gafas guardan la orientación en los metadatos; si no se aplica, Claude ve la foto de lado. */
    private fun enderezar(bitmap: Bitmap, bytes: ByteArray): Bitmap {
        val grados = runCatching { ByteArrayInputStream(bytes).use { ExifInterface(it).rotationDegrees } }.getOrDefault(0)
        if (grados == 0) return bitmap
        val giro = Matrix().apply { postRotate(grados.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, giro, true)
    }

    /** Reduce la foto al tamaño que Claude aprovecha: ve igual de bien y la subida es mucho más rápida. */
    private fun aJpeg(bitmap: Bitmap, lado: Float, calidad: Int): ByteArray {
        val escala = min(1f, lado / max(bitmap.width, bitmap.height).toFloat())
        val reducida = if (escala < 1f) {
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * escala).toInt(), (bitmap.height * escala).toInt(), true)
        } else {
            bitmap
        }
        return ByteArrayOutputStream().also { reducida.compress(Bitmap.CompressFormat.JPEG, calidad, it) }.toByteArray()
    }

    /** Guarda la foto para la miniatura del chat y conserva solo las más recientes. */
    private fun guardar(jpeg: ByteArray): String? = runCatching {
        val carpeta = File(context.filesDir, "fotos").apply { mkdirs() }
        val archivo = File(carpeta, "foto_${System.currentTimeMillis()}.jpg")
        archivo.writeBytes(jpeg)
        carpeta.listFiles()?.sortedByDescending { it.lastModified() }?.drop(FOTOS_GUARDADAS)?.forEach { it.delete() }
        archivo.absolutePath
    }.getOrNull()

    companion object {
        private const val SESION_OCIOSA_MS = 2 * 60 * 1000L

        // Lo que el video sigue andando tras una foto: alcanza para que Claude pida otra
        private const val CAMARA_ABIERTA_MS = 10_000L
        private const val PAUSA_ANTES_DE_PRECALENTAR_MS = 3_000L
        private const val SESION_PARCIAL_MS = 30 * 60 * 1000L
        private const val LADO_MAXIMO = 1280f

        // 1568 px es lo máximo que Claude aprovecha; más grande no aporta y solo pesa más
        private const val LADO_NITIDO = 1568f
        private const val FOTOS_GUARDADAS = 40
    }
}
