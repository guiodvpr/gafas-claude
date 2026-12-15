package dev.david.gafas.puente

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import dev.david.gafas.nucleo.Diario
import dev.david.gafas.servicio.AsistenteService

/**
 * LO QUE TE ESCRIBEN OTRAS APPS (Duet, sobre todo). Duet no tiene una puerta para que otra app
 * le hable, pero sí te avisa con notificaciones: aquí se guardan las últimas, se te leen al oído
 * y, si la notificación trae el botón "Responder" (como en los relojes), se le contesta por ahí.
 */
object Avisos {
    class Aviso(val app: String, val titulo: String, val texto: String, val hora: Long, val responder: Notification.Action?)

    private val recientes = ArrayDeque<Aviso>()

    @Synchronized
    fun ultimos(cantidad: Int = 5): List<Aviso> = recientes.takeLast(cantidad)

    /** Llega una notificación de una app que escogiste. Se guarda y, si el asistente está prendido, se lee. */
    fun recibir(aviso: Aviso) {
        val nuevo = synchronized(this) {
            if (!esNuevo(aviso.texto, aviso.hora, recientes.map { it.texto to it.hora })) {
                // La misma notificación actualizada: solo se refresca el botón de responder
                val i = recientes.indexOfLast { it.texto == aviso.texto }
                if (i >= 0) recientes[i] = aviso
                false
            } else {
                recientes.addLast(aviso)
                while (recientes.size > 20) recientes.removeFirst()
                true
            }
        }
        if (!nuevo) return
        Diario.info("Aviso de ${nombre(aviso.app)} (${aviso.texto.length} caracteres)")
        AsistenteService.instancia?.anunciar(paraVoz(aviso.texto), nombre(aviso.app))
    }

    /** Contesta el último aviso que traiga botón de responder. Devuelve null si salió bien, o por qué no. */
    fun responder(context: Context, texto: String): String? {
        val aviso = synchronized(this) { recientes.lastOrNull { it.responder != null } }
            ?: return "La notificación no trae botón de responder, así que desde aquí no se le puede escribir."
        val accion = aviso.responder!!
        val entrada = accion.remoteInputs?.firstOrNull { it.allowFreeFormInput }
            ?: return "La notificación no acepta texto libre."
        return try {
            val intento = Intent()
            RemoteInput.addResultsToIntent(accion.remoteInputs, intento, Bundle().apply { putCharSequence(entrada.resultKey, texto) })
            accion.actionIntent.send(context, 0, intento)
            null
        } catch (e: Exception) {
            Diario.error("No pude responder el aviso", e)
            "La notificación ya no está disponible; hay que esperar el siguiente mensaje o abrir la app."
        }
    }

    /** El botón "Responder" de una notificación, si lo tiene. */
    fun botonResponder(notificacion: Notification): Notification.Action? =
        notificacion.actions?.firstOrNull { accion -> accion.remoteInputs?.any { it.allowFreeFormInput } == true }

    fun nombre(app: String): String = when (app) {
        "com.anthropic.aibo" -> "Duet"
        "com.anthropic.claude" -> "Claude"
        else -> app.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }

    // ───── Lógica pura, con pruebas ─────

    /** Las apps reescriben sus notificaciones a cada rato: el mismo texto en menos de 2 minutos no se repite. */
    fun esNuevo(texto: String, hora: Long, anteriores: List<Pair<String, Long>>): Boolean =
        texto.isNotBlank() && anteriores.none { (t, h) -> t == texto && hora - h < 120_000 }

    /** Para leer al oído: sin markdown, y si es largo, el comienzo y un aviso de que hay más. */
    fun paraVoz(texto: String, maximo: Int = 350): String {
        val limpio = texto.replace(Regex("[*_#`>]"), "").replace(Regex("\\s+"), " ").trim()
        if (limpio.length <= maximo) return limpio
        val corte = limpio.lastIndexOfAny(charArrayOf('.', '?', '!'), maximo).takeIf { it > maximo / 2 } ?: limpio.lastIndexOf(' ', maximo)
        return limpio.substring(0, corte + 1).trim() + " Hay más en la app."
    }

    /** "com.a, com.b" → lista limpia de paquetes. */
    fun paquetes(lista: String): Set<String> =
        lista.split(',', ' ', '\n').map { it.trim() }.filter { it.contains('.') }.toSet()
}
