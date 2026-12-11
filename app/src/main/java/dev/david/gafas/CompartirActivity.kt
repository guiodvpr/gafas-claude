package dev.david.gafas

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import dev.david.gafas.trabajo.Work

/**
 * "Compartir → Gafas + Claude" desde cualquier app (por ejemplo, la barra que sale al tomar
 * un screenshot en el Samsung). La imagen entra a Work y se abre la pestaña para ver el análisis.
 */
class CompartirActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Work.iniciar(this)
        imagenes(intent).forEach { Work.recibirUri(it) }
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_PESTANA, "WORK")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        finish()
    }

    private fun imagenes(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty().take(3)
            else -> emptyList()
        }
    }
}
