package io.github.jefer30039.photobridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jefer30039.photobridge.server.DEFAULT_PORT
import io.github.jefer30039.photobridge.storage.ReceivedFile

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as PhotoBridgeApp
        setContent { AppTheme { Surface(Modifier.fillMaxSize()) { HomeScreen(app) } } }
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun HomeScreen(app: PhotoBridgeApp) {
    val context = LocalContext.current
    val state by app.serverState.collectAsStateWithLifecycle()
    val code by app.pairing.code.collectAsStateWithLifecycle()
    val count by app.received.observeCount().collectAsStateWithLifecycle(0)
    val joined by app.received.observeJoined().collectAsStateWithLifecycle(0)
    val remaining by app.livePhotos.remaining.collectAsStateWithLifecycle()
    val joinProblem by app.received.observeJoinProblem().collectAsStateWithLifecycle(null)
    val latest by app.received.observeLatest(200).collectAsStateWithLifecycle(emptyList())

    // Sin el permiso el servidor funciona igual; solo no se ve la notificación.
    val askNotifications = rememberLauncherForActivityResult(RequestPermission()) {
        ServerService.start(context)
    }
    val toggle: (Boolean) -> Unit = { on ->
        when {
            !on -> ServerService.stop(context)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            else -> ServerService.start(context)
        }
    }

    val insets = WindowInsets.safeDrawing.asPaddingValues()
    Column(
        Modifier.fillMaxSize().padding(insets),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        LazyColumn(
            Modifier.widthIn(max = 640.dp).fillMaxWidth(),
            contentPadding = PaddingValues(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item { ServerSwitch(state, toggle) }
            item { AutoStartSwitch() }
            item { BootSwitch() }
            if (state is ServerState.On) item { PairingCard(code) }
            item {
                Text(
                    if (count == 0) "Todavía no llegó ninguna foto" else "$count archivos recibidos",
                    Modifier.padding(top = 16.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (joined > 0) {
                    Text(if (joined == 1) "1 Live Photo unida" else "$joined Live Photos unidas")
                }
                if (remaining > 0) {
                    Text("Uniendo Live Photos, faltan $remaining. Deja la app abierta.")
                }
                joinProblem?.let {
                    Text("Live Photo sin unir: $it", color = MaterialTheme.colorScheme.error)
                }
            }
            items(latest, key = ReceivedFile::key) { ReceivedRow(it) }
        }
    }
}

@Composable
private fun ServerSwitch(state: ServerState, onToggle: (Boolean) -> Unit) {
    val on = state is ServerState.On
    Row(
        Modifier.fillMaxWidth().toggleable(value = on, role = Role.Switch, onValueChange = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text("Recibir fotos", style = MaterialTheme.typography.headlineMedium)
            Text(
                when (state) {
                    ServerState.Off -> "Apagado"
                    is ServerState.On -> state.address?.let { "$it:$DEFAULT_PORT" }
                        ?: "Conecta la tablet al Wi-Fi"
                    is ServerState.Failed -> state.reason
                },
                style = MaterialTheme.typography.bodyLarge,
                color = if (state is ServerState.Failed) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun AutoStartSwitch() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AutoStart.isEnabled(context)) }
    var denied by remember { mutableStateOf(false) }
    fun apply(on: Boolean) {
        AutoStart.setEnabled(context, on)
        enabled = on
    }

    val power = context.getSystemService(PowerManager::class.java)
    // Desde Android 12 una app cerrada solo puede encender un servicio con esta excepción.
    fun allowed() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        power.isIgnoringBatteryOptimizations(context.packageName)

    val askException = rememberLauncherForActivityResult(StartActivityForResult()) {
        denied = !allowed()
        if (!denied) apply(true)
    }

    OptionSwitch(
        title = "Encender al cargar",
        detail = if (denied) "Android necesita ese permiso para encenderla con la app cerrada."
        else "Recibe fotos sola mientras está enchufada y en el Wi-Fi.",
        enabled = enabled,
        isError = denied,
    ) { on ->
        denied = false
        if (!on || allowed()) {
            apply(on)
        } else {
            @SuppressLint("BatteryLife") // No va a Google Play, y sin esto no funciona.
            val request = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri(),
            )
            askException.launch(request)
        }
    }
}

@Composable
private fun BootSwitch() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AutoStart.isOnBoot(context)) }
    // Xiaomi no avisa del inicio a las apps sin ese permiso, y no hay forma de saber si lo tienen.
    val xiaomi = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)
    OptionSwitch(
        title = "Encender al iniciar la tablet",
        detail = "Queda encendida hasta que la apagues." +
            if (xiaomi) " En Xiaomi, permite también su inicio automático en los ajustes." else "",
        enabled = enabled,
    ) { on ->
        AutoStart.setOnBoot(context, on)
        enabled = on
    }
}

@Composable
private fun OptionSwitch(
    title: String, detail: String, enabled: Boolean, isError: Boolean = false, onToggle: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch, onValueChange = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = enabled, onCheckedChange = null)
    }
}

@Composable
private fun PairingCard(code: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Código para el iPhone", style = MaterialTheme.typography.titleMedium)
            Text(
                "${code.take(3)} ${code.drop(3)}",
                Modifier.semantics { contentDescription = code.toList().joinToString(" ") },
                fontSize = 56.sp,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
            )
            Text(
                "Solo hace falta la primera vez. Cambia después de usarlo.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReceivedRow(file: ReceivedFile) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(file.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(
                Formatter.formatShortFileSize(context, file.size) + " · " +
                    DateUtils.getRelativeTimeSpanString(file.receivedAt),
                Modifier.padding(start = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        HorizontalDivider()
    }
}
