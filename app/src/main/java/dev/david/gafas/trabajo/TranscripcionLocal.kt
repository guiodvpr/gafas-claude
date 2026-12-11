package dev.david.gafas.trabajo

import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

/**
 * PLAN B, SIN INTERNET Y SIN LLAVE: Vosk en el celular. Solo español, menos preciso
 * y sin separar hablantes, pero la reunión no se queda sin transcripción.
 */
class TranscripcionLocal(modelo: Model, private val alEvento: (Deepgram.Evento) -> Unit) {
    private val reconocedor = Recognizer(modelo, 16_000f)
    private var segundos = 0.0
    private var inicioFrase = 0.0

    fun enviar(audio: ByteArray, largo: Int) {
        if (segundos == 0.0 || inicioFrase < 0) inicioFrase = segundos
        segundos += largo / 32_000.0
        if (reconocedor.acceptWaveForm(audio, largo)) {
            val texto = JSONObject(reconocedor.result).optString("text").trim()
            if (texto.isNotEmpty()) {
                alEvento(Deepgram.Evento.Final(listOf(Deepgram.Trozo(null, texto, inicioFrase, segundos))))
                alEvento(Deepgram.Evento.FinDeTurno)
            }
            inicioFrase = -1.0
        } else {
            val parcial = JSONObject(reconocedor.partialResult).optString("partial").trim()
            if (parcial.isNotEmpty()) alEvento(Deepgram.Evento.Parcial(listOf(Deepgram.Trozo(null, parcial, inicioFrase, segundos))))
        }
    }

    fun cerrar() {
        runCatching {
            val texto = JSONObject(reconocedor.finalResult).optString("text").trim()
            if (texto.isNotEmpty()) alEvento(Deepgram.Evento.Final(listOf(Deepgram.Trozo(null, texto, inicioFrase.coerceAtLeast(0.0), segundos))))
        }
        reconocedor.close()
    }
}
