package dev.david.gafas

import dev.david.gafas.datos.TipoDoc
import dev.david.gafas.puente.Avisos
import dev.david.gafas.puente.PuenteMac
import dev.david.gafas.trabajo.Contexto
import dev.david.gafas.trabajo.Copiloto
import dev.david.gafas.trabajo.Importador
import dev.david.gafas.trabajo.Deepgram
import dev.david.gafas.trabajo.Idioma
import dev.david.gafas.trabajo.ServidorCapturas
import dev.david.gafas.trabajo.Volumenes
import java.io.ByteArrayInputStream
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pruebas de la lógica pura de Work: transcripción, sugerencias, resumen, buzón del Mac y quién eres. */
class WorkTest {

    // ── Deepgram ──

    @Test fun parteLasPalabrasPorHablante() {
        val mensaje = """
            {"type":"Results","is_final":true,"speech_final":true,"start":0.0,"duration":3.0,
             "channel":{"alternatives":[{"transcript":"hola cómo vas bien y tú","confidence":0.9,"words":[
               {"word":"hola","punctuated_word":"Hola,","start":0.1,"end":0.4,"speaker":0},
               {"word":"cómo","punctuated_word":"¿cómo","start":0.5,"end":0.7,"speaker":0},
               {"word":"vas","punctuated_word":"vas?","start":0.7,"end":0.9,"speaker":0},
               {"word":"bien","punctuated_word":"Bien,","start":1.5,"end":1.8,"speaker":1},
               {"word":"y","punctuated_word":"y","start":1.8,"end":1.9,"speaker":1},
               {"word":"tú","punctuated_word":"¿tú?","start":1.9,"end":2.2,"speaker":1}]}]}}
        """.trimIndent()
        val evento = Deepgram.interpretar(mensaje, desfase = 10.0)
        assertTrue(evento is Deepgram.Evento.Final)
        val trozos = (evento as Deepgram.Evento.Final).trozos
        assertEquals(2, trozos.size)
        assertEquals(0, trozos[0].hablante)
        assertEquals("Hola, ¿cómo vas?", trozos[0].texto)
        assertEquals(10.1, trozos[0].inicio, 0.001)
        assertEquals(1, trozos[1].hablante)
        assertEquals("Bien, y ¿tú?", trozos[1].texto)
        assertEquals(12.2, trozos[1].fin, 0.001)
    }

    @Test fun losParcialesNoSonFinales() {
        val mensaje = """{"type":"Results","is_final":false,"channel":{"alternatives":[{"transcript":"hola","words":[{"word":"hola","start":0,"end":0.3}]}]}}"""
        val evento = Deepgram.interpretar(mensaje)
        assertTrue(evento is Deepgram.Evento.Parcial)
        assertNull((evento as Deepgram.Evento.Parcial).trozos.single().hablante)
    }

    @Test fun reconoceFinDeTurnoEIgnoraElResto() {
        assertEquals(Deepgram.Evento.FinDeTurno, Deepgram.interpretar("""{"type":"UtteranceEnd","channel":[0,1],"last_word_end":2.1}"""))
        assertNull(Deepgram.interpretar("""{"type":"Metadata","request_id":"x"}"""))
        assertNull(Deepgram.interpretar("no es json"))
    }

    @Test fun laDireccionPideHablantesYTerminos() {
        val nueva = Deepgram.direccion("multi", listOf("Release Train"))
        assertTrue("diarize_model=latest" in nueva)
        assertTrue("language=multi" in nueva)
        assertTrue("keyterm=Release+Train" in nueva)
        assertFalse("language_hint" in Deepgram.direccion("es", emptyList()))
        // Si Deepgram rechaza parámetros, se va quitando lo opcional pero nunca los hablantes
        val compatible = Deepgram.direccion("multi", listOf("Release Train"), compatibilidad = 3)
        assertTrue("diarize=true" in compatible)
        assertFalse("keyterm" in compatible)
        assertFalse("language_hint" in compatible)
    }

    // ── Sugerencias ──

