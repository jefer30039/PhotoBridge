package io.github.jefer30039.photobridge

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import io.github.jefer30039.photobridge.server.DEFAULT_PORT
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Lo que se ve en el centro de la pantalla. */
enum class Phase { Off, Starting, NoWifi, Pairing, Ready, Receiving, Received, Failed }

private enum class Sheet { Log, Pairing }

@Composable
fun HomeScreen(app: PhotoBridgeApp) {
    val context = LocalContext.current
    val state by app.serverState.collectAsStateWithLifecycle()
    val code by app.pairing.code.collectAsStateWithLifecycle()
    val arrival by app.arrivals.current.collectAsStateWithLifecycle()
    val newest by remember { app.received.observeLatest(1) }.collectAsStateWithLifecycle(emptyList())
    val remaining by app.livePhotos.remaining.collectAsStateWithLifecycle()
    val joinProblem by remember { app.received.observeJoinProblem() }.collectAsStateWithLifecycle(null)
    val lastSeen by app.contact.lastSeen.collectAsStateWithLifecycle()
    val silentDays = ContactWatch.silentDays(lastSeen, currentMinute())
    val options = rememberOptions()
    var sheet by rememberSaveable { mutableStateOf<Sheet?>(null) }

    val phase = phase(
        state,
        receiving = isReceiving(app),
        received = arrival != null,
        paired = remember(code) { app.pairing.isPaired },
    )
    val address = (state as? ServerState.On)?.address

    // Sin el permiso el servidor funciona igual; solo no se ve la notificación.
    val askNotifications = rememberLauncherForActivityResult(RequestPermission()) {
        ServerService.start(context)
    }
    val turnOn = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            ServerService.start(context)
        }
    }

    val background = MaterialTheme.colorScheme.background
    val backdrop = rememberLayerBackdrop()
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val top = insets.calculateTopPadding()
    val bottom = insets.calculateBottomPadding()
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val menu = animateFloatAsState(if (menuOpen) 1f else 0f, spring(0.8f, 380f, 0.001f), label = "menú")
    // Mientras el menú se abre o se cierra, lo de detrás se queda quieto: si no, habría que rehacer su cristal.
    val menuMoving by remember(menuOpen) { derivedStateOf { menu.value != if (menuOpen) 1f else 0f } }
    val behindMenu = if (menuOpen) Modifier.clearAndSetSemantics {} else Modifier

    Box(Modifier.fillMaxSize()) {
        // Lo que se ve a través del cristal: pasa por debajo de los botones.
        Box(behindMenu.fillMaxSize().layerBackdrop(backdrop).background(background)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(top = top + 72.dp, bottom = bottom + 104.dp)
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Status(phase, state, arrival, newest.firstOrNull()?.receivedAt, still = menuMoving)
                AnimatedVisibility(phase == Phase.Pairing) {
                    PairingCode(code, address, Modifier.padding(top = 24.dp))
                }
                Column(
                    Modifier.padding(top = 32.dp).widthIn(max = 480.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Note(remaining > 0, R.drawable.ic_motion_photos_on, "Uniendo Live Photos, faltan $remaining. Deja la app abierta.")
                    Note(silentDays != null, R.drawable.ic_warning, "Hace ${silentDays ?: 0} días que el iPhone no se conecta.")
                    Note(joinProblem != null, R.drawable.ic_warning, "Live Photo sin unir: ${joinProblem.orEmpty()}")
                    Note(options.whileCharging, R.drawable.ic_bolt, "Se enciende sola mientras carga en el Wi-Fi.")
                    Note(options.onBoot, R.drawable.ic_restart_alt, "Se enciende sola al iniciar la tablet.")
                }
            }
            // Lo que se desplaza se desvanece antes de llegar al título.
            Box(
                Modifier.fillMaxWidth().height(top + 72.dp)
                    .background(Brush.verticalGradient(0.7f to background, 1f to background.copy(alpha = 0f))),
            )
            Text(
                app.deviceName,
                Modifier.align(Alignment.TopCenter).padding(top = top + 24.dp).padding(horizontal = 80.dp),
                fontSize = 17.sp,
                lineHeight = 24.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        MainButton(
            on = state is ServerState.On,
            backdrop,
            behindMenu.align(Alignment.BottomCenter).padding(24.dp).padding(bottom = bottom),
        ) { if (state is ServerState.On) ServerService.stop(context) else turnOn() }

        OptionsMenu(
            menuOpen, { menuOpen = it }, menu, options, backdrop,
            canPair = address != null,
            onLog = { sheet = Sheet.Log },
            onPair = { sheet = Sheet.Pairing },
            insets,
        )
    }

    when (sheet) {
        Sheet.Log -> LogSheet(app, onClose = { sheet = null })
        Sheet.Pairing -> PairingSheet(code, address, onClose = { sheet = null })
        null -> Unit
    }
}

@Composable
private fun Status(phase: Phase, state: ServerState, arrival: Arrival?, newestAt: Long?, still: Boolean) {
    StatusIcon(phase, still)
    Spacer(Modifier.height(16.dp))
    ChangingText(title(phase, arrival?.count ?: 0)) {
        Text(
            it,
            Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
            fontSize = 28.sp,
            lineHeight = 34.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
    }
    Spacer(Modifier.height(8.dp))
    ChangingText(detail(phase, state, arrival, newestAt)) {
        Text(
            it,
            Modifier.widthIn(max = 480.dp),
            fontSize = 17.sp,
            lineHeight = 22.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Entre un archivo y el siguiente pasa un momento: no se da por terminado hasta que pasan unos segundos. */
@Composable
private fun isReceiving(app: PhotoBridgeApp): Boolean {
    var receiving by remember { mutableStateOf(app.activeUploads.value > 0) }
    LaunchedEffect(app) {
        app.activeUploads.map { it > 0 }.distinctUntilChanged().collectLatest { active ->
            if (!active) delay(5_000)
            receiving = active
        }
    }
    return receiving
}

@Composable
private fun phase(state: ServerState, receiving: Boolean, received: Boolean, paired: Boolean): Phase {
    // Al encender, la dirección tarda un instante en llegar: no es que falte el Wi-Fi.
    var waited by remember(state) { mutableStateOf(false) }
    LaunchedEffect(state) {
        delay(3_000)
        waited = true
    }
    return when (state) {
        ServerState.Off -> Phase.Off
        is ServerState.Failed -> Phase.Failed
        is ServerState.On -> when {
            receiving -> Phase.Receiving
            state.address == null -> if (waited) Phase.NoWifi else Phase.Starting
            received -> Phase.Received
            !paired -> Phase.Pairing
            else -> Phase.Ready
        }
    }
}

private fun title(phase: Phase, count: Int) = when (phase) {
    Phase.Off -> "Recepción apagada"
    Phase.Starting -> "Encendiendo…"
    Phase.NoWifi -> "Sin conexión al Wi-Fi"
    Phase.Pairing -> "Conecta el iPhone"
    Phase.Ready -> "Lista para recibir"
    Phase.Receiving -> "Recibiendo fotos"
    Phase.Received -> if (count == 1) "Llegó 1 foto o video" else "Llegaron $count fotos y videos"
    Phase.Failed -> "No se pudo encender"
}

@Composable
private fun detail(phase: Phase, state: ServerState, arrival: Arrival?, newestAt: Long?): String {
    val now = currentMinute()
    return when (phase) {
        Phase.Off -> "Enciéndela para que el iPhone pueda enviar."
        Phase.Starting -> ""
        Phase.NoWifi -> "Conéctala a la misma red que el iPhone."
        Phase.Pairing -> "Abre PhotoBridge en el iPhone, elige esta tablet y escribe el código."
        Phase.Ready -> newestAt?.let { "Última vez: ${timeAgo(it, now)}" } ?: "Todavía no llegó ninguna foto."
        Phase.Receiving -> arrival?.let { "${it.count} hasta ahora" }.orEmpty()
        Phase.Received -> if (arrival?.count == 1) "Ya está en la galería." else "Ya están en la galería."
        Phase.Failed -> (state as? ServerState.Failed)?.reason.orEmpty()
    }
}

/** Para que «hace 5 minutos» no se quede parado con la pantalla abierta. */
@Composable
private fun currentMinute(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }
    return maxOf(now, System.currentTimeMillis())
}

@Composable
private fun ChangingText(text: String, content: @Composable (String) -> Unit) = AnimatedContent(
    text,
    transitionSpec = {
        (fadeIn() + slideInVertically { it / 3 }) togetherWith (fadeOut() + slideOutVertically { -it / 3 })
    },
    contentAlignment = Alignment.Center,
    label = "texto",
) { content(it) }

@Composable
fun PairingCode(code: String, address: String?, modifier: Modifier = Modifier) = Column(
    modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    ChangingText(code) {
        Text(
            "${it.take(3)} ${it.drop(3)}",
            Modifier.semantics { contentDescription = it.toList().joinToString(" ") },
            fontSize = 52.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
        )
    }
    if (address != null) {
        Text(
            "Si no aparece, escribe la dirección $address:$DEFAULT_PORT",
            fontSize = 13.sp,
            lineHeight = 18.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Note(visible: Boolean, @DrawableRes icon: Int, text: String) = AnimatedVisibility(visible) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            painterResource(icon), null, Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MainButton(on: Boolean, backdrop: Backdrop, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val surface by animateColorAsState(if (on) glassColor() else colors.primary.copy(alpha = 0.92f), label = "botón")
    val content by animateColorAsState(if (on) colors.onSurface else Color.White, label = "texto del botón")
    GlassButton(onClick, backdrop, { surface }, modifier.widthIn(max = 480.dp).fillMaxWidth().height(56.dp)) {
        ChangingText(if (on) "Apagar" else "Recibir fotos") {
            Text(it, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = content)
        }
    }
}
