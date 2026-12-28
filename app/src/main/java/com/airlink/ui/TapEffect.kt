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

private const val DRAWN = 0.82f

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

// The phones meet top edge to top edge, so light always leaves and arrives through the top of the screen.

/** Waves of light drawn back like a catapult while the files are made ready. [FxKind.Launch] lets go. */
@Composable
internal fun Sling(charge: Float, released: Boolean) {
    val pull by animateFloatAsState(0.35f + 0.65f * charge, tween(1300, easing = FastOutSlowInEasing), label = "pull")
    val drawIn = remember { Animatable(0f) }
    LaunchedEffect(Unit) { drawIn.animateTo(1f, tween(1400, easing = FastOutSlowInEasing)) }
    val loop = rememberInfiniteTransition(label = "strain")
    val strain by loop.animateFloat(
        -1f, 1f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "strain",
    )
    if (released) return
    Canvas(Modifier.fillMaxSize()) {
        val amount = pull * drawIn.value
        drawRect(Color(0xFF05060F).copy(alpha = 0.72f))
        loaded(amount, strain * amount * 6.dp.toPx())
        edgeGlow(0.35f + 0.65f * amount)
    }
}

/** The stretched waves: bowed downwards and packed tighter the further they are drawn. */
private fun DrawScope.loaded(amount: Float, shake: Float) {
    val front = size.height * lerp(0.30f, DRAWN, amount) + shake
    val spacing = lerp(130f, 46f, amount).dp.toPx()
    repeat(4) { i -> wave(front - i * spacing, 0.5f + 0.7f * amount, (0.95f - i * 0.2f)) }
    bloom(Offset(size.width / 2, front), size.width * (0.35f + 0.25f * amount), 0.5f + 0.5f * amount)
}

/** One-off flight of the light: a short wind-up, a hard release, and a settle. */
@Composable
internal fun FxLayer(kind: FxKind, millis: Long) {
    val t = remember(kind) { Animatable(0f) }
    LaunchedEffect(kind) { t.animateTo(1f, tween(millis.toInt(), easing = LinearEasing)) }
    Canvas(Modifier.fillMaxSize()) {
        val p = t.value
        val top = Offset(size.width / 2, 0f)
        val fade = if (p < 0.7f) 1f else (1f - p) / 0.3f
        drawRect(Color(0xFF05060F).copy(alpha = 0.72f * fade))
        when (kind) {
            // The loaded waves snap upwards and leave through the top.
            FxKind.Launch -> {
                val go = p * p * (0.4f + 0.6f * p) // gathers speed without a jolt
                val front = size.height * lerp(DRAWN, -0.45f, go)
                // Bowed down when loaded, whipping over as it flies.
                val curve = lerp(1.2f, -1.1f, smooth((p * 1.3f).coerceAtMost(1f)))
                repeat(4) { i ->
                    wave(front + i * size.height * (0.055f + 0.16f * go), curve, 1f - i * 0.2f)
                }
                bloom(Offset(top.x, front), size.width * (0.6f + 0.3f * p), 1f)
                motes(front, p)
                edgeGlow(1f - p * 0.4f)
            }
            // Comes in through the top, overshoots and springs back.
            FxKind.Arrive -> {
                val front = size.height * lerp(-0.2f, 0.52f, springOut(p))
                val curve = 1.1f * (1f - p) + 0.35f
                repeat(4) { i -> wave(front - i * size.height * 0.11f * (1f - 0.5f * p), curve, fade * (1f - i * 0.2f)) }
                bloom(Offset(top.x, front), size.width * 0.75f, fade)
                if (p > 0.3f) flung(top, (p - 0.3f) / 0.7f)
                edgeGlow(fade)
            }
            // Gathered into the point where the phones meet, then flung down the whole screen.
            FxKind.Link, FxKind.Accept -> {
                if (p < WIND_UP) {
                    val w = p / WIND_UP
                    val gather = smooth(w)
                    repeat(3) { i ->
                        ripple(top, size.height * lerp(0.55f - i * 0.14f, 0.07f + i * 0.025f, gather), w)
                    }
                    bloom(top, size.width * lerp(0.45f, 0.95f, gather), 0.4f + 0.6f * w)
                    edgeGlow(w)
                } else {
                    val r = (p - WIND_UP) / (1f - WIND_UP)
                    flung(top, r)
                    bloom(top, size.width * (0.95f + 0.4f * r), fade)
                    motes(size.height * 1.1f * releaseOut(r), r)
                    edgeGlow(fade)
                }
            }
            // Tugged once, then thrown back out of the top.
            FxKind.Decline -> {
                val front = size.height * if (p < WIND_UP) {
                    lerp(0.42f, 0.55f, smooth(p / WIND_UP))
                } else {
                    val r = (p - WIND_UP) / (1f - WIND_UP)
                    lerp(0.55f, -0.35f, r * r * r)
                }
                repeat(3) { i -> wave(front + i * size.height * 0.06f, 0.9f - 2f * p, fade * (1f - i * 0.25f)) }
                bloom(Offset(top.x, front), size.width * 0.6f, fade, Rose)
            }
        }
    }
}

