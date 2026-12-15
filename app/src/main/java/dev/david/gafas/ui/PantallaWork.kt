package dev.david.gafas.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.david.gafas.datos.Biblioteca
import dev.david.gafas.datos.DocContexto
import dev.david.gafas.datos.MemoriaTrabajo
import dev.david.gafas.datos.PerfilTrabajo
import dev.david.gafas.datos.Reunion
import dev.david.gafas.datos.Reuniones
import dev.david.gafas.nucleo.Ajustes
import dev.david.gafas.puente.PuenteMac
import dev.david.gafas.trabajo.EstadoReunion
import dev.david.gafas.trabajo.ServidorCapturas
import dev.david.gafas.trabajo.SesionTrabajo
import dev.david.gafas.trabajo.Work
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Lo que la pantalla de Work le pide a la actividad (permisos, selector de fotos, portapapeles). */
class AccionesWork(
    val empezar: () -> Unit,
    val pausar: () -> Unit,
    val terminar: () -> Unit,
    val elegirScreenshot: () -> Unit,
    val copiar: (String) -> Unit,
    val compartir: (String) -> Unit,
    /** Abre el selector de archivos del celular (incluye Drive) para la biblioteca. */
    val agregarContexto: () -> Unit,
    /** Abre la pantalla de Android donde se da el "Acceso a notificaciones" (para leer a Duet). */
    val abrirAccesoNotificaciones: () -> Unit,
    val tieneAccesoNotificaciones: () -> Boolean,
)

private enum class VistaWork(val titulo: String) { VIVO("En vivo"), MEMORIA("Memoria"), REUNIONES("Reuniones"), AJUSTES("Ajustes") }

/**
 * WORK. Tu copiloto para el trabajo: escucha la reunión por las gafas, muestra quién dice qué
 * y te deja lista una respuesta. Las imágenes (foto de las gafas, screenshot del celular o del Mac)
 * se analizan con lo que se está hablando de fondo.
 */
@Composable
fun PantallaWork(acciones: AccionesWork, ajustes: Ajustes, modifier: Modifier = Modifier) {
    var vista by remember { mutableStateOf(VistaWork.VIVO) }
    Column(modifier.fillMaxSize()) {
        Selector(
            VistaWork.entries.map { it to it.titulo },
            vista,
            Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp),
        ) { vista = it }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (vista) {
                VistaWork.VIVO -> EnVivo(acciones, ajustes)
                VistaWork.MEMORIA -> VistaMemoria(acciones.agregarContexto)
                VistaWork.REUNIONES -> VistaReuniones(acciones)
                VistaWork.AJUSTES -> AjustesWork(ajustes, acciones)
            }
        }
    }
}

// ───────────────────────── En vivo ─────────────────────────

