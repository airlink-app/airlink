package com.airlink.ui

import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airlink.people.Person
import com.airlink.transfer.Peer
import com.airlink.transfer.Phase
import com.airlink.transfer.TransferController
import com.airlink.transfer.UiState

private val Ink = Color(0xFF111318)
private val Muted = Color(0xFF6B7080)
private val Blue = Color(0xFF0A7AFF)

private enum class Screen { Home, Profile, Nearby, Visible, Code, Request, Working, Done }

@Composable
fun AirLinkScreen(
    controller: TransferController,
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onPhoto: () -> Unit,
    onAddTile: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val me by controller.people.profile.collectAsStateWithLifecycle()
    val paired by controller.people.paired.collectAsStateWithLifecycle()
    var editing by rememberSaveable { mutableStateOf(false) }

    val screen = when (state.phase) {
        Phase.Idle -> if (editing) Screen.Profile else Screen.Home
        Phase.Discovering -> Screen.Nearby
        Phase.Advertising -> Screen.Visible
        Phase.Confirm -> Screen.Code
        Phase.Offered -> Screen.Request
        Phase.Done -> Screen.Done
        else -> Screen.Working
    }

    MaterialTheme(colorScheme = lightColorScheme(primary = Blue, onSurface = Ink)) {
        Backdrop {
            BackHandler(enabled = screen != Screen.Home) {
                if (screen == Screen.Profile) editing = false else controller.cancel()
            }
            AnimatedContent(
                targetState = screen,
                transitionSpec = {
                    (fadeIn(tween(280)) + scaleIn(initialScale = 0.96f, animationSpec = spring(0.8f, 380f)) +
                        slideInVertically { it / 24 }) togetherWith fadeOut(tween(160))
                },
                label = "screen",
            ) { target ->
                Column(
                    Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    when (target) {
                        Screen.Home -> Home(me, paired, { editing = true }, onSend, onReceive, onAddTile)
                        Screen.Profile -> Profile(me, paired, controller, onPhoto) { editing = false }
                        Screen.Nearby -> Nearby(state, paired, controller)
                        Screen.Visible -> Visible(state, me, controller)
                        Screen.Code -> Code(state, controller)
                        Screen.Request -> Request(state, controller)
                        Screen.Working -> Working(state, controller)
                        Screen.Done -> Done(state, controller)
                    }
                }
            }
        }
    }
}

// ---- screens ----

@Composable
private fun Home(
    me: Person, paired: List<Person>, onProfile: () -> Unit,
    onSend: () -> Unit, onReceive: () -> Unit, onAddTile: () -> Unit,
) {
    Spacer(Modifier.height(16.dp))
    Box(Modifier.clip(CircleShape).clickable(onClick = onProfile)) { Avatar(me.name, me.avatar, 96.dp) }
    Title(me.name)
    Caption("Tap your picture to edit your profile")
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        ActionTile("↑", "Send", Modifier.weight(1f), onSend)
        ActionTile("↓", "Receive", Modifier.weight(1f), onReceive)
    }
    if (paired.isNotEmpty()) {
        Panel {
            Caption("Paired devices")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                paired.forEach { Bubble(it.name, it.avatar) }
            }
        }
    }
    Quiet("Add button to quick settings", onAddTile)
}

@Composable
private fun Profile(
    me: Person, paired: List<Person>, controller: TransferController, onPhoto: () -> Unit, onClose: () -> Unit,
) {
    Title("Your profile")
    Box(Modifier.clip(CircleShape).clickable(onClick = onPhoto)) { Avatar(me.name, me.avatar, 128.dp) }
    Quiet("Change picture", onPhoto)
    Panel {
        Caption("Name")
        BasicTextField(
            value = me.name,
            onValueChange = controller.people::rename,
            singleLine = true,
            textStyle = TextStyle(color = Ink, fontSize = 20.sp),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (paired.isNotEmpty()) {
        Panel {
            Caption("Paired devices")
            paired.forEach { person ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(person.name, person.avatar, 40.dp)
                    Text(person.name, Modifier.weight(1f).padding(horizontal = 12.dp), color = Ink)
                    Quiet("Forget") { controller.people.forget(person.id) }
                }
            }
        }
    }
    Primary("Done", onClose)
}

@Composable
private fun Nearby(state: UiState, paired: List<Person>, controller: TransferController) {
    Title("Choose a device")
    Panel {
        val first = state.selected.firstOrNull()?.name.orEmpty()
        Text(first, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Ink, fontWeight = FontWeight.Medium)
        Caption("${state.selected.size} file(s) · ${size(state.total)}")
    }
    Panel {
        if (state.peers.isEmpty()) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Radar { Dot() } }
            Caption("On the other phone, open AirLink and tap Receive")
        } else {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                state.peers.forEach { peer -> key(peer.id) { PeerBubble(peer, paired, controller) } }
            }
        }
    }
    if (state.message.isNotEmpty()) Caption(state.message)
    Quiet("Search again", controller::discover)
    Quiet("Cancel", controller::cancel)
}