    @Test fun parteLaSugerenciaCompleta() {
        val (s, a) = Copiloto.partirSugerencia("SUGERIDA: Sí, lo tengo listo para el jueves.\nALTERNATIVA: ¿Te sirve si lo reviso hoy y te confirmo?")
        assertEquals("Sí, lo tengo listo para el jueves.", s)
        assertEquals("¿Te sirve si lo reviso hoy y te confirmo?", a)
    }

    @Test fun parteLaSugerenciaAMedias() {
        assertEquals("Sí, lo tengo" to "", Copiloto.partirSugerencia("SUGERIDA: Sí, lo tengo"))
        assertEquals("" to "", Copiloto.partirSugerencia("SUGER"))
        assertEquals("Claro" to "Otra", Copiloto.partirSugerencia("**Sugerida:** \"Claro\"\n**Alternativa:** Otra"))
    }

    @Test fun decideCuandoSugerir() {
        assertTrue(Copiloto.ameritaSugerencia("David, can you walk us through the test results", esMio = false, nombre = "David"))
        assertTrue(Copiloto.ameritaSugerencia("¿cómo vamos con el bug de login?", esMio = false, nombre = ""))
        assertTrue(Copiloto.ameritaSugerencia("What do you think about moving it to next sprint", esMio = false, nombre = ""))
        assertFalse(Copiloto.ameritaSugerencia("¿cómo vamos con el bug de login?", esMio = true, nombre = "David"))
        assertFalse(Copiloto.ameritaSugerencia("ok perfecto", esMio = false, nombre = "David"))
        assertFalse(Copiloto.ameritaSugerencia("I merged the branch this morning", esMio = false, nombre = "David"))
    }

    // ── Resumen ──

    @Test fun leeElResumenAunqueVengaEnvuelto() {
        val r = Copiloto.leerRevision(
            "```json\n{\"titulo\":\"Sprint review\",\"resumen\":\"Se revisó.\",\"compromisos\":[\"Yo: correr la regresión\",\"\"],\"glosario\":[{\"termino\":\"UAT\",\"definicion\":\"Pruebas de aceptación\"}]}\n```",
        )
        assertEquals("Sprint review", r.titulo)
        assertEquals(listOf("Yo: correr la regresión"), r.compromisos)
        assertEquals("UAT" to "Pruebas de aceptación", r.glosario.single())
    }

    @Test fun siElResumenNoEsJsonGuardaElTexto() {
        val r = Copiloto.leerRevision("No pude.")
        assertEquals("Reunión", r.titulo)
        assertEquals("No pude.", r.resumen)
    }

    // ── Buzón del Mac ──

    @Test fun leeUnaPeticionConCuerpo() {
        val cuerpo = byteArrayOf(1, 2, 3, 4, 5)
        val cabecera = "POST /captura?x=1 HTTP/1.1\r\nHost: 192.168.1.5:8787\r\nX-Token: abc\r\nContent-Length: 5\r\n\r\n".toByteArray()
        val p = ServidorCapturas.leerPeticion(ByteArrayInputStream(cabecera + cuerpo), 100)
        assertNotNull(p)
        assertEquals("POST", p!!.metodo)
        assertEquals("/captura", p.ruta)
        assertEquals("abc", p.encabezados["x-token"])
        assertEquals(cuerpo.toList(), p.cuerpo.toList())
    }

    @Test fun rechazaPeticionesDemasiadoGrandesOIncompletas() {
        val grande = "POST /captura HTTP/1.1\r\nContent-Length: 5000\r\n\r\n".toByteArray()
        assertNull(ServidorCapturas.leerPeticion(ByteArrayInputStream(grande), 100))
        val cortada = "POST /captura HTTP/1.1\r\nContent-Length: 10\r\n\r\nabc".toByteArray()
        assertNull(ServidorCapturas.leerPeticion(ByteArrayInputStream(cortada), 100))
    }

    // ── Quién eres ──

    @Test fun elHablanteMasFuerteEresTu() {
        val v = Volumenes()
        for (i in 0 until 100) v.registrar(i * 0.1, if (i < 50) 0.8f else 0.2f) // 0–5 s fuerte, 5–10 s suave
        v.atribuir(0, 0.0, 4.9)
        assertNull(v.masFuerte()) // con un solo hablante no se decide
        v.atribuir(1, 5.0, 9.9)
        assertEquals(0, v.masFuerte())
    }

