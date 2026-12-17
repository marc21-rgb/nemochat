package com.nemochat.app.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import kotlinx.coroutines.delay

/** Orbe «vivo»: respira despacio en reposo y late más rápido y brillante cuando el modelo está trabajando. */
@Composable
fun AliveOrb(size: Dp, busy: Boolean, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "orb")
    val breathe by t.animateFloat(
        0f, 1f, infiniteRepeatable(tween(if (busy) 800 else 3200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breathe",
    )
    val spin by t.animateFloat(
        0f, 360f, infiniteRepeatable(tween(if (busy) 2400 else 9000, easing = LinearEasing)), label = "spin",
    )
    val c1 = MaterialTheme.colorScheme.tertiary
    val c2 = MaterialTheme.colorScheme.primary
    Canvas(modifier.size(size)) {
        val r = this.size.minDimension / 2f
        // halo difuso
        drawCircle(
            Brush.radialGradient(listOf(c1.copy(alpha = 0.28f + 0.30f * breathe), Color.Transparent), center = center, radius = r),
            radius = r * (0.88f + 0.12f * breathe),
        )
        // núcleo con degradado que gira
        rotate(spin, center) {
            drawCircle(
                Brush.sweepGradient(listOf(c1, c2.copy(alpha = 0.85f), c1), center = center),
                radius = r * 0.52f * (0.92f + 0.08f * breathe),
            )
        }
    }
}

/** Entrada suave (aparece subiendo y con fundido). Solo anima si [enabled]; [delayMs] permite escalonar. */
@Composable
fun Modifier.entrance(enabled: Boolean, delayMs: Long = 0L): Modifier {
    val a = remember { Animatable(if (enabled) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (enabled) {
            if (delayMs > 0) delay(delayMs)
            a.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
        }
    }
    return this.graphicsLayer {
        alpha = a.value
        translationY = (1f - a.value) * 28.dp.toPx()
    }
}

/** Parpadeo suave de opacidad (p. ej. «Pensando…»). */
@Composable
fun Modifier.pulse(active: Boolean, low: Float = 0.45f): Modifier {
    val t = rememberInfiniteTransition(label = "pulse")
    val a by t.animateFloat(low, 1f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulseA")
    return if (active) this.alpha(a) else this
}
