package dev.david.gafas.servicio

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.david.gafas.nucleo.Ajustes
import dev.david.gafas.puente.Avisos

/**
 * Oye las notificaciones de las apps que tú escojas (Duet por defecto) para leértelas en las gafas.
 * Android solo lo deja funcionar si le das "Acceso a notificaciones" a esta app en los ajustes
 * del sistema; de las demás apps no se guarda ni se lee nada.
 */
class EscuchaNotificaciones : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val ajustes = Ajustes.de(this)
        if (!ajustes.leerAvisos || sbn.packageName !in Avisos.paquetes(ajustes.appsAvisos)) return
        val notificacion = sbn.notification ?: return
        // Ni el resumen del grupo ni las notificaciones fijas ("sincronizando…") son mensajes
        if (sbn.isOngoing || notificacion.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = notificacion.extras
        val titulo = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val texto = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString().orEmpty().trim()
        if (texto.isEmpty()) return
        Avisos.recibir(Avisos.Aviso(sbn.packageName, titulo, texto, System.currentTimeMillis(), Avisos.botonResponder(notificacion)))
    }

    companion object {
        /** ¿Ya le diste a la app el acceso a notificaciones? */
        fun tieneAcceso(context: Context): Boolean =
            context.getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(ComponentName(context, EscuchaNotificaciones::class.java))
    }
}
