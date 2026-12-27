package io.github.jefer30039.photobridge

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlin.math.abs
import kotlin.math.tanh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

// El cristal de iOS, con la biblioteca Backdrop. El botón y el interruptor siguen los ejemplos de su
// repositorio: https://github.com/Kyant0/AndroidLiquidGlass (Kyant, Apache 2.0).
// Deforma lo que hay detrás desde Android 13 y lo desenfoca desde Android 12; antes es casi opaco.

private val blurs = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@Composable
fun glassColor(): Color =
    if (isSystemInDarkTheme()) Color(0xFF2C2C2E).copy(alpha = if (blurs) 0.55f else 0.96f)
    else Color(0xFFF7F7FA).copy(alpha = if (blurs) 0.55f else 0.96f)

/** Más opaco: encima va texto que se tiene que leer. */
@Composable
fun menuColor(): Color =
    if (isSystemInDarkTheme()) Color(0xFF1C1C1E).copy(alpha = if (blurs) 0.68f else 0.98f)
    else Color(0xFFFAFAFA).copy(alpha = if (blurs) 0.68f else 0.98f)

fun Modifier.glass(
    backdrop: Backdrop,
    shape: () -> Shape,
    surface: () -> Color,
    blur: Dp = 3.dp,
    touch: Touch? = null,
    exported: LayerBackdrop? = null,
): Modifier = drawBackdrop(
    backdrop, shape,
    effects = {
        vibrancy()
        blur(blur.toPx())
        lens(12.dp.toPx(), 24.dp.toPx())
    },
    shadow = { Shadow(radius = 20.dp, color = Color.Black.copy(alpha = 0.12f)) },
    layerBlock = touch?.let { { it.deform(this) } },
    exportedBackdrop = exported,
    onDrawSurface = { drawRect(surface()) },
)

/** La pantalla vista desde un sitio fijo: lo que hay encima se puede mover sin volver a dibujar el cristal. */
@Stable
class StillBackdrop(private val screen: LayerBackdrop) : Backdrop {
    var offset by mutableStateOf(Offset.Zero)
    override val isCoordinatesDependent = false

    override fun DrawScope.drawBackdrop(
        density: Density, coordinates: LayoutCoordinates?, layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) = translate(-offset.x, -offset.y) { drawLayer(screen.graphicsLayer) }
}

/** El dedo sobre un cristal: lo hincha, tira de él y deja un brillo. */
@Stable
class Touch(private val scope: CoroutineScope) {
    private val press = Animatable(0f)
    private val position = Animatable(Offset.Zero, Offset.VectorConverter)
    private var start = Offset.Zero

    /** Solo mira: el toque lo atiende quien lo use. */
    val gesture = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            start = down.position
            scope.launch { position.snapTo(start) }
            scope.launch { press.animateTo(1f, soft()) }
            try {
                do {
                    val event = awaitPointerEvent()
                    event.changes.firstOrNull { it.id == down.id }?.let { scope.launch { position.snapTo(it.position) } }
                } while (event.changes.any { it.pressed })
            } finally {
                scope.launch { press.animateTo(0f, soft()) }
                scope.launch { position.animateTo(start, soft()) }
            }
        }
    }

    val shine = Modifier.drawWithContent {
        drawContent()
        if (press.value > 0f) {
            val light = Brush.radialGradient(
                listOf(Color.White.copy(alpha = 0.22f * press.value.coerceIn(0f, 1f)), Color.Transparent),
                position.value, size.minDimension * 1.5f,
            )
            drawRect(light, blendMode = BlendMode.Plus)
        }
    }

    fun deform(layer: GraphicsLayerScope) = with(layer) {
        val limit = size.minDimension
        if (limit <= 0f) return@with
        val pull = position.value - start
        translationX = limit * tanh(0.05f * pull.x / limit)
        translationY = limit * tanh(0.05f * pull.y / limit)
        val grow = 4.dp.toPx() / size.height
        val stretch = pull / size.maxDimension
        scaleX = 1f + grow * (press.value + abs(stretch.x).coerceAtMost(1f) * (size.width / size.height).coerceAtMost(1f))
        scaleY = 1f + grow * (press.value + abs(stretch.y).coerceAtMost(1f) * (size.height / size.width).coerceAtMost(1f))
    }

    private fun <T> soft() = spring<T>(0.5f, 300f)
}

@Composable
fun rememberTouch(): Touch {
    val scope = rememberCoroutineScope()
    return remember { Touch(scope) }
}

