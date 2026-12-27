package io.github.jefer30039.photobridge

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

private val Green = Color(0xFF34C759)
private val Orange = Color(0xFFFF9500)

/** El estado de un vistazo. Con las animaciones de Android desactivadas, se queda quieto. */
@Composable
fun StatusIcon(phase: Phase, still: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val tint by animateColorAsState(
        when (phase) {
            Phase.Off, Phase.Starting -> colors.outline
            Phase.Pairing, Phase.Ready, Phase.Receiving -> colors.primary
            Phase.Received -> Green
            Phase.NoWifi, Phase.Failed -> Orange
        },
        tween(400), label = "color",
    )
    Box(Modifier.size(152.dp), contentAlignment = Alignment.Center) {
        AnimatedVisibility(phase == Phase.Ready, enter = fadeIn(tween(600)), exit = fadeOut()) { Waves(tint, still) }
        AnimatedContent(
            symbol(phase),
            transitionSpec = {
                val pop = spring<Float>(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow)
                (fadeIn() + scaleIn(pop, initialScale = 0.5f)) togetherWith (fadeOut() + scaleOut(targetScale = 0.5f))
            },
            contentAlignment = Alignment.Center,
            label = "icono",
        ) { icon ->
            if (icon == null) FallingArrow(tint, still) else Icon(painterResource(icon), null, Modifier.size(76.dp), tint)
        }
    }
}

/** `null` mientras llegan fotos: esa se dibuja, porque se mueve. */
@DrawableRes
private fun symbol(phase: Phase): Int? = when (phase) {
    Phase.Off, Phase.Starting, Phase.Ready -> R.drawable.ic_photo_library
    Phase.Pairing -> R.drawable.ic_phone_iphone
    Phase.Receiving -> null
    Phase.Received -> R.drawable.ic_check_circle
    Phase.NoWifi -> R.drawable.ic_wifi_off
    Phase.Failed -> R.drawable.ic_warning
}

/** De 0 a 1 una y otra vez. Con [still] se detiene, y luego sigue desde donde estaba. */
@Composable
private fun rememberLoop(millis: Int, still: Boolean): State<Float> {
    val time = rememberInfiniteTransition(label = "bucle")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(millis, easing = LinearEasing)), label = "bucle")
    val shown = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(time, still) {
        if (still) return@LaunchedEffect
        val shift = shown.floatValue - time.value + 1f
        snapshotFlow { time.value }.collect { shown.floatValue = (it + shift) % 1f }
    }
    return shown
}

/** Ondas suaves: está atenta a que llegue algo. */
@Composable
private fun Waves(color: Color, still: Boolean) {
    val time by rememberLoop(3_600, still)
    Canvas(Modifier.fillMaxSize()) {
        for (wave in 0..1) {
            val progress = (time + wave * 0.5f) % 1f
            val radius = size.minDimension / 2 * (0.55f + 0.45f * progress)
            drawCircle(color.copy(alpha = 0.16f * (1 - progress)), radius)
        }
    }
}

/**
 * Una flecha que sale por abajo, vuelve a entrar por arriba y se detiene un momento. Empieza y acaba
 * en el centro: ahí se queda con las animaciones desactivadas.
 */
@Composable
private fun FallingArrow(color: Color, still: Boolean) {
    val time by rememberLoop(1_500, still)
    Canvas(Modifier.size(64.dp)) {
        val width = 5.dp.toPx()
        drawCircle(color, (size.minDimension - width) / 2, style = Stroke(width))
        val ring = Path().apply { addOval(Rect(center, size.minDimension / 2 - width)) }
        val travel = size.height * when {
            time < 0.15f || time > 0.85f -> 0f
            time < 0.5f -> Leaving.transform((time - 0.15f) / 0.35f)
            else -> Arriving.transform((time - 0.5f) / 0.35f) - 1
        }
        clipPath(ring) {
            val middle = center + Offset(0f, travel)
            val half = size.height * 0.2f
            val tip = middle + Offset(0f, half)
            drawLine(color, middle - Offset(0f, half), tip, width, StrokeCap.Round)
            drawLine(color, tip, tip + Offset(-half * 0.8f, -half * 0.8f), width, StrokeCap.Round)
            drawLine(color, tip, tip + Offset(half * 0.8f, -half * 0.8f), width, StrokeCap.Round)
        }
    }
}

private val Arriving = CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val Leaving = CubicBezierEasing(0.8f, 0f, 1f, 1f)
