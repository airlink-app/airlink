package com.airlink.ui

import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airlink.R

internal val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)

internal val Blue = Color(0xFF0A84FF)
internal val Green = Color(0xFF30D158)
internal val Orange = Color(0xFFE08A00)

/** Colours for the two surfaces: clear panels over the wallpaper, and the white app. */
internal data class Palette(
    val text: Color, val secondary: Color, val card: Color, val track: Color, val rim: Boolean,
)

internal val ClearPalette = Palette(
    Color.White, Color.White.copy(alpha = 0.72f), Color.White.copy(alpha = 0.11f),
    Color.White.copy(alpha = 0.24f), true,
)
internal val WhitePalette = Palette(
    Color(0xFF0B0B0F), Color(0xFF75757F), Color(0xFFF4F4F7), Color(0xFFE3E3E9), false,
)
internal val LocalPalette = staticCompositionLocalOf { WhitePalette }

@Composable
internal fun AirLinkTheme(palette: Palette, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = lightColorScheme(primary = Blue)) {
        CompositionLocalProvider(LocalPalette provides palette) {
            ProvideTextStyle(TextStyle(fontFamily = Inter, color = palette.text), content)
        }
    }
}

/** A bright edge that catches light at two opposite corners. */
internal fun Modifier.rim(shape: Shape) = border(
    1.2.dp,
    Brush.linearGradient(
        0f to Color.White.copy(alpha = 0.85f),
        0.3f to Color.White.copy(alpha = 0.14f),
        0.7f to Color.White.copy(alpha = 0.10f),
        1f to Color.White.copy(alpha = 0.60f),
    ),
    shape,
)

@Composable
internal fun Modifier.surface(shape: Shape): Modifier {
    val p = LocalPalette.current
    val base = clip(shape).background(p.card)
    return if (p.rim) base.rim(shape) else base
}

@Composable
internal fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().surface(RoundedCornerShape(26.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun Label(
    text: String, size: TextUnit = 15.sp, weight: FontWeight = FontWeight.Medium,
    color: Color = LocalPalette.current.text, modifier: Modifier = Modifier,
    align: TextAlign = TextAlign.Start, lines: Int = 2,
) = Text(
    text, modifier, color = color, fontSize = size, fontWeight = weight, textAlign = align,
    maxLines = lines, overflow = TextOverflow.Ellipsis, lineHeight = size * 1.28f,
)

@Composable
internal fun Sub(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) =
    Label(text, 13.sp, color = LocalPalette.current.secondary, modifier = modifier, align = align, lines = 3)

/** Title and subtitle on the left, a status badge on the right. */
@Composable
internal fun Header(title: String, subtitle: String, badge: String? = null, badgeColor: Color = Orange) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Label(title, 19.sp, FontWeight.Bold)
            Sub(subtitle)
        }
        if (badge != null) {
            Box(Modifier.clip(CircleShape).background(badgeColor).padding(horizontal = 14.dp, vertical = 7.dp)) {
                Label(badge, 12.sp, FontWeight.Bold, Color.White)
            }
        }
    }
}

/** A rounded row with an optional status dot and a value on the right. */
@Composable
internal fun Pill(label: String, value: String, dot: Color? = null, onClick: (() -> Unit)? = null) {
    val row = @Composable {
        Row(
            Modifier.fillMaxWidth().surface(CircleShape).padding(horizontal = 18.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label(label, modifier = Modifier.weight(1f), lines = 1)
            if (dot != null) Box(Modifier.padding(horizontal = 8.dp).size(8.dp).clip(CircleShape).background(dot))
            Label(value, weight = FontWeight.Bold, lines = 1)
        }
    }
    if (onClick == null) row() else Pressable(Modifier.fillMaxWidth(), onClick) { row() }
}

@Composable
internal fun Bar(fraction: Float) {
    val p = LocalPalette.current
    Box(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(p.track)) {
        Box(
            Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).clip(CircleShape)
                .background(if (p.rim) Color.White else Blue),
        )
    }
}

/** Shrinks softly while pressed. */
@Composable
internal fun Pressable(modifier: Modifier, onClick: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, spring(0.55f, 500f), label = "press")
    Box(
        modifier.graphicsLayer { scaleX = scale; scaleY = scale }
            .clickable(source, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/** Fades and lifts in, slightly later for each step. */
@Composable
internal fun Appear(step: Int, content: @Composable () -> Unit) {
    val t = remember { Animatable(0f) }
    LaunchedEffect(Unit) { t.animateTo(1f, tween(420, delayMillis = step * 55, easing = FastOutSlowInEasing)) }
    Box(
        Modifier.graphicsLayer { alpha = t.value; translationY = (1f - t.value) * 24.dp.toPx() },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
internal fun Primary(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val clear = LocalPalette.current.rim
    Pressable(modifier.fillMaxWidth(), onClick) {
        Box(
            Modifier.fillMaxWidth().height(54.dp).clip(CircleShape).background(if (clear) Color.White else Blue),
            contentAlignment = Alignment.Center,
        ) { Label(label, 16.sp, FontWeight.Bold, if (clear) Color(0xFF111114) else Color.White) }
    }
}

@Composable
internal fun Secondary(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Pressable(modifier.fillMaxWidth(), onClick) {
        Box(Modifier.fillMaxWidth().height(54.dp).surface(CircleShape), contentAlignment = Alignment.Center) {
            Label(label, 16.sp, FontWeight.SemiBold)
        }
    }
}

@Composable
internal fun Ring(fraction: Float?, side: Dp, content: @Composable () -> Unit) {
    val p = LocalPalette.current
    val spin by rememberInfiniteTransition(label = "spin").animateFloat(
        0f, 360f, infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "angle",
    )
    val arc = if (p.rim) Color.White else Blue
    Box(Modifier.size(side), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(6.dp)) {
            val stroke = Stroke(9.dp.toPx(), cap = StrokeCap.Round)
            drawArc(p.track, 0f, 360f, false, style = stroke)
            val start = if (fraction == null) spin - 90f else -90f
            drawArc(arc, start, if (fraction == null) 80f else 360f * fraction, false, style = stroke)
        }
        content()
    }
}

@Composable
internal fun Avatar(name: String, picture: ByteArray?, side: Dp) {
    // Pictures from other devices are untrusted: check dimensions before decoding.
    val image = remember(picture) {
        picture?.let {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(it, 0, it.size, bounds)
            if (bounds.outWidth in 1..512 && bounds.outHeight in 1..512) {
                BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap()
            } else {
                null
            }
        }
    }
    Box(
        Modifier.size(side).clip(CircleShape)
            .background(Brush.verticalGradient(listOf(Color(0xFFA9B0BD), Color(0xFF6C7382))))
            .rim(CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            Image(image, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Label(name.take(1).uppercase(), (side.value * 0.4f).sp, FontWeight.SemiBold, Color.White)
        }
    }
}

@Composable
internal fun fileSize(bytes: Long): String = Formatter.formatFileSize(LocalContext.current, bytes)
