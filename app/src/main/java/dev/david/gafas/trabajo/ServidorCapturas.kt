package dev.david.gafas.trabajo

import dev.david.gafas.nucleo.Diario
import dev.david.gafas.puente.PuenteMac
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * EL BUZÓN DEL MAC. Un servidor web mínimo dentro del celular, solo en tu Wi-Fi.
 *
 * El Mac toma el screenshot con su propio comando (screencapture: píxeles reales, no una foto
 * de la pantalla) y lo manda aquí con un POST. Cada envío lleva una contraseña (X-Token)
 * que solo conocen tu celular y tu Mac; sin ella, se rechaza.
 */
class ServidorCapturas(
    private val token: String,
    private val alRecibir: (ByteArray) -> Unit,
    private val alCambiarConexion: (Boolean) -> Unit = {},
    /** Un archivo para la biblioteca: nombre, tipo MIME y contenido. */
    private val alRecibirContexto: (String, String?, ByteArray) -> Unit = { _, _, _ -> },
) {
    private var socket: ServerSocket? = null

    /**
     * Pedidos de screenshot hechos desde el celular. El Mac pregunta cada rato (GET /pedido) y la
     * pregunta se queda esperando hasta 50 s: en cuanto tocas "Screenshot", le llega la respuesta.
     */
    private val pedidos = LinkedBlockingQueue<Long>()
    @Volatile private var ultimaVisita = 0L

    /** Última vez que preguntó un agente que además sabe ejecutar órdenes (manda X-Agente). */
    @Volatile private var ultimaVisitaAgente = 0L
    private var vigia: Thread? = null

    fun pedirCaptura() {
        pedidos.removeIf { it != TIMBRE }
        pedidos.offer(System.currentTimeMillis())
    }

    val activo: Boolean get() = socket?.isClosed == false

    fun iniciar(): Boolean {
        if (activo) return true
        return runCatching {
            val nuevo = ServerSocket(PUERTO)
            socket = nuevo
            PuenteMac.alEncolar = { pedidos.offer(TIMBRE) }
            thread(name = "buzon-mac", isDaemon = true) {
                while (!nuevo.isClosed) {
                    val cliente = runCatching { nuevo.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { atender(cliente) }
                }
            }
            // Si el Mac deja de preguntar por más de 70 s, se da por desconectado
            vigia = thread(name = "vigia-mac", isDaemon = true) {
                var antes = false
                while (!nuevo.isClosed) {
                    val ahora = System.currentTimeMillis() - ultimaVisita < 70_000
                    if (ahora != antes) {
                        antes = ahora
                        alCambiarConexion(ahora)
                    }
                    PuenteMac.conectado.value = System.currentTimeMillis() - ultimaVisitaAgente < 70_000
                    runCatching { Thread.sleep(2_000) }
                }
            }
            Diario.info("Buzón del Mac abierto en ${direccion() ?: "?"}:$PUERTO")
            true
        }.onFailure { Diario.error("No pude abrir el buzón del Mac", it) }.getOrDefault(false)
    }

    fun detener() {
        runCatching { socket?.close() }
        socket = null
        vigia?.interrupt()
        vigia = null
        alCambiarConexion(false)
        PuenteMac.conectado.value = false
    }

    private fun atender(cliente: Socket) = cliente.use {
        it.soTimeout = 15_000
        val respuesta = runCatching {
            // Los archivos de contexto (un video corto, un PDF) pueden pesar más que un screenshot
            val peticion = leerPeticion(BufferedInputStream(it.getInputStream())) { ruta -> if (ruta == "/contexto") MAXIMO_CONTEXTO else MAXIMO }
            when {
                peticion == null -> 400 to "Petición inválida"
                peticion.encabezados["x-token"] != token -> 401 to "Token incorrecto"
                peticion.metodo == "GET" && peticion.ruta == "/estado" -> 200 to "ok"
                peticion.metodo == "POST" && peticion.ruta == "/contexto" -> {
                    val nombre = java.net.URLDecoder.decode(peticion.encabezados["x-nombre"] ?: "archivo", "UTF-8")
                    if (peticion.cuerpo.isEmpty()) {
                        400 to "Llegó vacío"
                    } else {
                        alRecibirContexto(nombre, peticion.encabezados["content-type"], peticion.cuerpo)
                        200 to "Recibido"
                    }
                }
                peticion.metodo == "GET" && peticion.ruta == "/pedido" -> {
                    // Solo los agentes nuevos (X-Agente) reciben órdenes: uno viejo las perdería
                    val esAgente = peticion.encabezados.containsKey("x-agente")
                    it.soTimeout = 0
                    val limite = System.currentTimeMillis() + 50_000
                    var respuesta = "nada"
                    ultimaVisita = System.currentTimeMillis()
                    if (esAgente) {
                        ultimaVisitaAgente = ultimaVisita
                        PuenteMac.conectado.value = true
                    }
                    while (true) {
                        if (esAgente) {
                            val tarea = PuenteMac.siguiente(0)
                            if (tarea != null) {
                                respuesta = PuenteMac.formatear(tarea)
                                break
                            }
                        }
                        // Duerme hasta que haya algo: un pedido de screenshot o el timbre de una orden nueva
                        val falta = limite - System.currentTimeMillis()
                        if (falta <= 0) break
                        val pedido = pedidos.poll(falta, TimeUnit.MILLISECONDS) ?: break
                        if (pedido == TIMBRE) continue
                        // Un pedido de hace más de 20 s ya no sirve (la reunión siguió)
                        if (System.currentTimeMillis() - pedido < 20_000) {
                            respuesta = "captura"
                            break
                        }
                    }
                    ultimaVisita = System.currentTimeMillis()
                    if (esAgente) ultimaVisitaAgente = ultimaVisita
                    200 to respuesta
                }
                peticion.metodo == "POST" && peticion.ruta == "/resultado" -> {
                    val id = peticion.encabezados["x-id"]?.toLongOrNull()
                    val ok = peticion.encabezados["x-estado"] != "error"
                    if (id == null) {
                        400 to "Falta X-Id"
                    } else if (PuenteMac.entregar(id, String(peticion.cuerpo, Charsets.UTF_8).take(MAXIMO_RESPUESTA), ok)) {
                        200 to "Recibido"
                    } else {
                        404 to "Esa orden ya no existe"
                    }
                }
                peticion.metodo == "POST" && peticion.ruta == "/captura" -> {
                    if (peticion.cuerpo.isEmpty()) {
                        400 to "Llegó vacía"
                    } else {
                        alRecibir(peticion.cuerpo)
                        200 to "Recibida"
                    }
                }
                else -> 404 to "No existe"
            }
        }.getOrElse { 400 to "Error" }
        val texto = respuesta.second.toByteArray()
        val salida = it.getOutputStream()
        salida.write(("HTTP/1.1 ${respuesta.first} X\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${texto.size}\r\nConnection: close\r\n\r\n").toByteArray())
        salida.write(texto)
        salida.flush()
    }

    data class Peticion(val metodo: String, val ruta: String, val encabezados: Map<String, String>, val cuerpo: ByteArray)

    companion object {
        const val PUERTO = 8787
        private const val MAXIMO = 25 * 1024 * 1024
        private const val MAXIMO_CONTEXTO = 80 * 1024 * 1024
        private const val MAXIMO_RESPUESTA = 20_000

        /** En la cola de pedidos, marca que hay una orden para el Mac (no es un screenshot). */
        private const val TIMBRE = -1L

        /**
         * La dirección del celular en Tailscale (100.64.0.0/10), si está instalado. Es fija y
         * funciona desde cualquier red, así que es la mejor para el agente del Mac.
         */
        fun direccionTailscale(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { esTailscale(it.address) }?.hostAddress
        }.getOrNull()

        /** 100.64.0.0/10: el rango que usa Tailscale. Lógica pura, con pruebas. */
        fun esTailscale(ip: ByteArray): Boolean =
            ip.size == 4 && (ip[0].toInt() and 0xFF) == 100 && (ip[1].toInt() and 0xC0) == 64

        /** La IP del celular en el Wi-Fi, para escribirla en el script del Mac. */
        fun direccion(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("ap") || it.name.startsWith("swlan")) }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }.getOrNull()

        /** Lee una petición HTTP/1.1 sencilla con Content-Length. Lógica pura, con pruebas. */
        fun leerPeticion(entrada: InputStream, maximo: Int): Peticion? = leerPeticion(entrada) { maximo }

        /** Igual, pero el tamaño máximo del cuerpo depende de la ruta. */
        fun leerPeticion(entrada: InputStream, maximoPara: (String) -> Int): Peticion? {
            val cabecera = ByteArrayOutputStream()
            var ultimos = 0
            while (true) {
                val b = entrada.read()
                if (b < 0) return null
                cabecera.write(b)
                ultimos = (ultimos shl 8) or b
                if (ultimos == 0x0D0A0D0A) break
                if (cabecera.size() > 16_384) return null
            }
            val lineas = cabecera.toString(Charsets.ISO_8859_1.name()).split("\r\n").filter { it.isNotEmpty() }
            val primera = lineas.firstOrNull()?.split(' ') ?: return null
            if (primera.size < 2) return null
            val encabezados = lineas.drop(1).mapNotNull { linea ->
                val i = linea.indexOf(':')
                if (i <= 0) null else linea.substring(0, i).trim().lowercase() to linea.substring(i + 1).trim()
            }.toMap()
            val largo = encabezados["content-length"]?.toIntOrNull() ?: 0
            if (largo < 0 || largo > maximoPara(primera[1].substringBefore('?'))) return null
            val cuerpo = ByteArray(largo)
            var leidos = 0
            while (leidos < largo) {
                val n = entrada.read(cuerpo, leidos, largo - leidos)
                if (n < 0) return null
                leidos += n
            }
            return Peticion(primera[0].uppercase(), primera[1].substringBefore('?'), encabezados, cuerpo)
        }
    }
}
