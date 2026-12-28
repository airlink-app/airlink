package com.airlink.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airlink.people.Person
import com.airlink.transfer.FxKind
import com.airlink.transfer.TransferController
import com.airlink.transfer.UiState

private val Aqua = Color(0xFF6FE3FF)
private val Violet = Color(0xFFB48CFF)
private val Rose = Color(0xFFFF9AC6)
private val Amber = Color(0xFFFFD59A)

private const val REST = 0.64f
private const val DRAWN = 0.82f
private const val CENTRE = 0.40f

private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

/** The linking moment, played on both phones at once. */
@Composable
internal fun TapPairing(state: UiState, paired: List<Person>, controller: TransferController) {
    val peer = state.pairing ?: return
    val saved = paired.firstOrNull { it.id.startsWith(peer.tag) }
    val enter = remember(peer.tag) { Animatable(0f) }
    LaunchedEffect(peer.tag) { enter.animateTo(1f, spring(0.55f, 260f)) }
    Box(Modifier.fillMaxSize()) {
        FxLayer(FxKind.Link, FxKind.Link.millis)
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.graphicsLayer {
                    scaleX = 0.4f + 0.6f * enter.value
                    scaleY = scaleX
                    alpha = enter.value.coerceIn(0f, 1f)
                },
            ) { Avatar(peer.name, saved?.avatar, 140.dp) }
            Spacer(Modifier.height(20.dp))
            Label(peer.name, 30.sp, FontWeight.Bold, align = TextAlign.Center)
            Label("Linked", 17.sp, align = TextAlign.Center)
            Spacer(Modifier.weight(1.4f))
        }
    }
}

/** The sling draws back while the files are made ready. It is let go by [FxKind.Launch]. */
@Composable
internal fun Sling(charge: Float, released: Boolean) {
    val pull by animateFloatAsState(0.3f + 0.7f * charge, tween(850, easing = FastOutSlowInEasing), label = "pull")
    val drawIn = remember { Animatable(0f) }
    LaunchedEffect(Unit) { drawIn.animateTo(1f, tween(800, easing = FastOutSlowInEasing)) }
    val loop = rememberInfiniteTransition(label = "strain")
    val strain by loop.animateFloat(
        -1f, 1f, infiniteRepeatable(tween(90, easing = LinearEasing), RepeatMode.Reverse), label = "strain",
    )
    if (released) return
    Canvas(Modifier.fillMaxSize()) {
        val amount = pull * drawIn.value
        drawRect(Color(0xFF05060F).copy(alpha = 0.72f))
        val orb = Offset(size.width / 2 + strain * amount * 1.5.dp.toPx(), size.height * lerp(REST, DRAWN, amount))
        bands(orb, 0.9f)
        orb(orb, 1f + 0.35f * amount, Color.White)
    }
}