@Composable
private fun PeerBubble(peer: Peer, paired: List<Person>, controller: TransferController) {
    // The short tag only picks which saved picture to show. Identity is verified after connecting.
    val saved = paired.firstOrNull { peer.tag.isNotEmpty() && it.id.startsWith(peer.tag) }
    val pop = remember { Animatable(0.4f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(0.55f, 300f)) }
    Box(Modifier.scale(pop.value).clip(RoundedCornerShape(20.dp)).clickable { controller.connect(peer) }) {
        Bubble(peer.name, saved?.avatar, if (saved != null) "Paired" else null)
    }
}

@Composable
private fun Visible(state: UiState, me: Person, controller: TransferController) {
    Spacer(Modifier.height(48.dp))
    Radar { Avatar(me.name, me.avatar, 104.dp) }
    Title(if (state.message.isEmpty()) "Ready to receive" else "Not visible yet")
    Caption(state.message.ifEmpty { "Visible to nearby devices as ${me.name}" })
    if (state.message.isNotEmpty()) Quiet("Try again", controller::receive)
    Quiet("Stop", controller::cancel)
}

@Composable
private fun Code(state: UiState, controller: TransferController) {
    Spacer(Modifier.height(48.dp))
    Panel {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(state.peerName, state.peerAvatar, 88.dp)
            Title("Pair with ${state.peerName}?")
            Caption("Check that both phones show this code")
            Text(state.code, color = Ink, fontSize = 44.sp, fontWeight = FontWeight.Light, letterSpacing = 6.sp)
        }
    }
    Primary("Codes match", controller::confirmCode)
    Quiet("Cancel", controller::cancel)
}

@Composable
private fun Request(state: UiState, controller: TransferController) {
    Spacer(Modifier.height(32.dp))
    Panel {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Avatar(state.peerName, state.peerAvatar, 96.dp)
            Title(state.peerName)
            Caption("would like to share ${state.incoming.size} file(s) · ${size(state.total)}")
            state.incoming.take(6).forEach {
                Text(it.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Ink)
                Caption("${it.mime} · ${size(it.size)}")
            }
            if (state.incoming.size > 6) Caption("and ${state.incoming.size - 6} more")
        }
    }
    Primary("Accept", controller::acceptOffer)
    Quiet("Decline", controller::rejectOffer)
}

@Composable
private fun Working(state: UiState, controller: TransferController) {
    Spacer(Modifier.height(48.dp))
    val transferring = state.phase == Phase.Transferring && state.total > 0
    val fraction by animateFloatAsState(
        if (state.total > 0) state.bytes.toFloat() / state.total else 0f, tween(300), label = "progress",
    )
    val spin by rememberInfiniteTransition(label = "spin").animateFloat(
        0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "angle",
    )
    Box(contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(156.dp)) {
            val stroke = Stroke(7.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(Color.White.copy(alpha = 0.8f), style = stroke, radius = size.minDimension / 2)
            drawArc(
                Blue, if (transferring) -90f else spin - 90f, if (transferring) 360f * fraction else 70f,
                useCenter = false, style = stroke,
            )
        }
        Avatar(state.peerName.ifEmpty { "?" }, state.peerAvatar, 124.dp)
    }
    Title(
        when (state.phase) {
            Phase.Preparing -> "Preparing…"
            Phase.Connecting -> "Connecting…"
            Phase.AwaitingApproval -> "Waiting…"
            Phase.Verifying -> "Verifying…"
            else -> if (state.sending) "Sending to ${state.peerName}" else "Receiving from ${state.peerName}"
        },
    )
    if (state.currentFile.isNotEmpty()) Caption(state.currentFile)
    if (transferring) {
        Panel {
            Text(
                "${(state.bytes * 100 / state.total)}% · ${size(state.bytes)} of ${size(state.total)}",
                color = Ink,
            )
            state.speed?.let { s ->
                Caption("Now ${size(s.current.toLong())}/s · Average ${size(s.average.toLong())}/s")
                s.etaSeconds?.let { Caption("About ${it / 60}m ${it % 60}s left") }
            }
        }
    }
    Quiet("Cancel", controller::cancel)
}

