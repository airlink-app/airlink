package com.airlink.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airlink.people.Person
import com.airlink.transfer.TAP_DURATION_MS
import com.airlink.transfer.TransferController
import com.airlink.transfer.UiState
import kotlin.math.PI
import kotlin.math.sin

private val Aqua = Color(0xFF6FE3FF)
private val Violet = Color(0xFFB48CFF)
private val Rose = Color(0xFFFF9AC6)
private val Amber = Color(0xFFFFD59A)

/** The whole-screen linking moment: light pours in from the top edge, where the two phones meet. */
@Composable
internal fun TapPairing(state: UiState, paired: List<Person>, controller: TransferController) {
    val peer = state.pairing ?: return
    val saved = paired.firstOrNull { it.id.startsWith(peer.tag) }
    val progress = remember(peer.tag) { Animatable(0f) }
    LaunchedEffect(peer.tag) { progress.animateTo(1f, tween(TAP_DURATION_MS.toInt(), easing = LinearEasing)) }
    val enter = remember(peer.tag) { Animatable(0f) }
    LaunchedEffect(peer.tag) { enter.animateTo(1f, spring(0.6f, 120f)) }

    Box(Modifier.fillMaxSize()) {
        TapLight(progress = progress.value, fading = false)
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(0.8f))
            Box(
                Modifier.graphicsLayer {
                    scaleX = 0.5f + 0.5f * enter.value
                    scaleY = scaleX
                    alpha = enter.value.coerceIn(0f, 1f)
                    translationY = (1f - enter.value) * -220.dp.toPx()
                },
            ) {
                Ring(if (progress.value < 1f) progress.value else null, 208.dp) { Avatar(peer.name, saved?.avatar, 148.dp) }
            }
            Spacer(Modifier.height(24.dp))
            Label(peer.name, 30.sp, FontWeight.Bold, align = TextAlign.Center)
            Label(if (saved != null) "Connecting…" else "Pairing…", 17.sp, align = TextAlign.Center)
            Spacer(Modifier.weight(1f))
            Sub("Move the phones apart to cancel", align = TextAlign.Center)
            Spacer(Modifier.height(14.dp))
            Secondary("Not now", onClick = controller::dismissPairing)
        }
    }
}

/** [progress] runs 0 to 1. With [fading] set, the light bursts outward and disappears. */
@Composable
internal fun TapLight(progress: Float, fading: Boolean) {
    val loop = rememberInfiniteTransition(label = "light")
    val wave by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(1900, easing = LinearEasing)), label = "wave")
    val breathe by loop.animateFloat(
        0f, 1f, infiniteRepeatable(tween(1100, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breathe",
    )
    Canvas(Modifier.fillMaxSize()) {
        val strength = if (fading) 1f - progress else (0.45f + 0.55f * progress)
        if (strength <= 0f) return@Canvas
        drawRect(Color(0xFF05060F).copy(alpha = 0.55f * strength))
        val origin = Offset(size.width / 2, 0f)
        val reach = size.height * 1.15f

        // Iridescent ripples rolling down the whole screen.
        repeat(4) { i ->
            val p = (wave + i / 4f) % 1f
            ripple(origin, reach * p, (1f - p) * strength)
        }
        if (fading) ripple(origin, reach * progress, 1f - progress)

        // The bright bloom at the point of contact.
        val bloom = size.width * (0.55f + 0.35f * progress + 0.08f * breathe)
        drawCircle(
            Brush.radialGradient(
                0f to Color.White.copy(alpha = 0.95f * strength),
                0.28f to Aqua.copy(alpha = 0.60f * strength),
                0.62f to Violet.copy(alpha = 0.28f * strength),
                1f to Color.Transparent,
                center = origin, radius = bloom,
            ),
            bloom, origin, blendMode = BlendMode.Plus,
        )

        edgeGlow(strength * (0.6f + 0.4f * breathe))

        // Motes of light drawn up towards the other phone.
        repeat(34) { i ->
            val p = (wave * (1 + i % 2) + i * 0.137f) % 1f
            val spread = ((i * 0.618f) % 1f - 0.5f) * size.width
            val x = size.width / 2 + spread * (1f - p) + sin((p + i) * 2 * PI).toFloat() * 14.dp.toPx()
            val y = size.height * 0.85f * (1f - p)
            drawCircle(
                Color.White.copy(alpha = strength * p * 0.8f),
                (1.5f + i % 3).dp.toPx(), Offset(x, y), blendMode = BlendMode.Plus,
            )
        }
    }
}

private fun DrawScope.ripple(origin: Offset, radius: Float, alpha: Float) {
    if (radius < 1f || alpha <= 0f) return
    val band = 90.dp.toPx()
    val outer = radius + band / 2
    val inner = ((radius - band / 2) / outer).coerceIn(0f, 0.97f)
    fun at(f: Float) = inner + (1f - inner) * f
    drawCircle(
        Brush.radialGradient(
            0f to Color.Transparent,
            at(0.15f) to Violet.copy(alpha = 0.22f * alpha),
            at(0.42f) to Aqua.copy(alpha = 0.34f * alpha),
            at(0.55f) to Color.White.copy(alpha = 0.55f * alpha),
            at(0.68f) to Amber.copy(alpha = 0.30f * alpha),
            at(0.85f) to Rose.copy(alpha = 0.22f * alpha),
            1f to Color.Transparent,
            center = origin, radius = outer,
        ),
        outer - band / 2, origin, style = Stroke(band), blendMode = BlendMode.Plus,
    )
}

private fun DrawScope.edgeGlow(strength: Float) {
    val w = 34.dp.toPx()
    val a = 0.55f * strength
    drawRect(Brush.horizontalGradient(listOf(Aqua.copy(alpha = a), Color.Transparent), 0f, w))
    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Rose.copy(alpha = a)), size.width - w, size.width))
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Violet.copy(alpha = a)), size.height - w, size.height))
}