/** One-off flight of the light. */
@Composable
internal fun FxLayer(kind: FxKind, millis: Long) {
    val t = remember(kind) { Animatable(0f) }
    LaunchedEffect(kind) { t.animateTo(1f, tween(millis.toInt(), easing = LinearEasing)) }
    Canvas(Modifier.fillMaxSize()) {
        val p = t.value
        val x = size.width / 2
        fun at(fraction: Float) = Offset(x, size.height * fraction)
        val fade = if (p < 0.75f) 1f else (1f - p) * 4f
        drawRect(Color(0xFF05060F).copy(alpha = 0.72f * if (kind == FxKind.Launch) 1f else fade))
        when (kind) {
            // Flung upwards: slow to leave, then very fast.
            FxKind.Launch -> {
                val y = lerp(DRAWN, -0.15f, p * p * p)
                // The bands snap back and quiver.
                val wobble = (1f - p) * kotlin.math.sin(p * 30f) * 0.05f
                bands(at(REST + wobble), 1f - p)
                trail(at(y), at(minOf(DRAWN, y + 0.35f * p)))
                orb(at(y), 1.35f, Color.White)
            }
            // Comes down from the other phone and settles.
            FxKind.Arrive -> {
                val eased = 1f - (1f - p) * (1f - p) * (1f - p)
                val y = lerp(-0.15f, CENTRE, eased)
                trail(at(y), at(y - 0.3f * (1f - p)))
                if (p > 0.45f) burst(at(CENTRE), (p - 0.45f) / 0.55f)
                orb(at(y), 1.35f - 0.35f * p, Color.White.copy(alpha = fade))
            }
            // Fired from below, bursting where the two phones met.
            FxKind.Link, FxKind.Accept -> {
                val flight = (p / 0.35f).coerceAtMost(1f)
                val y = lerp(DRAWN, CENTRE, 1f - (1f - flight) * (1f - flight))
                if (flight < 1f) {
                    trail(at(y), at(DRAWN))
                    orb(at(y), 1.2f, Color.White)
                } else {
                    burst(at(CENTRE), (p - 0.35f) / 0.65f)
                }
            }
            // Falls away.
            FxKind.Decline -> {
                val y = lerp(CENTRE, 1.15f, p * p)
                trail(at(y), at(y - 0.25f * p))
                orb(at(y), 1f, Rose.copy(alpha = fade))
            }
        }
    }
}

private fun DrawScope.bands(orb: Offset, alpha: Float) {
    if (alpha <= 0f) return
    listOf(0.1f, 0.9f).forEach { side ->
        val post = Offset(size.width * side, size.height * REST)
        drawLine(Violet.copy(alpha = 0.45f * alpha), post, orb, 9.dp.toPx(), StrokeCap.Round)
        drawLine(Color.White.copy(alpha = 0.9f * alpha), post, orb, 2.dp.toPx(), StrokeCap.Round)
        drawCircle(Aqua.copy(alpha = alpha), 7.dp.toPx(), post)
    }
}

private fun DrawScope.orb(centre: Offset, scale: Float, color: Color) {
    val radius = 70.dp.toPx() * scale
    drawCircle(
        Brush.radialGradient(
            0f to color,
            0.22f to Color.White.copy(alpha = 0.9f * color.alpha),
            0.45f to Aqua.copy(alpha = 0.6f * color.alpha),
            0.75f to Violet.copy(alpha = 0.25f * color.alpha),
            1f to Color.Transparent,
            center = centre, radius = radius,
        ),
        radius, centre, blendMode = BlendMode.Plus,
    )
}

private fun DrawScope.trail(head: Offset, tail: Offset) {
    if (kotlin.math.abs(head.y - tail.y) < 1f) return
    drawLine(
        Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.85f), Color.Transparent), head.y, tail.y),
        head, tail, 16.dp.toPx(), StrokeCap.Round, blendMode = BlendMode.Plus,
    )
}

/** Rings and sparks thrown out from where the light lands. */
private fun DrawScope.burst(centre: Offset, p: Float) {
    if (p <= 0f || p >= 1f) return
    val eased = 1f - (1f - p) * (1f - p)
    listOf(Color.White to 1f, Aqua to 0.78f, Violet to 0.6f, Amber to 0.45f).forEach { (color, reach) ->
        drawCircle(
            color.copy(alpha = (1f - p) * 0.8f), size.width * reach * eased, centre,
            style = Stroke((14f * (1f - p) + 1f).dp.toPx()), blendMode = BlendMode.Plus,
        )
    }
    repeat(18) { i ->
        val angle = i * 0.349f
        val far = size.width * (0.35f + 0.25f * ((i * 7) % 5) / 5f) * eased
        drawCircle(
            Color.White.copy(alpha = 1f - p), (2.5f + i % 3).dp.toPx(),
            centre + Offset(kotlin.math.cos(angle) * far, kotlin.math.sin(angle) * far), blendMode = BlendMode.Plus,
        )
    }
    orb(centre, 1.6f * (1f - p), Color.White.copy(alpha = 1f - p))
}