    @Test fun sinDiferenciaClaraNoAdivina() {
        val v = Volumenes()
        for (i in 0 until 100) v.registrar(i * 0.1, if (i < 50) 0.5f else 0.4f)
        v.atribuir(0, 0.0, 4.9)
        v.atribuir(1, 5.0, 9.9)
        assertNull(v.masFuerte())
    }

    // ── Idioma de la reunión ──

    @Test fun detectaElIdiomaDeLaPregunta() {
        assertEquals(Idioma.INGLES, Idioma.detectar("David, can you walk us through the test results?"))
        assertEquals(Idioma.INGLES, Idioma.detectar("Any update?"))
        assertEquals(Idioma.INGLES, Idioma.detectar("What’s the status on that ticket?"))
        assertEquals(Idioma.ESPANOL, Idioma.detectar("¿Cómo vamos con el bug de login?"))
        assertNull(Idioma.detectar("ok perfecto"))
    }

    // ── Biblioteca ──

    private val arquitectura = """
        # Arquitectura
        El servicio de nómina corre en Kubernetes con tres réplicas.

        ## Pagos
        Los pagos se procesan con Stripe cada viernes. El reporte de horas lo aprueba el supervisor.

        ## Pruebas
        Usamos Playwright para las pruebas de extremo a extremo y Jira para los tickets.
    """.trimIndent()

    @Test fun laBibliotecaTraeSoloLoPertinente() {
        val pedazos = Contexto.partir("arquitectura.md", arquitectura, tamano = 120)
        assertEquals(3, pedazos.size)
        val r = Contexto.relevantes(pedazos, "how do we run the playwright tests in kubernetes?", 1_000)
        assertTrue(r.any { "Playwright" in it.texto } && r.any { "Kubernetes" in it.texto })
        assertTrue(r.none { "Stripe" in it.texto })
        assertTrue(Contexto.relevantes(pedazos, "hola qué tal", 1_000).isEmpty())
        assertTrue(Contexto.relevantes(pedazos, "playwright kubernetes stripe", 130).sumOf { it.texto.length } <= 130)
    }

    @Test fun reconoceLosTiposDeArchivo() {
        assertEquals(TipoDoc.TEXTO, Importador.tipoDe("notas.md", "application/octet-stream"))
        assertEquals(TipoDoc.PDF, Importador.tipoDe("spec.PDF", null))
        assertEquals(TipoDoc.VIDEO, Importador.tipoDe("demo.mov", "video/quicktime"))
        assertEquals(TipoDoc.IMAGEN, Importador.tipoDe("flujo.png", "image/png"))
        assertNull(Importador.tipoDe("x.zip", "application/zip"))
    }

    @Test fun leeLaTranscripcionDeUnVideo() {
        val json = """{"results":{"channels":[{"alternatives":[{"transcript":"hola a todos"}]}],"utterances":[{"start":1.2,"end":3,"transcript":"Hola a todos.","speaker":0},{"start":65.0,"end":67,"transcript":"Gracias.","speaker":1}]}}"""
        assertEquals("[0:01] Persona 1: Hola a todos.\n[1:05] Persona 2: Gracias.", Deepgram.leerArchivo(json))
        assertEquals("1:02:05", Contexto.tiempo(3_725_000))
    }

    @Test fun elBuzonDejaArchivosMasGrandesParaLaBiblioteca() {
        val contexto = "POST /contexto HTTP/1.1\r\nX-Nombre: notas%20finales.md\r\nContent-Length: 300\r\n\r\n".toByteArray() + ByteArray(300)
        val p = ServidorCapturas.leerPeticion(ByteArrayInputStream(contexto)) { if (it == "/contexto") 1_000 else 100 }
        assertEquals(300, p!!.cuerpo.size)
        val captura = "POST /captura HTTP/1.1\r\nContent-Length: 300\r\n\r\n".toByteArray() + ByteArray(300)
        assertNull(ServidorCapturas.leerPeticion(ByteArrayInputStream(captura)) { if (it == "/contexto") 1_000 else 100 })
    }

    // ── Puente con el Mac ──

