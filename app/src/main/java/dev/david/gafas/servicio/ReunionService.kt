package dev.david.gafas.servicio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.os.PowerManager
import dev.david.gafas.MainActivity
import dev.david.gafas.R
import dev.david.gafas.audio.Microfono
import dev.david.gafas.audio.ModeloVosk
import dev.david.gafas.audio.RutaAudio
import dev.david.gafas.datos.MemoriaTrabajo
import dev.david.gafas.datos.Reunion
import dev.david.gafas.datos.Reuniones
import dev.david.gafas.nucleo.Ajustes
import dev.david.gafas.nucleo.Diario
import dev.david.gafas.trabajo.Copiloto
import dev.david.gafas.trabajo.Deepgram
import dev.david.gafas.trabajo.EstadoReunion
import dev.david.gafas.trabajo.Segmento
import dev.david.gafas.trabajo.SesionTrabajo
import dev.david.gafas.trabajo.TranscripcionLocal
import dev.david.gafas.trabajo.Work
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * LA REUNIÓN EN CURSO. Un servicio en primer plano (como el asistente) para que el micrófono
 * siga abierto con la pantalla apagada y el celular en el bolsillo.
 *
 * Flujo: micrófono de las gafas (Bluetooth) → pedazos de 100 ms → Deepgram (texto + quién habla)
 *        → SesionTrabajo → si alguien te preguntó algo, Work sugiere la respuesta.
 *
 * Mientras dura, el asistente de voz se apaga: los dos no pueden tener el micrófono a la vez.
 */
class ReunionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var ajustes: Ajustes
    private lateinit var ruta: RutaAudio
    private val mic = Microfono()
    private var deepgram: Deepgram? = null
    private var local: TranscripcionLocal? = null
    private var vigiaPausa: Job? = null
    private var despierto: PowerManager.WakeLock? = null
    private var arrancado = false
    @Volatile private var pausada = false
    @Volatile private var porGafas = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ajustes = Ajustes.de(this)
        ruta = RutaAudio(this)
        Work.iniciar(this)
        instancia = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACCION_PAUSAR -> if (arrancado) alternarPausa()
            ACCION_TERMINAR -> if (arrancado) terminar() else stopSelf()
            ACCION_FOTO -> Work.fotoGafas()
            else -> if (!arrancado) {
                arrancado = true
                try {
                    startForeground(ID_NOTIFICACION, notificacion(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } catch (e: Exception) {
                    fallar("Android no dejó iniciar la reunión: ${e.message}")
                    return START_NOT_STICKY
                }
                scope.launch { SesionTrabajo.detalle.collect { actualizarNotificacion() } }
                scope.launch { arrancar() }
            }
        }
        return START_NOT_STICKY
    }

    // ───────────────────────── Arranque ─────────────────────────

    private suspend fun arrancar() {
        // El asistente suelta el micrófono antes de que lo tomemos
        if (AsistenteService.instancia != null) {
            AsistenteService.detener(this)
            delay(600)
        }
        SesionTrabajo.empezar()
        SesionTrabajo.estado.value = EstadoReunion.CONECTANDO

        val llave = ajustes.deepgramKey
        if (llave.isNotBlank()) {
            SesionTrabajo.detalle.value = "Conectando la transcripción…"
            deepgram = Deepgram(llave, ajustes.workIdioma, MemoriaTrabajo.terminos(), ::alEvento).also { it.conectar() }
        } else {
            // Sin llave de Deepgram: transcripción en el celular, sin separar voces
            SesionTrabajo.detalle.value = "Sin llave de Deepgram: transcripción local, sin hablantes"
            val modelo = runCatching { ModeloVosk.cargar(this) { } }.getOrElse {
                fallar("No pude cargar la transcripción local: ${it.message}")
                return
            }
            local = withContext(Dispatchers.Default) { TranscripcionLocal(modelo) { e -> scope.launch { alEvento(e) } } }
        }
        if (!abrirMicrofono()) return
        mantenerDespierto(true)
        SesionTrabajo.estado.value = EstadoReunion.ESCUCHANDO
        if (llave.isBlank()) SesionTrabajo.detalle.value = "Transcripción local (sin hablantes)"
        actualizarNotificacion()

        // Si las gafas se desconectan a mitad de reunión, se cambia al micrófono del celular
        ruta.vigilar {
            if (!pausada && SesionTrabajo.estado.value == EstadoReunion.ESCUCHANDO) {
                scope.launch {
                    cerrarMicrofono()
                    abrirMicrofono()
                }
            }
        }
    }

    private suspend fun abrirMicrofono(): Boolean {
        val preferido = if (ajustes.workMicCelular) null else ruta.activar()
        val abrio = mic.abrir(
            preferido,
            alAudio = { audio, largo ->
                if (!pausada) {
                    val transcriptor = deepgram
                    val segundo = transcriptor?.segundosEnviados ?: 0.0
                    if (porGafas) SesionTrabajo.registrarVolumen(segundo, Microfono.volumen(audio, largo))
                    if (transcriptor != null) transcriptor.enviar(audio, largo) else local?.enviar(audio, largo)
                }
            },
            alCaer = {
                scope.launch {
                    Diario.error("Reunión: se cayó el micrófono, reabriendo")
                    cerrarMicrofono()
                    delay(800)
                    if (!abrirMicrofono()) fallar("Se perdió el micrófono.")
                }
            },
        )
        if (!abrio) {
            fallar("No pude abrir el micrófono. ¿Diste el permiso?")
            return false
        }
        scope.launch {
            delay(600)
            porGafas = mic.porGafas
            SesionTrabajo.detalle.value = when {
                deepgram == null -> "Transcripción local (sin hablantes)"
                porGafas -> "Escuchando por las gafas"
                else -> "Escuchando por el celular"
            }
        }
        return true
    }

    private fun cerrarMicrofono() {
        mic.cerrar()
        ruta.liberar()
    }

    // ───────────────────────── Transcripción ─────────────────────────

    private fun alEvento(evento: Deepgram.Evento) {
        scope.launch(Dispatchers.Main) {
            when (evento) {
                is Deepgram.Evento.Parcial -> {
                    val unido = evento.trozos.joinToString(" ") { it.texto }.trim()
                    SesionTrabajo.parcial.value = if (unido.isEmpty()) {
                        null
                    } else {
                        Segmento(-1, evento.trozos.last().hablante, unido, evento.trozos.first().inicio, evento.trozos.last().fin)
                    }
                }
                is Deepgram.Evento.Final -> {
                    SesionTrabajo.parcial.value = null
                    evento.trozos.forEach { trozo ->
                        SesionTrabajo.agregarFinal(trozo.hablante, trozo.texto, trozo.inicio, trozo.fin)
                        if (porGafas) SesionTrabajo.atribuirVolumen(trozo.hablante, trozo.inicio, trozo.fin)
                    }
                    // Si ya llegó una pregunta completa, no se espera a que la persona termine de hablar
                    if (evento.trozos.any { '?' in it.texto || '¿' in it.texto }) alTerminarTurno()
                }
                Deepgram.Evento.FinDeTurno -> alTerminarTurno()
                is Deepgram.Evento.Estado -> {
                    if (SesionTrabajo.estado.value == EstadoReunion.TERMINANDO) return@launch
                    SesionTrabajo.detalle.value = evento.mensaje
                    if (evento.conectado && porGafas) SesionTrabajo.detalle.value = "Escuchando por las gafas"
                }
            }
        }
    }

    /** Alguien terminó de hablar: si te preguntaron algo, se prepara la respuesta. */
    private fun alTerminarTurno() {
        if (pausada || !ajustes.workAutoSugerir) return
        val ultimo = SesionTrabajo.segmentos.value.lastOrNull() ?: return
        // Las frases seguidas de una misma persona se juntan en un párrafo: solo cuenta lo nuevo
        val nuevo = if (ultimo.id == revisadoId) ultimo.texto.drop(revisadoLargo).trim() else ultimo.texto
        revisadoId = ultimo.id
        revisadoLargo = ultimo.texto.length
        if (nuevo.isEmpty()) return
        val esMio = ultimo.hablante != null && ultimo.hablante == SesionTrabajo.yo.value
        if (!Copiloto.ameritaSugerencia(nuevo, esMio, ajustes.nombre)) return
        Work.sugerir(nuevo)
    }

    private var revisadoId = -1L
    private var revisadoLargo = 0

    // ───────────────────────── Pausa y fin ─────────────────────────

    private fun alternarPausa() {
        pausada = !pausada
        if (pausada) {
            // En pausa el micrófono se cierra de verdad (las gafas salen del modo llamada)
            cerrarMicrofono()
            SesionTrabajo.parcial.value = null
            SesionTrabajo.estado.value = EstadoReunion.PAUSADA
            SesionTrabajo.detalle.value = "Nadie te está escuchando"
            vigiaPausa = scope.launch {
                while (isActive) {
                    deepgram?.mantenerViva()
                    delay(5_000)
                }
            }
        } else {
            vigiaPausa?.cancel()
            SesionTrabajo.estado.value = EstadoReunion.ESCUCHANDO
            scope.launch { abrirMicrofono() }
        }
        actualizarNotificacion()
    }

    private fun terminar() {
        if (SesionTrabajo.estado.value == EstadoReunion.TERMINANDO) return
        SesionTrabajo.estado.value = EstadoReunion.TERMINANDO
        SesionTrabajo.detalle.value = "Generando el resumen…"
        vigiaPausa?.cancel()
        ruta.dejarDeVigilar()
        cerrarMicrofono()
        actualizarNotificacion()
        scope.launch {
            delay(1_200) // las últimas palabras todavía vienen en camino
            deepgram?.cerrar()
            withContext(Dispatchers.Default) { local?.cerrar() }
            delay(300)
            guardarReunion()
            SesionTrabajo.estado.value = EstadoReunion.APAGADA
            SesionTrabajo.detalle.value = ""
            stopSelf()
        }
    }

    private suspend fun guardarReunion() {
        val transcripcion = SesionTrabajo.transcripcionCompleta()
        if (transcripcion.isBlank()) return
        val participantes = SesionTrabajo.segmentos.value.map { SesionTrabajo.nombreDe(it.hablante) }.distinct()
        val revision = if (ajustes.apiKey.isBlank()) {
            null
        } else {
            runCatching { withContext(Dispatchers.IO) { Copiloto(ajustes).resumir(transcripcion) } }
                .onFailure { Diario.error("Reunión: no pude resumir", it) }
                .getOrNull()
        }
        Reuniones.guardar(
            Reunion(
                id = SesionTrabajo.inicio.value,
                inicio = SesionTrabajo.inicio.value,
                fin = System.currentTimeMillis(),
                titulo = revision?.titulo ?: "Reunión",
                resumen = revision?.resumen ?: "No se pudo generar el resumen; la transcripción quedó guardada.",
                compromisos = revision?.compromisos.orEmpty(),
                glosario = revision?.glosario.orEmpty(),
                participantes = participantes,
            ),
            transcripcion,
        )
    }

    private fun fallar(mensaje: String) {
        Diario.error(mensaje)
        SesionTrabajo.estado.value = EstadoReunion.ERROR
        SesionTrabajo.detalle.value = mensaje
        stopSelf()
    }

    private fun mantenerDespierto(si: Boolean) {
        if (si) {
            if (despierto == null) {
                despierto = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gafas:reunion")
                    .apply { acquire(4 * 60 * 60_000L) } // una reunión de más de 4 h sería raro
            }
        } else {
            despierto?.let { if (it.isHeld) it.release() }
            despierto = null
        }
    }

    override fun onDestroy() {
        instancia = null
        ruta.dejarDeVigilar()
        cerrarMicrofono()
        deepgram?.cerrar()
        deepgram = null
        runCatching { local?.cerrar() }
        local = null
        mantenerDespierto(false)
        scope.cancel()
        if (SesionTrabajo.estado.value != EstadoReunion.ERROR) SesionTrabajo.estado.value = EstadoReunion.APAGADA
        SesionTrabajo.parcial.value = null
        super.onDestroy()
    }

    // ───────────────────────── Notificación ─────────────────────────

    private fun actualizarNotificacion() {
        if (!arrancado || SesionTrabajo.estado.value == EstadoReunion.APAGADA) return
        getSystemService(NotificationManager::class.java).notify(ID_NOTIFICACION, notificacion())
    }

    private fun notificacion(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CANAL, "Reunión en curso", NotificationManager.IMPORTANCE_LOW),
        )
        val abrir = PendingIntent.getActivity(
            this, 10,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_PESTANA, "WORK"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_notificacion)
            .setContentTitle("Work · ${SesionTrabajo.estado.value.etiqueta}")
            .setContentText(SesionTrabajo.detalle.value.ifBlank { "Reunión en curso" })
            .setOngoing(true)
            .setContentIntent(abrir)
            .addAction(accion(if (pausada) "Reanudar" else "Pausar", ACCION_PAUSAR, 11))
            .addAction(accion("Foto", ACCION_FOTO, 12))
            .addAction(accion("Terminar", ACCION_TERMINAR, 13))
            .build()
    }

    private fun accion(titulo: String, accion: String, codigo: Int): Notification.Action {
        val intento = PendingIntent.getService(this, codigo, Intent(this, ReunionService::class.java).setAction(accion), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notificacion), titulo, intento).build()
    }

    companion object {
        const val ACCION_PAUSAR = "dev.david.gafas.work.PAUSAR"
        const val ACCION_TERMINAR = "dev.david.gafas.work.TERMINAR"
        const val ACCION_FOTO = "dev.david.gafas.work.FOTO"
        private const val CANAL = "reunion"
        private const val ID_NOTIFICACION = 2

        @Volatile
        var instancia: ReunionService? = null
            private set

        fun empezar(context: Context) {
            context.startForegroundService(Intent(context, ReunionService::class.java))
        }

        fun enviar(context: Context, accion: String) {
            if (instancia == null) return
            context.startService(Intent(context, ReunionService::class.java).setAction(accion))
        }
    }
}
