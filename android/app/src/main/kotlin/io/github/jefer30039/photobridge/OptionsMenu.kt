package io.github.jefer30039.photobridge

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri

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

@Composable
fun OptionsMenu(
    options: Options, canPair: Boolean, onLog: () -> Unit, onPair: () -> Unit, modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    fun close(action: () -> Unit) = { open = false; action() }

    Box(modifier) {
        FilledIconButton(
            { open = true },
            Modifier.size(48.dp),
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) { Icon(painterResource(R.drawable.ic_more_horiz), "Opciones") }

        DropdownMenu(
            open, { open = false },
            Modifier.width(312.dp),
            offset = DpOffset(0.dp, 8.dp),
            shape = RoundedCornerShape(24.dp),
        ) {
            Action(R.drawable.ic_history, "Registro", onClick = close(onLog))
            Action(R.drawable.ic_phone_iphone, "Conectar un iPhone", enabled = canPair, onClick = close(onPair))
            Separator()
            Toggle(
                R.drawable.ic_bolt, "Encender al cargar",
                if (options.denied) "Android necesita ese permiso para encenderla con la app cerrada."
                else "Mientras está enchufada y en el Wi-Fi.",
                options.whileCharging, options::switchWhileCharging, isError = options.denied,
            )
            Toggle(
                R.drawable.ic_restart_alt, "Encender al iniciar la tablet",
                // Xiaomi no avisa del inicio a las apps sin ese permiso, y no hay forma de saber si lo tienen.
                if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true))
                    "En Xiaomi, permite también su inicio automático en los ajustes."
                else "Queda encendida hasta que la apagues.",
                options.onBoot, options::switchOnBoot,
            )
            Separator()
            Text(
                "Versión ${BuildConfig.VERSION_NAME}",
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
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
    @DrawableRes icon: Int, title: String, detail: String, on: Boolean, onSwitch: (Boolean) -> Unit,
    isError: Boolean = false,
) = Item(icon, Modifier.toggleable(on, role = Role.Switch, onValueChange = onSwitch)) {
    Column(Modifier.weight(1f)) {
        Text(title, fontSize = 17.sp, lineHeight = 21.sp)
        Text(
            detail, fontSize = 13.sp, lineHeight = 17.sp,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Switch(on, onCheckedChange = null)
}

@Composable
private fun Item(@DrawableRes icon: Int, modifier: Modifier, content: @Composable RowScope.() -> Unit) = Row(
    modifier.heightIn(min = 52.dp).padding(horizontal = 20.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    Icon(painterResource(icon), null, Modifier.size(24.dp))
    content()
}