    @Test fun sinAgenteNoSeMandaNada(): Unit = runBlocking {
        PuenteMac.reiniciar()
        assertTrue(PuenteMac.ejecutar("abre el proyecto", confirmado = false, nueva = false, esperaMs = 200) is PuenteMac.Respuesta.Imposible)
    }

    @Test fun laOrdenVaYLaRespuestaVuelve(): Unit = runBlocking {
        PuenteMac.reiniciar()
        PuenteMac.conectado.value = true
        // El "Mac": recoge la orden y contesta
        thread {
            val tarea = PuenteMac.siguiente(5_000)!!
            assertEquals("tarea\n${tarea.id}\nconfirmado=1 nueva=0\nborra el archivo viejo", PuenteMac.formatear(tarea))
            assertTrue(PuenteMac.entregar(tarea.id, "  Borrado.  ", ok = true))
            assertFalse(PuenteMac.entregar(tarea.id, "otra vez", ok = true)) // una respuesta por orden
        }
        val r = PuenteMac.ejecutar("borra el archivo viejo", confirmado = true, nueva = false, esperaMs = 5_000)
        assertEquals(PuenteMac.Respuesta.Lista("Borrado.", true), r)
    }

    @Test fun siElMacSeDemoraLaRespuestaLlegaDespues(): Unit = runBlocking {
        PuenteMac.reiniciar()
        PuenteMac.conectado.value = true
        var tarde: String? = null
        PuenteMac.alTerminarTarde = { orden, texto, _ -> tarde = "$orden → $texto" }
        var recogida: PuenteMac.Tarea? = null
        thread { recogida = PuenteMac.siguiente(5_000) }
        assertEquals(PuenteMac.Respuesta.Sigue, PuenteMac.ejecutar("corre las pruebas", false, false, esperaMs = 300))
        assertNull(tarde)
        PuenteMac.entregar(recogida!!.id, "Pasaron todas.", ok = true)
        assertEquals("corre las pruebas → Pasaron todas.", tarde)
    }

    @Test fun siNadieRecogeLaOrdenSeRetira(): Unit = runBlocking {
        PuenteMac.reiniciar()
        PuenteMac.conectado.value = true
        assertTrue(PuenteMac.ejecutar("algo", false, false, esperaMs = 200) is PuenteMac.Respuesta.Imposible)
        assertNull(PuenteMac.siguiente(0)) // no queda para ejecutarse más tarde por sorpresa
    }

    @Test fun reconoceLaDireccionDeTailscale() {
        assertTrue(ServidorCapturas.esTailscale(byteArrayOf(100, 101, 5, 9)))
        assertTrue(ServidorCapturas.esTailscale(byteArrayOf(100, 127, 0, 1)))
        assertFalse(ServidorCapturas.esTailscale(byteArrayOf(100, 128.toByte(), 0, 1)))
        assertFalse(ServidorCapturas.esTailscale(byteArrayOf(192.toByte(), 168.toByte(), 1, 5)))
    }

    // ── Avisos de Duet ──

    @Test fun noRepiteElMismoAviso() {
        val antes = listOf("Tu resumen de la mañana está listo" to 1_000_000L)
        assertFalse(Avisos.esNuevo("Tu resumen de la mañana está listo", 1_030_000L, antes))
        assertTrue(Avisos.esNuevo("Tu resumen de la mañana está listo", 1_200_000L, antes)) // más de 2 minutos después
        assertTrue(Avisos.esNuevo("Otro mensaje", 1_030_000L, antes))
        assertFalse(Avisos.esNuevo("  ", 1_030_000L, antes))
    }

    @Test fun preparaElAvisoParaLeerlo() {
        assertEquals("Reunión movida a las 3.", Avisos.paraVoz("**Reunión** movida\n a las 3."))
        val largo = "Primera frase del resumen. " + "Sigue una explicación muy larga del día. ".repeat(20)
        val voz = Avisos.paraVoz(largo, maximo = 120)
        assertTrue(voz.endsWith("Hay más en la app."))
        assertTrue(voz.length < 150)
        assertEquals(setOf("com.anthropic.aibo", "com.whatsapp"), Avisos.paquetes("com.anthropic.aibo, com.whatsapp ,basura"))
        assertEquals("Duet", Avisos.nombre("com.anthropic.aibo"))
    }
}
