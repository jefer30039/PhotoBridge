package io.github.jefer30039.photobridge

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.jefer30039.photobridge.storage.ReceivedFile
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/** Lo que fue llegando, por días. */
@Composable
fun LogSheet(app: PhotoBridgeApp, onClose: () -> Unit) {
    val count by remember { app.received.observeCount() }.collectAsStateWithLifecycle(0)
    val joined by remember { app.received.observeJoined() }.collectAsStateWithLifecycle(0)
    val latest by remember { app.received.observeLatest(200) }.collectAsStateWithLifecycle(emptyList())
    val days = remember(latest) { latest.groupBy { dayOf(it.receivedAt) } }

    GlassSheet(onClose) { behind ->
        // Toda la altura desde el principio: la lista tarda un instante en cargar.
        LazyColumn(behind.fillMaxSize(), contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 24.dp)) {
            item {
                SheetTitle("Registro")
                Text(
                    listOfNotNull(
                        when (count) {
                            0 -> "Todavía no llegó ninguna foto."
                            1 -> "1 archivo recibido"
                            else -> "$count archivos recibidos"
                        },
                        when (joined) {
                            0 -> null
                            1 -> "1 Live Photo unida"
                            else -> "$joined Live Photos unidas"
                        },
                    ).joinToString(" · "),
                    Modifier.padding(top = 4.dp),
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            days.forEach { (day, files) ->
                item(key = day.toString()) {
                    Text(
                        dayName(day, LocalDate.now()),
                        Modifier.animateItem().padding(top = 24.dp, bottom = 4.dp).semantics { heading() },
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                items(files, key = ReceivedFile::key) { FileRow(it, Modifier.animateItem()) }
            }
        }
    }
}

@Composable
private fun FileRow(file: ReceivedFile, modifier: Modifier) {
    val context = LocalContext.current
    Column(modifier) {
        Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(file.name, Modifier.weight(1f), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(
                Formatter.formatShortFileSize(context, file.size) + " · " +
                    DateFormat.getTimeFormat(context).format(Date(file.receivedAt)),
                Modifier.padding(start = 16.dp),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider()
    }
}

@Composable
fun PairingSheet(code: String, address: String?, onClose: () -> Unit) =
    GlassSheet(onClose) { behind ->
        Column(
            behind.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SheetTitle("Conectar un iPhone")
            Text(
                "Abre PhotoBridge en el iPhone, elige esta tablet y escribe el código. Cambia después de usarlo.",
                Modifier.padding(bottom = 16.dp),
                fontSize = 15.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PairingCode(code, address)
        }
    }

/** Una hoja con el botón de cerrar de cristal. [content] se dibuja debajo de él. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GlassSheet(onClose: () -> Unit, content: @Composable (behind: Modifier) -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val backdrop = rememberLayerBackdrop()
    val color = MaterialTheme.colorScheme.surfaceContainerLow
    val glass = glassColor()
    ModalBottomSheet(onClose, sheetState = sheet, containerColor = color, dragHandle = null) {
        Box {
            content(Modifier.layerBackdrop(backdrop).background(color).padding(top = 24.dp))
            GlassButton(
                { scope.launch { sheet.hide() }.invokeOnCompletion { if (!sheet.isVisible) onClose() } },
                backdrop, { glass },
                Modifier.align(Alignment.TopEnd).padding(16.dp).size(44.dp),
            ) { Icon(painterResource(R.drawable.ic_close), "Cerrar") }
        }
    }
}

@Composable
private fun SheetTitle(text: String) =
    Text(text, Modifier.semantics { heading() }, fontSize = 22.sp, fontWeight = FontWeight.Bold)

private val Spanish = Locale.forLanguageTag("es")

private fun dayOf(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()

private fun dayName(day: LocalDate, today: LocalDate): String = when (day) {
    today -> "Hoy"
    today.minusDays(1) -> "Ayer"
    else -> day.format(DateTimeFormatter.ofPattern(if (day.year == today.year) "d 'de' MMMM" else "d 'de' MMMM 'de' yyyy", Spanish))
}

/** En español aunque Android esté en otro idioma, como el resto de la app. */
fun timeAgo(then: Long, now: Long): String {
    val minutes = (now - then) / 60_000
    val hours = minutes / 60
    return when {
        minutes < 1 -> "hace un momento"
        minutes < 60 -> if (minutes == 1L) "hace 1 minuto" else "hace $minutes minutos"
        hours < 24 -> if (hours == 1L) "hace 1 hora" else "hace $hours horas"
        hours < 48 -> "ayer"
        else -> "hace ${hours / 24} días"
    }
}