private const val WIND_UP = 0.28f

/** Very fast off the mark, then easing to a stop. */
private fun releaseOut(t: Float): Float {
    val left = 1f - t
    return 1f - left * left * left
}

/** Eases in and out, so motion never starts or stops abruptly. */
private fun smooth(t: Float): Float = t * t * (3f - 2f * t)

/** Overshoots and settles, like a released band. */
private fun springOut(t: Float): Float =
    1f - kotlin.math.exp(-5f * t) * kotlin.math.cos(7f * t)

/** The iridescent wave fronts, released together and each a beat behind the last. */
private fun DrawScope.flung(origin: Offset, r: Float) {
    repeat(4) { i ->
        val own = ((r - i * 0.09f) / (1f - i * 0.09f)).coerceIn(0f, 1f)
        if (own > 0f) ripple(origin, size.height * 1.2f * releaseOut(own), (1f - own * own) * (1f - i * 0.15f))
    }
}

/** A curved band of light whose middle sits at [y]. Positive [curve] bows downwards, negative upwards. */
private fun DrawScope.wave(y: Float, curve: Float, alpha: Float) {
    val radius = size.width * 1.1f / kotlin.math.abs(curve).coerceAtLeast(0.2f)
    val centre = Offset(size.width / 2, if (curve >= 0f) y - radius else y + radius)
    ripple(centre, radius, alpha)
}

private fun DrawScope.bloom(centre: Offset, radius: Float, strength: Float, tint: Color = Aqua) {
    if (strength <= 0f) return
    drawCircle(
        Brush.radialGradient(
            0f to Color.White.copy(alpha = 0.95f * strength),
            0.28f to tint.copy(alpha = 0.60f * strength),
            0.62f to Violet.copy(alpha = 0.28f * strength),
            1f to Color.Transparent,
            center = centre, radius = radius,
        ),
        radius, centre, blendMode = BlendMode.Plus,
    )
}

/** Motes of light thrown along behind the wave. */
private fun DrawScope.motes(front: Float, p: Float) {
    repeat(30) { i ->
        val lag = (i * 0.137f) % 1f
        val spread = ((i * 0.618f) % 1f - 0.5f) * size.width
        val y = front * (1f - lag * 0.6f) + lag * 40.dp.toPx()
        drawCircle(
            Color.White.copy(alpha = (1f - p) * (1f - lag)),
            (1.5f + i % 3).dp.toPx(), Offset(size.width / 2 + spread * (0.3f + lag), y), blendMode = BlendMode.Plus,
        )
    }
}

private fun DrawScope.ripple(origin: Offset, radius: Float, alpha: Float) {
    if (radius < 1f || alpha <= 0f) return
    val a = alpha.coerceAtMost(1f)
    val band = 90.dp.toPx()
    val outer = radius + band / 2
    val inner = ((radius - band / 2) / outer).coerceIn(0f, 0.97f)
    fun at(f: Float) = inner + (1f - inner) * f
    drawCircle(
        Brush.radialGradient(
            0f to Color.Transparent,
            at(0.15f) to Violet.copy(alpha = 0.30f * a),
            at(0.42f) to Aqua.copy(alpha = 0.46f * a),
            at(0.55f) to Color.White.copy(alpha = 0.70f * a),
            at(0.68f) to Amber.copy(alpha = 0.40f * a),
            at(0.85f) to Rose.copy(alpha = 0.30f * a),
            1f to Color.Transparent,
            center = origin, radius = outer,
        ),
        outer - band / 2, origin, style = Stroke(band), blendMode = BlendMode.Plus,
    )
}

private fun DrawScope.edgeGlow(strength: Float) {
    if (strength <= 0f) return
    val w = 34.dp.toPx()
    val a = 0.55f * strength.coerceAtMost(1f)
    drawRect(Brush.horizontalGradient(listOf(Aqua.copy(alpha = a), Color.Transparent), 0f, w))
    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Rose.copy(alpha = a)), size.width - w, size.width))
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Violet.copy(alpha = a)), size.height - w, size.height))
}
