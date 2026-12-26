package io.github.jefer30039.photobridge

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.core.net.toUri
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

/** Cuándo se enciende sola. */
@Stable
class Options(private val context: Context) {
    var whileCharging by mutableStateOf(AutoStart.isEnabled(context))
        private set
    var onBoot by mutableStateOf(AutoStart.isOnBoot(context))
        private set

    /** Android no dio el permiso que necesita [whileCharging]. */
    var denied by mutableStateOf(false)
        private set
    internal var askException: () -> Unit = {}

    // Desde Android 12 una app cerrada solo puede encender un servicio con esta excepción.
    private fun allowed() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun switchWhileCharging(on: Boolean) {
        denied = false
        if (on && !allowed()) return askException()
        AutoStart.setEnabled(context, on)
        whileCharging = on
    }

    internal fun onAnswer() {
        denied = !allowed()
        if (!denied) switchWhileCharging(true)
    }

    fun switchOnBoot(on: Boolean) {
        AutoStart.setOnBoot(context, on)
        onBoot = on
    }
}

@Composable
fun rememberOptions(): Options {
    val context = LocalContext.current
    val options = remember { Options(context) }
    val launcher = rememberLauncherForActivityResult(StartActivityForResult()) { options.onAnswer() }
    options.askException = {
        @SuppressLint("BatteryLife") // No va a Google Play, y sin esto no funciona.
        val request = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri(),
        )
        launcher.launch(request)
    }
    return options
}

/** El botón «···» se estira hasta convertirse en el menú. Va en la misma ventana: el cristal la necesita detrás. */
@Composable
fun OptionsMenu(
    open: Boolean, onOpen: (Boolean) -> Unit, options: Options, backdrop: Backdrop,
    canPair: Boolean, onLog: () -> Unit, onPair: () -> Unit, insets: PaddingValues,
) {
    val progress = animateFloatAsState(if (open) 1f else 0f, spring(0.8f, 380f, 0.001f), label = "menú")
    val showsMenu by remember { derivedStateOf { progress.value > 0.01f } }
    val inside = rememberLayerBackdrop()
    val touch = rememberTouch()
    val closed = glassColor()
    val opened = menuColor()
    val padding = PaddingValues(
        start = 12.dp, end = 12.dp, top = insets.calculateTopPadding() + 12.dp, bottom = insets.calculateBottomPadding() + 12.dp,
    )

    BackHandler(open) { onOpen(false) }
    Box(Modifier.fillMaxSize()) {
        if (open) {
            // Tocar fuera lo cierra.
            Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onOpen(false) } })
        }
        Layout(
            content = {
                Box(
                    if (open) Modifier else Modifier
                        .then(touch.gesture)
                        .clickable(null, null, role = Role.Button) { onOpen(true) },
                    contentAlignment = Alignment.Center,
                ) { Icon(painterResource(R.drawable.ic_more_horiz), "Opciones".takeUnless { open }) }
                if (open || showsMenu) MenuItems(options, inside, canPair, { onOpen(false); onLog() }, { onOpen(false); onPair() })
            },
            Modifier.align(Alignment.TopEnd).padding(padding)
                .glass(
                    backdrop,
                    shape = { RoundedCornerShape(lerp(24.dp, 30.dp, progress.value.coerceIn(0f, 1f))) },
                    surface = { lerp(closed, opened, progress.value.coerceIn(0f, 1f)) },
                    blur = { lerp(3.dp, 14.dp, progress.value.coerceIn(0f, 1f)) },
                    touch = touch,
                    exported = inside,
                )
                .then(if (open) Modifier.pointerInput(Unit) { detectTapGestures {} } else Modifier),
        ) { parts, constraints ->
            val size = 48.dp.roundToPx()
            val button = parts[0].measure(Constraints.fixed(size, size))
            val menu = parts.getOrNull(1)?.measure(
                Constraints(maxWidth = minOf(312.dp.roundToPx(), constraints.maxWidth), maxHeight = constraints.maxHeight),
            )
            val at = progress.value
            val width = lerp(size, menu?.width ?: size, at).coerceIn(size, constraints.maxWidth)
            val height = lerp(size, menu?.height ?: size, at).coerceIn(size, constraints.maxHeight)
            layout(width, height) {
                menu?.placeWithLayer(width - menu.width, 0) { alpha = ((at - 0.35f) / 0.65f).coerceIn(0f, 1f) }
                button.placeWithLayer(width - size, 0) { alpha = (1 - at * 2.5f).coerceIn(0f, 1f) }
            }
        }
    }
}

@Composable
private fun MenuItems(options: Options, backdrop: Backdrop, canPair: Boolean, onLog: () -> Unit, onPair: () -> Unit) = Column(
    Modifier.width(312.dp).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
) {
    Action(R.drawable.ic_history, "Registro", onClick = onLog)
    Action(R.drawable.ic_phone_iphone, "Conectar un iPhone", enabled = canPair, onClick = onPair)
    Separator()
    Toggle(
        R.drawable.ic_bolt, "Encender al cargar",
        if (options.denied) "Android necesita ese permiso para encenderla con la app cerrada."
        else "Mientras está enchufada y en el Wi-Fi.",
        { options.whileCharging }, options::switchWhileCharging, backdrop, isError = options.denied,
    )
    Toggle(
        R.drawable.ic_restart_alt, "Encender al iniciar la tablet",
        // Xiaomi no avisa del inicio a las apps sin ese permiso, y no hay forma de saber si lo tienen.
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true))
            "En Xiaomi, permite también su inicio automático en los ajustes."
        else "Queda encendida hasta que la apagues.",
        { options.onBoot }, options::switchOnBoot, backdrop,
    )
    Separator()
    Text(
        "Versión ${BuildConfig.VERSION_NAME}",
        Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Separator() = HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 8.dp))

@Composable
private fun Action(@DrawableRes icon: Int, title: String, enabled: Boolean = true, onClick: () -> Unit) =
    Item(icon, Modifier.clickable(enabled, role = Role.Button, onClick = onClick).alpha(if (enabled) 1f else 0.4f)) {
        Text(title, fontSize = 17.sp)
    }

@Composable
private fun Toggle(
    @DrawableRes icon: Int, title: String, detail: String, on: () -> Boolean, onSwitch: (Boolean) -> Unit,
    backdrop: Backdrop, isError: Boolean = false,
) = Item(icon, Modifier.toggleable(on(), role = Role.Switch, onValueChange = onSwitch)) {
    Column(Modifier.weight(1f)) {
        Text(title, fontSize = 17.sp, lineHeight = 21.sp)
        Text(
            detail, fontSize = 13.sp, lineHeight = 17.sp,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    GlassSwitch(on, onSwitch, backdrop)
}

@Composable
private fun Item(@DrawableRes icon: Int, modifier: Modifier, content: @Composable RowScope.() -> Unit) = Row(
    Modifier.padding(horizontal = 8.dp).clip(RoundedCornerShape(20.dp)).then(modifier)
        .heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    Icon(painterResource(icon), null, Modifier.size(24.dp))
    content()
}
