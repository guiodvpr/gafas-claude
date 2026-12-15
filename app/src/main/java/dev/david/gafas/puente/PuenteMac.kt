package dev.david.gafas.puente

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * EL PUENTE CON TU MAC. Las órdenes que das por las gafas se dejan aquí en una cola; el agente
 * del Mac (mac/enviar-captura.sh escuchar) viene por ellas, se las pasa a Claude Code y devuelve
 * la respuesta.
 *
 * Por qué el Mac viene por las órdenes (y no al revés): así el Mac no tiene que abrir ningún
 * puerto ni aceptar conexiones de nadie. Solo él decide a quién le pregunta, y cada pregunta
 * va con la contraseña que comparten tu celular y tu Mac.
 *
 * Lógica pura (sin Android): tiene pruebas automáticas.
 */
object PuenteMac {
    data class Tarea(val id: Long, val orden: String, val confirmado: Boolean, val nueva: Boolean, val hora: Long)

    sealed interface Respuesta {
        /** El Mac terminó a tiempo. */
        data class Lista(val texto: String, val ok: Boolean) : Respuesta

        /** Sigue trabajando: cuando termine, llega por [alTerminarTarde]. */
        data object Sigue : Respuesta

        /** No se pudo ni mandar. */
        data class Imposible(val motivo: String) : Respuesta
    }

    private class Pendiente(val tarea: Tarea, val espera: CompletableDeferred<Respuesta.Lista>, @Volatile var tarde: Boolean = false)

    private val cola = LinkedBlockingQueue<Tarea>()
    private val pendientes = ConcurrentHashMap<Long, Pendiente>()
    private val contador = AtomicLong(System.currentTimeMillis())

    /** El agente del Mac está preguntando por órdenes (lo actualiza el servidor). */
    val conectado = MutableStateFlow(false)

    /** Avisa que hay una orden nueva, para despertar al servidor que tiene al Mac esperando. */
    @Volatile var alEncolar: (() -> Unit)? = null

    /** Una tarea que se demoró más que la espera terminó: (orden, respuesta, salió bien). */
    @Volatile var alTerminarTarde: ((String, String, Boolean) -> Unit)? = null

    /** Manda una orden y espera la respuesta hasta [esperaMs]. */
    suspend fun ejecutar(orden: String, confirmado: Boolean, nueva: Boolean, esperaMs: Long = ESPERA_MS): Respuesta {
        if (!conectado.value) {
            return Respuesta.Imposible("El Mac no está escuchando. Tiene que estar prendido, en la misma red y con el agente corriendo.")
        }
        val tarea = Tarea(contador.incrementAndGet(), orden.trim(), confirmado, nueva, System.currentTimeMillis())
        val pendiente = Pendiente(tarea, CompletableDeferred())
        pendientes[tarea.id] = pendiente
        cola.offer(tarea)
        alEncolar?.invoke()
        val lista = try {
            withTimeoutOrNull(esperaMs) { pendiente.espera.await() }
        } catch (e: CancellationException) {
            // Interrumpiste a Claude mientras el Mac trabajaba: el Mac sigue, y lo que responda se te lee después
            synchronized(pendiente) { pendiente.tarde = true }
            throw e
        }
        if (lista != null) return lista
        synchronized(pendiente) {
            // Pudo llegar justo al vencerse la espera
            if (pendiente.espera.isCompleted) return pendiente.espera.getCompleted()
            pendiente.tarde = true
        }
        // Si el Mac ni siquiera la recogió, no va a llegar nunca: se retira
        if (cola.remove(tarea)) {
            pendientes.remove(tarea.id)
            return Respuesta.Imposible("El Mac no recogió la orden. Revisa que el agente siga corriendo.")
        }
        return Respuesta.Sigue
    }

    /** El Mac pregunta si hay algo. Espera hasta [esperaMs] (0 = no espera). Las órdenes viejas se descartan. */
    fun siguiente(esperaMs: Long): Tarea? {
        val limite = System.currentTimeMillis() + esperaMs
        while (true) {
            val falta = limite - System.currentTimeMillis()
            val tarea = (if (falta > 0) cola.poll(falta, java.util.concurrent.TimeUnit.MILLISECONDS) else cola.poll()) ?: return null
            if (System.currentTimeMillis() - tarea.hora <= VIGENCIA_MS && pendientes.containsKey(tarea.id)) return tarea
            pendientes.remove(tarea.id)
        }
    }

    /** ¿Hay órdenes esperando? (para que el servidor no se quede dormido en otra cola). */
    fun hayOrdenes(): Boolean = cola.isNotEmpty()

    /** El Mac devuelve la respuesta de una orden. false si esa orden no existe (o ya se respondió). */
    fun entregar(id: Long, texto: String, ok: Boolean): Boolean {
        val pendiente = pendientes.remove(id) ?: return false
        val lista = Respuesta.Lista(texto.trim().ifBlank { if (ok) "Listo." else "El Mac no devolvió nada." }, ok)
        val tarde = synchronized(pendiente) {
            if (!pendiente.tarde) pendiente.espera.complete(lista)
            pendiente.tarde
        }
        if (tarde) alTerminarTarde?.invoke(pendiente.tarea.orden, lista.texto, ok)
        return true
    }

    /**
     * Lo que el Mac recibe al preguntar. Un formato de líneas que bash lee sin herramientas extra:
     *   tarea / id / confirmado=1 nueva=0 / la orden (puede tener varias líneas)
     */
    fun formatear(tarea: Tarea): String =
        "tarea\n${tarea.id}\nconfirmado=${if (tarea.confirmado) 1 else 0} nueva=${if (tarea.nueva) 1 else 0}\n${tarea.orden}"

    /** Solo para las pruebas. */
    fun reiniciar() {
        cola.clear()
        pendientes.clear()
        conectado.value = false
        alTerminarTarde = null
        alEncolar = null
    }

    /** Cuánto espera la voz antes de decir "sigue trabajando, te aviso". */
    const val ESPERA_MS = 75_000L

    /** Una orden que nadie recogió en este tiempo ya no se ejecuta (pudo cambiar lo que querías). */
    private const val VIGENCIA_MS = 90_000L
}