@Composable
private fun Done(state: UiState, controller: TransferController) {
    Spacer(Modifier.height(96.dp))
    val pop = remember { Animatable(0f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(0.5f, 260f)) }
    Box(
        Modifier.scale(pop.value).size(120.dp).clip(CircleShape)
            .background(if (state.success) Color(0xFF30C46B) else Color(0xFFFF9F0A)),
        contentAlignment = Alignment.Center,
    ) {
        Text(if (state.success) "✓" else "!", color = Color.White, fontSize = 60.sp)
    }
    Title(state.message)
    Primary("Done", controller::reset)
}

// ---- building blocks ----

/** Soft drifting colour behind translucent panels. */
@Composable
private fun Backdrop(content: @Composable () -> Unit) {
    val drift by rememberInfiniteTransition(label = "drift").animateFloat(
        0f, 1f, infiniteRepeatable(tween(9000), RepeatMode.Reverse), label = "offset",
    )
    Box(Modifier.fillMaxSize().background(Color(0xFFF4F6FB))) {
        Canvas(Modifier.fillMaxSize()) {
            fun blob(color: Color, x: Float, y: Float) {
                val center = Offset(size.width * x, size.height * y)
                val radius = size.width * 0.8f
                drawCircle(
                    Brush.radialGradient(listOf(color, Color.Transparent), center, radius), radius, center,
                )
            }
            blob(Color(0x885AB8FF), 0.05f + drift * 0.25f, 0.12f)
            blob(Color(0x66B58CFF), 0.95f - drift * 0.2f, 0.45f)
            blob(Color(0x55FF9EC4), 0.2f + drift * 0.3f, 0.9f)
        }
        content()
    }
}

private fun Modifier.frosted(shape: RoundedCornerShape) = this
    .clip(shape)
    .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.72f), Color.White.copy(alpha = 0.48f))))
    .border(1.dp, Color.White.copy(alpha = 0.9f), shape)

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().frosted(RoundedCornerShape(28.dp)).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

/** Shrinks slightly while pressed. */
@Composable
private fun Pressable(modifier: Modifier, onClick: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, spring(0.6f, 600f), label = "press")
    Box(
        Modifier.scale(scale).then(modifier).clickable(source, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

@Composable
private fun ActionTile(symbol: String, label: String, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier) {
        Pressable(Modifier.fillMaxWidth().height(150.dp).frosted(RoundedCornerShape(32.dp)), onClick) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(symbol, color = Blue, fontSize = 44.sp, fontWeight = FontWeight.Light)
                Text(label, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun Primary(label: String, onClick: () -> Unit) {
    Pressable(Modifier.fillMaxWidth().height(56.dp).clip(CircleShape).background(Blue), onClick) {
        Text(label, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Quiet(label: String, onClick: () -> Unit) {
    Pressable(Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp), onClick) {
        Text(label, color = Blue, fontSize = 16.sp)
    }
}

@Composable
private fun Title(text: String) =
    Text(text, color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)

@Composable
private fun Caption(text: String) = Text(text, color = Muted, fontSize = 14.sp, textAlign = TextAlign.Center)

@Composable
private fun Avatar(name: String, picture: ByteArray?, side: Dp) {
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
            .background(Brush.verticalGradient(listOf(Color(0xFF8EC5FF), Color(0xFF6E7BF2))))
            .border(2.dp, Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            Image(image, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text(name.take(1).uppercase(), color = Color.White, fontSize = (side.value * 0.4f).sp)
        }
    }
}

@Composable
private fun Bubble(name: String, picture: ByteArray?, note: String? = null) {
    Column(Modifier.width(84.dp).padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Avatar(name, picture, 68.dp)
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Ink, fontSize = 13.sp)
        if (note != null) Text(note, color = Blue, fontSize = 11.sp)
    }
}

@Composable
private fun Dot() = Box(Modifier.size(16.dp).clip(CircleShape).background(Blue))

@Composable
private fun Radar(center: @Composable () -> Unit) {
    val wave by rememberInfiniteTransition(label = "radar").animateFloat(
        0f, 1f, infiniteRepeatable(tween(2400, easing = LinearEasing)), label = "wave",
    )
    Box(Modifier.size(220.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            repeat(3) {
                val p = (wave + it / 3f) % 1f
                drawCircle(Blue.copy(alpha = 0.18f * (1f - p)), radius = size.minDimension / 2 * p)
            }
        }
        center()
    }
}

@Composable
private fun size(bytes: Long): String = Formatter.formatFileSize(LocalContext.current, bytes)