@Composable
private fun EnVivo(acciones: AccionesWork, ajustes: Ajustes) {
    val colores = MaterialTheme.colorScheme
    val estado by SesionTrabajo.estado.collectAsState()
    val detalle by SesionTrabajo.detalle.collectAsState()
    val segmentos by SesionTrabajo.segmentos.collectAsState()
    val parcial by SesionTrabajo.parcial.collectAsState()
    val sugerencia by SesionTrabajo.sugerencia.collectAsState()
    val orientacion by SesionTrabajo.orientacion.collectAsState()
    val nombres by SesionTrabajo.nombres.collectAsState()
    val yo by SesionTrabajo.yo.collectAsState()
    val aviso by Work.aviso.collectAsState()
    val tomandoFoto by Work.tomandoFoto.collectAsState()
    var hablanteEditado by remember { mutableStateOf<Int?>(null) }
    var borrador by remember { mutableStateOf("") }
    var verOrientacion by remember { mutableStateOf(true) }

    LaunchedEffect(aviso) {
        if (aviso != null) {
            delay(3_500)
            Work.aviso.value = null
        }
    }
    LaunchedEffect(orientacion?.pregunta, orientacion?.imagenes?.size) { verOrientacion = true }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        // Estado + controles de la reunión
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Pildora(estado.etiqueta, colorDe(estado))
                if (detalle.isNotBlank()) {
                    Text(
                        detalle,
                        modifier = Modifier.padding(start = 6.dp, top = 4.dp),
                        color = colores.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            when {
                estado == EstadoReunion.TERMINANDO -> Unit
                estado.activa -> {
                    BotonSuave(if (estado == EstadoReunion.PAUSADA) "Reanudar" else "Pausar", alTocar = acciones.pausar)
                    Spacer(Modifier.width(8.dp))
                    BotonSuave("Terminar", alTocar = acciones.terminar)
                }
                else -> BotonPrincipal("Empezar", Modifier.height(46.dp), alTocar = acciones.empezar)
            }
        }

        // La respuesta lista para decir: lo más importante de la pantalla
        sugerencia?.let { s ->
            Tarjeta(Modifier.padding(top = 4.dp), alTocar = { if (s.sugerida.isNotBlank()) acciones.copiar(s.sugerida) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Para decir", color = colores.primary, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.size(28.dp).clip(CircleShape).clickable { SesionTrabajo.sugerencia.value = null }, contentAlignment = Alignment.Center) {
                        Icono(Glifo.CERRAR, colores.onSurfaceVariant, lado = 16.dp)
                    }
                }
                if (s.motivo.isNotBlank()) {
                    Text("“${s.motivo}”", color = colores.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(6.dp))
                when {
                    s.error != null -> Text(s.error, color = colores.error, style = MaterialTheme.typography.bodyMedium)
                    s.sugerida.isBlank() -> Text("Pensando…", color = colores.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
                    else -> Text(s.sugerida, color = colores.onSurface, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                }
                if (s.alternativa.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "o: ${s.alternativa}",
                        modifier = Modifier.clickable { acciones.copiar(s.alternativa) },
                        color = colores.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        // Orientación visual o respuesta a lo que escribiste
        orientacion?.let { o ->
            Tarjeta(Modifier.padding(top = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    o.imagenes.lastOrNull()?.let { Miniatura(it.ruta, "Imagen de ${it.origen.etiqueta}", Modifier.size(40.dp)) }
                    if (o.imagenes.isNotEmpty()) Spacer(Modifier.width(10.dp))
                    Text(
                        o.pregunta.ifBlank { if (o.imagenes.isEmpty()) "Orientación" else "Orientación visual · ${o.imagenes.last().origen.etiqueta}" },
                        modifier = Modifier.weight(1f).clickable { verOrientacion = !verOrientacion },
                        color = colores.secondary,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(Modifier.size(28.dp).clip(CircleShape).clickable { SesionTrabajo.orientacion.value = null }, contentAlignment = Alignment.Center) {
                        Icono(Glifo.CERRAR, colores.onSurfaceVariant, lado = 16.dp)
                    }
                }
                if (verOrientacion) {
                    Spacer(Modifier.height(6.dp))
                    Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                        when {
                            o.error != null -> Text(o.error, color = colores.error, style = MaterialTheme.typography.bodyMedium)
                            o.texto.isBlank() -> Text("Mirando…", color = colores.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                            else -> Text(
                                o.texto,
                                modifier = Modifier.clickable { acciones.copiar(o.texto) },
                                color = colores.onSurface,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }

        // Transcripción en vivo
        val lista = rememberLazyListState()
        val total = segmentos.size + (if (parcial != null) 1 else 0)
        // Solo baja sola si estabas abajo: si subiste a leer algo, no te mueve hasta que vuelvas
        var seguir by remember { mutableStateOf(true) }
        LaunchedEffect(lista.isScrollInProgress) {
            if (!lista.isScrollInProgress) seguir = !lista.canScrollForward
        }
        LaunchedEffect(total, parcial?.texto?.length) {
            if (total > 0 && seguir) lista.scrollToItem(total - 1, Int.MAX_VALUE)
        }
        if (segmentos.isEmpty() && parcial == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    if (estado.activa) "Escuchando… lo que se diga aparece aquí." else "Toca Empezar cuando arranque la reunión.\nLas fotos y screenshots funcionan siempre.",
                    color = colores.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = lista, contentPadding = PaddingValues(vertical = 10.dp)) {
                items(segmentos, key = { it.id }) { s ->
                    FilaTranscripcion(nombreVisible(s.hablante, nombres, yo), colorHablante(s.hablante, yo), s.texto, provisional = false) {
                        hablanteEditado = s.hablante
                    }
                }
                parcial?.let { p ->
                    items(listOf(p), key = { "parcial" }) {
                        FilaTranscripcion(nombreVisible(p.hablante, nombres, yo), colorHablante(p.hablante, yo), p.texto, provisional = true) {}
                    }
                }
            }
        }

        aviso?.let { Text(it, modifier = Modifier.padding(vertical = 4.dp), color = colores.tertiary, style = MaterialTheme.typography.labelMedium) }

        // Botonera
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BotonAccion(if (tomandoFoto) "…" else "Foto", Modifier.weight(1f)) { Work.fotoGafas() }
            BotonAccion("Screenshot", Modifier.weight(1.3f)) { if (!Work.pedirScreenshotMac()) acciones.elegirScreenshot() }
            BotonAccion("Orientar", Modifier.weight(1.1f)) { Work.orientarUltima() }
            BotonAccion("Sugerir", Modifier.weight(1f)) { Work.sugerirUltimo() }
        }
        // Pregunta privada
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp).clip(CircleShape).background(colores.surfaceContainerHigh).padding(start = 18.dp, end = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (borrador.isEmpty()) Text("Pregúntale en privado…", color = colores.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                BasicTextField(
                    value = borrador,
                    onValueChange = { borrador = it },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colores.onSurface),
                    singleLine = true,
                    cursorBrush = SolidColor(colores.primary),
                )
            }
            val hayTexto = borrador.isNotBlank()
            // "Responder" convierte lo escrito en algo para decir; el otro botón lo pregunta
            Text(
                "Decir",
                modifier = Modifier.clip(CircleShape).clickable(enabled = hayTexto) {
                    Work.sugerir(borrador.trim(), escrito = borrador.trim())
                    borrador = ""
                }.padding(horizontal = 10.dp, vertical = 10.dp),
                color = if (hayTexto) colores.primary else colores.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge,
            )
            Box(
                Modifier.size(42.dp).clip(CircleShape)
                    .background(if (hayTexto) colores.primary else colores.surfaceContainerHighest)
                    .clickable(enabled = hayTexto) {
                        Work.preguntar(borrador.trim())
                        borrador = ""
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icono(Glifo.ENVIAR, if (hayTexto) colores.onPrimary else colores.onSurfaceVariant, lado = 20.dp)
            }
        }
    }

    hablanteEditado?.let { h ->
        DialogoHablante(h, nombres[h].orEmpty(), esYo = yo == h, alCerrar = { hablanteEditado = null })
    }
}

@Composable
private fun FilaTranscripcion(nombre: String, color: Color, texto: String, provisional: Boolean, alTocarNombre: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(
            nombre,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = alTocarNombre).padding(vertical = 2.dp),
            color = color,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            texto,
            color = if (provisional) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun BotonAccion(texto: String, modifier: Modifier = Modifier, alTocar: () -> Unit) {
    val colores = MaterialTheme.colorScheme
    Box(
        modifier.height(44.dp).clip(CircleShape).background(colores.surfaceContainerHighest).clickable(onClick = alTocar),
        contentAlignment = Alignment.Center,
    ) {
        Text(texto, color = colores.onSurface, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun DialogoHablante(hablante: Int, nombreActual: String, esYo: Boolean, alCerrar: () -> Unit) {
    var nombre by remember { mutableStateOf(nombreActual) }
    AlertDialog(
        onDismissRequest = alCerrar,
        title = { Text("Persona ${hablante + 1}") },
        text = {
            Column {
                Campo(nombre, "Nombre", ayuda = "Así aparece en la transcripción y así lo lee Claude.") { nombre = it }
                Spacer(Modifier.height(8.dp))
                FilaInterruptor("Soy yo", "Las sugerencias no se disparan con lo que tú digas.", esYo) {
                    SesionTrabajo.marcarYo(if (it) hablante else null)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                SesionTrabajo.nombrar(hablante, nombre)
                alCerrar()
            }) { Text("Guardar") }
        },
        dismissButton = { TextButton(onClick = alCerrar) { Text("Cancelar") } },
    )
}

private fun nombreVisible(hablante: Int?, nombres: Map<Int, String>, yo: Int?): String = when {
    hablante == null -> "·"
    hablante == yo -> "Yo"
    else -> nombres[hablante]?.takeIf { it.isNotBlank() } ?: "Persona ${hablante + 1}"
}

private val COLORES_HABLANTE = listOf(Paleta.Violeta, Paleta.Menta, Paleta.Ambar, Paleta.CoralSuave, Color(0xFF7EC8F2), Color(0xFFE59BD8))

private fun colorHablante(hablante: Int?, yo: Int?): Color = when {
    hablante == null -> Paleta.Gris
    hablante == yo -> Paleta.Coral
    else -> COLORES_HABLANTE[hablante % COLORES_HABLANTE.size]
}

private fun colorDe(estado: EstadoReunion): Color = when (estado) {
    EstadoReunion.APAGADA -> Paleta.Gris
    EstadoReunion.CONECTANDO, EstadoReunion.TERMINANDO -> Paleta.Ambar
    EstadoReunion.ESCUCHANDO -> Paleta.Menta
    EstadoReunion.PAUSADA -> Paleta.Violeta
    EstadoReunion.ERROR -> Paleta.Rojo
}

@Composable
private fun Miniatura(ruta: String, descripcion: String, modifier: Modifier) {
    val foto by produceState<ImageBitmap?>(initialValue = null, ruta) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val limites = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(ruta, limites)
                var muestreo = 1
                while (maxOf(limites.outWidth, limites.outHeight) / (muestreo * 2) >= 200) muestreo *= 2
                BitmapFactory.decodeFile(ruta, BitmapFactory.Options().apply { inSampleSize = muestreo })?.asImageBitmap()
            }.getOrNull()
        }
    }
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
        foto?.let { Image(bitmap = it, contentDescription = descripcion, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

// ───────────────────────── Memoria laboral ─────────────────────────

@Composable
private fun VistaMemoria(agregar: () -> Unit) {
    val perfiles by MemoriaTrabajo.perfiles.collectAsState()
    val activoId by MemoriaTrabajo.activoId.collectAsState()
    val activo = perfiles.firstOrNull { it.id == activoId } ?: perfiles.firstOrNull()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Text(
            "Lo que Claude sabe de tu trabajo. Va en cada sugerencia y cada análisis, así que mientras más concreto, mejores respuestas.",
            modifier = Modifier.padding(vertical = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            perfiles.forEach { p ->
                Pildora(p.nombre, if (p.id == activo?.id) Paleta.Coral else Paleta.Gris) { MemoriaTrabajo.activar(p.id) }
            }
            Pildora("Nuevo", Paleta.Menta) { MemoriaTrabajo.nuevo() }
        }
        Spacer(Modifier.height(10.dp))
        activo?.let { EditorPerfil(it, puedeBorrar = perfiles.size > 1) }
        activo?.let { BibliotecaPerfil(it.id, agregar) }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun BibliotecaPerfil(perfil: Int, agregar: () -> Unit) {
    val colores = MaterialTheme.colorScheme
    val todos by Biblioteca.docs.collectAsState()
    val docs = todos.filter { it.perfil == perfil }
    TituloSeccion("Archivos de este contexto", Modifier.padding(top = 8.dp))
    Tarjeta {
        Text(
            ".md, textos, PDF, imágenes y videos. Se procesan una vez al cargarlos: los PDF pasan a texto, las imágenes llevan una ficha y los videos quedan como notas con su transcripción.",
            color = colores.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        docs.forEach { FilaDoc(it) }
        Spacer(Modifier.height(12.dp))
        BotonPrincipal("Agregar archivos", alTocar = agregar)
        Text(
            "Desde el Mac: ./mac/enviar-captura.sh contexto <archivo o carpeta>",
            modifier = Modifier.padding(top = 8.dp),
            color = colores.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun FilaDoc(doc: DocContexto) {
    val colores = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        val imagen = doc.rutaImagen
        if (imagen != null) {
            Miniatura(imagen, doc.nombre, Modifier.size(36.dp))
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(doc.nombre, color = colores.onSurface, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                doc.estado ?: "${doc.tipo.etiqueta} · ${tamano(doc.caracteres)}",
                color = if (doc.fallo) colores.error else colores.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(Modifier.size(32.dp).clip(CircleShape).clickable { Biblioteca.borrar(doc.id) }, contentAlignment = Alignment.Center) {
            Icono(Glifo.CERRAR, colores.onSurfaceVariant, lado = 16.dp)
        }
    }
}

private fun tamano(caracteres: Int): String = if (caracteres >= 1_000) "${caracteres / 1_000} mil caracteres" else "$caracteres caracteres"

@Composable
private fun EditorPerfil(perfil: PerfilTrabajo, puedeBorrar: Boolean) {
    // La llave del remember es el id: al cambiar de contexto, el editor se recarga
    var nombre by remember(perfil.id) { mutableStateOf(perfil.nombre) }
    var texto by remember(perfil.id) { mutableStateOf(perfil.texto) }
    var terminos by remember(perfil.id) { mutableStateOf(perfil.terminos) }
    val cambiado = nombre != perfil.nombre || texto != perfil.texto || terminos != perfil.terminos
    Tarjeta {
        Campo(nombre, "Nombre del contexto") { nombre = it }
        Spacer(Modifier.height(8.dp))
        Campo(texto, "Contexto", ayuda = "Rol, equipo, proyecto, herramientas, cómo quieres sonar.", unaLinea = false) { texto = it }
        Spacer(Modifier.height(8.dp))
        Campo(
            terminos,
            "Palabras clave",
            ayuda = "Nombres, productos y siglas separados por coma (Ana, Jira, Playwright). Así la transcripción los escribe bien.",
            unaLinea = false,
        ) { terminos = it }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BotonPrincipal("Guardar", activo = cambiado) { MemoriaTrabajo.guardar(perfil.copy(nombre = nombre.trim().ifBlank { "Mi trabajo" }, texto = texto, terminos = terminos)) }
            if (puedeBorrar) BotonSuave("Borrar") { MemoriaTrabajo.borrar(perfil.id) }
        }
    }
}

// ───────────────────────── Reuniones ─────────────────────────

@Composable
private fun VistaReuniones(acciones: AccionesWork) {
    val reuniones by Reuniones.lista.collectAsState()
    var abierta by remember { mutableStateOf<Long?>(null) }
    val elegida = reuniones.firstOrNull { it.id == abierta }
    if (elegida != null) {
        DetalleReunion(elegida, acciones) { abierta = null }
        return
    }
    if (reuniones.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                "Cuando termines una reunión, aquí queda el resumen, tus compromisos y un glosario para repasar.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(reuniones, key = { it.id }) { r ->
            Tarjeta(alTocar = { abierta = r.id }) {
                Text(r.titulo, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    "${fecha(r.inicio)} · ${(r.fin - r.inicio) / 60_000} min · ${r.compromisos.size} compromisos",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun DetalleReunion(r: Reunion, acciones: AccionesWork, alVolver: () -> Unit) {
    val colores = MaterialTheme.colorScheme
    var verTranscripcion by remember(r.id) { mutableStateOf(false) }
    val transcripcion by produceState("", r.id, verTranscripcion) {
        if (verTranscripcion) value = withContext(Dispatchers.IO) { Reuniones.transcripcion(r.id) }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Text(
            "‹ Reuniones",
            modifier = Modifier.clip(CircleShape).clickable(onClick = alVolver).padding(vertical = 8.dp, horizontal = 4.dp),
            color = colores.primary,
            style = MaterialTheme.typography.labelLarge,
        )
        Text(r.titulo, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = colores.onSurface)
        Text(
            "${fecha(r.inicio)} · ${(r.fin - r.inicio) / 60_000} min · ${r.participantes.joinToString()}",
            color = colores.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        TituloSeccion("Resumen", Modifier.padding(top = 8.dp))
        Tarjeta { Text(r.resumen, style = MaterialTheme.typography.bodyMedium, color = colores.onSurface) }
        if (r.compromisos.isNotEmpty()) {
            TituloSeccion("Compromisos")
            Tarjeta { r.compromisos.forEach { Text("• $it", modifier = Modifier.padding(vertical = 3.dp), style = MaterialTheme.typography.bodyMedium, color = colores.onSurface) } }
        }
        if (r.glosario.isNotEmpty()) {
            TituloSeccion("Glosario")
            Tarjeta {
                r.glosario.forEach { (termino, definicion) ->
                    Text(termino, modifier = Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleSmall, color = colores.onSurface)
                    Text(definicion, style = MaterialTheme.typography.bodySmall, color = colores.onSurfaceVariant)
                }
            }
        }
        Row(Modifier.padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BotonPrincipal("Compartir") { acciones.compartir(Reuniones.comoTexto(r)) }
            BotonSuave(if (verTranscripcion) "Ocultar texto" else "Transcripción") { verTranscripcion = !verTranscripcion }
            BotonSuave("Borrar") {
                Reuniones.borrar(r.id)
                alVolver()
            }
        }
        if (verTranscripcion) {
            Tarjeta {
                Text(transcripcion.ifBlank { "Cargando…" }, style = MaterialTheme.typography.bodySmall, color = colores.onSurface)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun fecha(milis: Long): String =
    DateTimeFormatter.ofPattern("d MMM · h:mm a").format(Instant.ofEpochMilli(milis).atZone(ZoneId.systemDefault()))

// ───────────────────────── Ajustes de Work ─────────────────────────

@Composable
private fun AjustesWork(ajustes: Ajustes, acciones: AccionesWork) {
    val colores = MaterialTheme.colorScheme
    var llave by remember { mutableStateOf(ajustes.deepgramKey) }
    var idioma by remember { mutableStateOf(ajustes.workIdioma) }
    var micCelular by remember { mutableStateOf(ajustes.workMicCelular) }
    var auto by remember { mutableStateOf(ajustes.workAutoSugerir) }
    var preciso by remember { mutableStateOf(ajustes.workSugerenciasPrecisas) }
    var orientar by remember { mutableStateOf(ajustes.workOrientarAlCapturar) }
    var recibirMac by remember { mutableStateOf(ajustes.workRecibirMac) }
    val macConectado by Work.macConectado.collectAsState()
    val agenteMac by PuenteMac.conectado.collectAsState()
    var leerAvisos by remember { mutableStateOf(ajustes.leerAvisos) }
    var apps by remember { mutableStateOf(ajustes.appsAvisos) }
    var accesoAvisos by remember { mutableStateOf(acciones.tieneAccesoNotificaciones()) }
    // El permiso se da en los ajustes de Android: al volver, se revisa solo
    LaunchedEffect(Unit) {
        while (true) {
            accesoAvisos = acciones.tieneAccesoNotificaciones()
            delay(1_500)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        TituloSeccion("Transcripción")
        Tarjeta {
            Campo(
                llave,
                "Llave de Deepgram",
                ayuda = "Transcribe en vivo y separa quién habla. Se crea en console.deepgram.com y se guarda cifrada. Sin ella, la transcripción es local y sin hablantes.",
                secreto = true,
            ) {
                llave = it
                ajustes.deepgramKey = it
            }
            Spacer(Modifier.height(10.dp))
            Text("Idioma de las reuniones", style = MaterialTheme.typography.titleSmall, color = colores.onSurface)
            Spacer(Modifier.height(6.dp))
            Selector(listOf("multi" to "Es + En", "es" to "Español", "en" to "Inglés"), idioma) {
                idioma = it
                ajustes.workIdioma = it
            }
            Spacer(Modifier.height(10.dp))
            Text("Micrófono", style = MaterialTheme.typography.titleSmall, color = colores.onSurface)
            Text(
                "Gafas: tu voz suena más fuerte y la app adivina cuál hablante eres. Celular: mejor para una sala con varias personas lejos de ti.",
                style = MaterialTheme.typography.bodySmall,
                color = colores.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Selector(listOf(false to "Gafas", true to "Celular"), micCelular) {
                micCelular = it
                ajustes.workMicCelular = it
            }
        }

        TituloSeccion("Copiloto")
        Tarjeta {
            FilaInterruptor("Sugerir solo", "Cuando alguien te pregunta algo o dice tu nombre.", auto) {
                auto = it
                ajustes.workAutoSugerir = it
            }
            FilaInterruptor("Orientar al recibir una imagen", "Analiza cada foto o screenshot con lo que se está hablando.", orientar) {
                orientar = it
                ajustes.workOrientarAlCapturar = it
            }
            Spacer(Modifier.height(6.dp))
            Text("Sugerencias", style = MaterialTheme.typography.titleSmall, color = colores.onSurface)
            Spacer(Modifier.height(6.dp))
            Selector(listOf(false to "Rápidas", true to "Precisas"), preciso) {
                preciso = it
                ajustes.workSugerenciasPrecisas = it
            }
        }

        TituloSeccion("Tu Mac")
        Tarjeta {
            FilaInterruptor(
                "Conectar con el Mac",
                "Órdenes por voz (\"oye claudio, abre el proyecto y corre las pruebas\"), screenshots y archivos. El Mac es el que viene a preguntar; el celular no entra a tu Mac.",
                recibirMac,
            ) {
                recibirMac = it
                ajustes.workRecibirMac = it
                Work.actualizarBuzonMac()
            }
            if (recibirMac) {
                val wifi = remember(recibirMac) { ServidorCapturas.direccion() }
                val tailscale = remember(recibirMac) { ServidorCapturas.direccionTailscale() }
                // Con Tailscale la dirección no cambia y sirve desde cualquier red
                val ip = tailscale ?: wifi
                val token = remember { ajustes.workTokenMac }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pildora(if (agenteMac) "Órdenes: listo" else "Órdenes: sin agente", if (agenteMac) Paleta.Menta else Paleta.Gris)
                    Pildora(if (macConectado) "Screenshots: listo" else "Screenshots: no", if (macConectado) Paleta.Menta else Paleta.Gris)
                }
                Spacer(Modifier.height(8.dp))
                if (ip == null) {
                    Text("Conéctate a un Wi-Fi para ver la dirección.", color = colores.error, style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(
                        "En el Mac, en la carpeta del proyecto, una sola vez:\n1. ./mac/enviar-captura.sh configurar $ip $token\n2. ./mac/enviar-captura.sh instalar",
                        style = MaterialTheme.typography.bodySmall,
                        color = colores.onSurface,
                    )
                    Spacer(Modifier.height(8.dp))
                    BotonSuave("Copiar los dos comandos") {
                        acciones.copiar("./mac/enviar-captura.sh configurar $ip $token && ./mac/enviar-captura.sh instalar")
                    }
                    Text(
                        if (tailscale != null) {
                            "Usando tu dirección de Tailscale: funciona desde cualquier red y no cambia."
                        } else {
                            "Dirección del Wi-Fi: sirve mientras el Mac y el celular estén en la misma red, y puede cambiar de un día a otro. Con Tailscale en los dos queda fija y funciona desde la calle."
                        },
                        modifier = Modifier.padding(top = 6.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = colores.onSurfaceVariant,
                    )
                }
            }
        }

        TituloSeccion("Duet")
        Tarjeta {
            FilaInterruptor("Leerme lo que escribe Duet", "Suena en las gafas cuando el asistente está prendido. También puedes decir \"¿qué dijo Duet?\" o \"respóndele que…\".", leerAvisos) {
                leerAvisos = it
                ajustes.leerAvisos = it
            }
            if (leerAvisos) {
                Spacer(Modifier.height(6.dp))
                Pildora(if (accesoAvisos) "Acceso a notificaciones: listo" else "Falta el acceso a notificaciones", if (accesoAvisos) Paleta.Menta else Paleta.Ambar)
                if (!accesoAvisos) {
                    Spacer(Modifier.height(8.dp))
                    BotonSuave("Dar acceso", alTocar = acciones.abrirAccesoNotificaciones)
                    Text(
                        "Si Android lo muestra bloqueado: Ajustes del celular → Aplicaciones → Gafas + Claude → ⋮ → Permitir ajustes restringidos, y vuelve a intentar.",
                        modifier = Modifier.padding(top = 6.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = colores.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Campo(
                    apps,
                    "Apps que se leen",
                    ayuda = "Paquetes separados por coma. Duet es com.anthropic.aibo. De las demás apps no se lee ni se guarda nada.",
                ) {
                    apps = it
                    ajustes.appsAvisos = it
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