@Composable
fun GlassButton(
    onClick: () -> Unit, backdrop: Backdrop, surface: () -> Color, modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val touch = rememberTouch()
    Box(
        modifier
            .glass(backdrop, { CircleShape }, surface, touch = touch)
            .glassEdge(CircleShape)
            .clickable(null, null, role = Role.Button, onClick = onClick)
            .then(touch.gesture)
            .then(touch.shine),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/** Sobre un fondo liso el cristal no se distinguiría: iOS le pone también un borde muy fino. */
@Composable
fun Modifier.glassEdge(shape: Shape): Modifier =
    border(0.5.dp, if (isSystemInDarkTheme()) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.10f), shape)

/** Al tocarlo, el botón se vuelve una gota de cristal que se puede arrastrar. */
@Composable
fun GlassSwitch(on: () -> Boolean, onSwitch: (Boolean) -> Unit, backdrop: Backdrop, modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    val accent = if (dark) Color(0xFF30D158) else Color(0xFF34C759)
    val off = if (dark) Color(0xFF787880).copy(alpha = 0.36f) else Color(0xFF787878).copy(alpha = 0.2f)
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val travel = with(LocalDensity.current) { 20.dp.toPx() }
    val scope = rememberCoroutineScope()
    val position = remember { Animatable(if (on()) 1f else 0f) }
    val press = remember { Animatable(0f) }
    val track = rememberLayerBackdrop()

    suspend fun settle() {
        position.animateTo(if (on()) 1f else 0f, spring(1f, 700f))
        press.animateTo(0f, spring(0.7f, 300f))
    }
    // También cambia si se toca el resto de la fila.
    LaunchedEffect(Unit) {
        snapshotFlow { on() }.drop(1).collectLatest {
            launch { press.animateTo(1f, spring(1f, 1000f)) }
            settle()
        }
    }
    val gesture = Modifier.pointerInput(direction) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume() // Si no, la fila lo cambiaría otra vez.
            scope.launch { press.animateTo(1f, spring(0.6f, 300f)) }
            var moved = 0f
            var at = position.value
            var lifted = false
            try {
                while (!lifted) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    val step = (change.position.x - change.previousPosition.x) * direction
                    moved += abs(step)
                    if (moved > viewConfiguration.touchSlop) {
                        at = (at + step / travel).coerceIn(0f, 1f)
                        scope.launch { position.snapTo(at) }
                    }
                    change.consume()
                    lifted = !change.pressed
                }
            } finally {
                val wanted = if (moved > viewConfiguration.touchSlop) at >= 0.5f else !on()
                if (lifted && wanted != on()) onSwitch(wanted)
                scope.launch { settle() }
            }
        }
    }

    Box(modifier.then(gesture), contentAlignment = Alignment.CenterStart) {
        Box(
            Modifier.layerBackdrop(track).clip(CircleShape)
                .drawBehind { drawRect(lerp(off, accent, position.value)) }
                .size(64.dp, 28.dp),
        )
        Box(
            Modifier
                .graphicsLayer { translationX = direction * (2.dp.toPx() + travel * position.value) }
                .drawBackdrop(
                    rememberCombinedBackdrop(
                        backdrop,
                        rememberBackdrop(track) { draw ->
                            scale(lerp(2f / 3f, 0.75f, press.value), lerp(0f, 0.75f, press.value)) { draw() }
                        },
                    ),
                    shape = { CircleShape },
                    effects = {
                        val pressed = press.value.coerceIn(0f, 1f)
                        if (pressed > 0f) {
                            blur(8.dp.toPx() * (1 - pressed))
                            lens(5.dp.toPx() * pressed, 10.dp.toPx() * pressed, chromaticAberration = true)
                        }
                    },
                    highlight = { Highlight.Ambient.copy(alpha = press.value.coerceIn(0f, 1f)) },
                    shadow = { Shadow(radius = 4.dp, color = Color.Black.copy(alpha = 0.08f)) },
                    innerShadow = { press.value.coerceIn(0f, 1f).let { InnerShadow(radius = 4.dp * it, alpha = it) } },
                    layerBlock = {
                        scaleX = 1f + 0.5f * press.value
                        scaleY = 1f + 0.5f * press.value
                    },
                    // En reposo es blanco y no deja ver nada.
                    onDrawBackdrop = { draw -> if (press.value > 0f) draw() },
                    onDrawSurface = { drawRect(Color.White.copy(alpha = 1f - press.value.coerceIn(0f, 1f) * if (blurs) 1f else 0.3f)) },
                )
                .size(40.dp, 24.dp),
        )
    }
}
