package com.airlink.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airlink.people.Person
import com.airlink.people.Visibility
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay
import com.airlink.transfer.Peer
import com.airlink.transfer.FxKind
import com.airlink.transfer.Phase
import com.airlink.transfer.TransferController
import com.airlink.transfer.UiState

private enum class Screen { Hidden, Launch, Group, Setup, Choose, Pairing, Connected, Nearby, Visible, Code, Request, Working, Done }

/** The clear pop-up shown over whatever is on screen. */
@Composable
fun PanelScreen(
    controller: TransferController,
    blurred: Boolean,
    ready: Boolean,
    bluetoothOn: Boolean,
    wifiOn: Boolean,
    secondsLeft: Long,
    onBluetooth: () -> Unit,
    onWifi: () -> Unit,
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onClose: () -> Unit,
    onSendUpdate: () -> Unit,
    onVisibility: (Visibility) -> Unit,
    onAccept: () -> Unit,
    needsWifi: Boolean,
    onHide: () -> Unit,
    onResume: () -> Unit,
    onResumePending: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val me by controller.people.profile.collectAsStateWithLifecycle()
    val paired by controller.people.paired.collectAsStateWithLifecycle()
    val visibility by controller.visibility.collectAsStateWithLifecycle()
    val crowd by controller.crowd.collectAsStateWithLifecycle()

    val screen = if (state.phase == Phase.Group) {
        Screen.Group
    } else if (state.launching) {
        Screen.Launch
    } else if (state.refreshing && state.pairing == null && state.phase != Phase.Done) {
        Screen.Connected
    } else if (state.linking && (state.phase == Phase.Connecting || state.phase == Phase.AwaitingApproval)) {
        when {
            state.pairing != null -> Screen.Pairing
            state.syncing -> Screen.Hidden
            ready -> Screen.Choose
            else -> Screen.Setup
        }
    } else when (state.phase) {
        Phase.Idle -> when {
            state.pairing != null -> Screen.Pairing
            !ready -> Screen.Setup
            else -> Screen.Choose
        }
        Phase.Connected -> Screen.Connected
        Phase.Discovering -> Screen.Nearby
        Phase.Advertising -> Screen.Visible
        Phase.Confirm -> Screen.Code
        Phase.Offered -> Screen.Request
        Phase.Done -> Screen.Done
        else -> Screen.Working
    }
    val idle = screen == Screen.Setup || screen == Screen.Choose || screen == Screen.Done
    val time = "%d:%02d".format(secondsLeft / 60, secondsLeft % 60)

    AirLinkTheme(ClearPalette) {
        BackHandler {
            when {
                screen == Screen.Pairing || screen == Screen.Hidden -> controller.dismissPairing()
                screen == Screen.Group -> controller.stopGroup()
                screen == Screen.Working || (screen == Screen.Launch && state.committed) -> onHide()
                idle -> onClose()
                else -> controller.cancel()
            }
        }
        val rise = remember { Animatable(1f) }
        LaunchedEffect(Unit) { rise.animateTo(0f, spring(0.8f, 280f)) }
        val shape = RoundedCornerShape(44.dp)
        // Darker when the phone can't blur, so white text stays readable.
        val shade = if (blurred) 0.6f else 0.9f
        val drag = remember { Animatable(0f) }
        val hideAfter = with(LocalDensity.current) { 90.dp.toPx() }
        val scope = rememberCoroutineScope()
        // While the light is in flight the card stays out of the way.
        var landed by remember { mutableStateOf(0L) }
        val fx = state.fx?.takeIf {
            it.kind != FxKind.Link && it.id != landed && SystemClock.elapsedRealtime() - it.at < it.kind.millis
        }
        LaunchedEffect(fx?.id) {
            if (fx != null) {
                delay(fx.kind.millis)
                landed = fx.id
            }
        }
        if (screen == Screen.Pairing) {
            TapPairing(state, paired, controller)
        } else if (screen == Screen.Launch) {
            Launching(state, controller, released = fx?.kind == FxKind.Launch)
        } else if (screen != Screen.Hidden && fx == null) Box(
            Modifier.fillMaxSize()
                .clickable(remember { MutableInteractionSource() }, indication = null) { if (idle) onClose() }
                .safeDrawingPadding().padding(12.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 640.dp)
                    .graphicsLayer { translationY = rise.value * size.height + drag.value }
                    .clip(shape)
                    .background(Color(0xFF25262B).copy(alpha = shade))
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.White.copy(alpha = 0.20f), Color.White.copy(alpha = 0.05f)),
                        ),
                    )
                    .rim(shape)
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .verticalScroll(rememberScrollState())
                    .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Swipe this area down during a transfer to tuck AirLink away.
                Box(
                    Modifier.fillMaxWidth().height(30.dp).draggable(
                        rememberDraggableState { delta ->
                            scope.launch { drag.snapTo((drag.value + delta).coerceAtLeast(0f)) }
                        },
                        Orientation.Vertical,
                        enabled = screen == Screen.Working,
                        onDragStopped = {
                            if (drag.value > hideAfter) {
                                drag.animateTo(1500f, tween(220))
                                onHide()
                                drag.snapTo(0f)
                            } else {
                                drag.animateTo(0f, spring(0.7f, 400f))
                            }
                        },
                    ),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(Modifier.size(40.dp, 5.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.45f)))
                }
                AnimatedContent(
                    targetState = screen,
                    transitionSpec = {
                        ((fadeIn(tween(300, delayMillis = 60)) + scaleIn(tween(360), initialScale = 0.94f))
                            togetherWith fadeOut(tween(120)))
                            .using(SizeTransform(clip = false) { _, _ -> spring(0.85f, 320f) })
                    },
                    label = "screen",
                ) { target ->
                    Column(
                        Modifier.fillMaxWidth().padding(top = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (target) {
                            Screen.Setup -> Setup(bluetoothOn, wifiOn, needsWifi, time, onBluetooth, onWifi, onClose)
                            Screen.Choose -> Choose(
                                me, time, visibility, state.linking, onVisibility, onSend, onReceive, onClose,
                                if (crowd) controller::startGroup else null,
                            )
                            Screen.Nearby -> Nearby(state, paired, controller)
                            Screen.Pairing, Screen.Hidden, Screen.Launch -> Unit
                            Screen.Group -> Group(controller, onSend)
                            Screen.Connected -> Connected(state, controller, onSend, onResumePending, onSendUpdate)
                            Screen.Visible -> Visible(state, me, controller)
                            Screen.Code -> Code(state, controller)
                            Screen.Request -> Request(state, controller, onAccept)
                            Screen.Working -> Working(state, controller, onHide)
                            Screen.Done -> Done(state, controller, onClose, onSendUpdate, onResume)
                        }
                    }
                }
            }
        }
        if (fx != null) FxLayer(fx.kind, fx.kind.millis)
    }
}

/** Full screen while the sling draws back. */
@Composable
private fun Launching(state: UiState, controller: TransferController, released: Boolean) {
    Box(Modifier.fillMaxSize()) {
        Sling(state.charge, released)
        if (!released) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(60.dp))
                Avatar(state.peerName, state.peerAvatar, 96.dp)
                Spacer(Modifier.height(14.dp))
                Label((if (state.sending) "Sending to " else "Receiving from ") + state.peerName, 24.sp, FontWeight.Bold, align = TextAlign.Center)
                val count = if (state.fileCount > 0) state.fileCount else state.selected.size
                Sub("$count file(s) · ${fileSize(state.total)}", align = TextAlign.Center)
                Spacer(Modifier.weight(1f))
                if (state.committed) HoldButton("Hold to cancel", controller::cancel)
                else Secondary("Cancel", onClick = controller::cancel)
            }
        }
    }
}

@Composable
private fun Setup(
    bluetoothOn: Boolean, wifiOn: Boolean, needsWifi: Boolean, time: String,
    onBluetooth: () -> Unit, onWifi: () -> Unit, onClose: () -> Unit,
) {
    Header("Getting ready", "No internet or mobile data needed", time)
    Appear(0) {
        Pill("Bluetooth", if (bluetoothOn) "On" else "Turn on", if (bluetoothOn) Green else Orange,
            if (bluetoothOn) null else onBluetooth)
    }
    if (needsWifi) Appear(1) {
        Pill("Wi-Fi", if (wifiOn) "On" else "Turn on", if (wifiOn) Green else Orange, if (wifiOn) null else onWifi)
    }
    Appear(2) { Secondary("Turn off", onClick = onClose) }
}

@Composable
private fun Choose(
    me: Person, time: String, visibility: Visibility, linking: Boolean, onVisibility: (Visibility) -> Unit,
    onSend: () -> Unit, onReceive: () -> Unit, onClose: () -> Unit, onGroup: (() -> Unit)?,
) {
    Header(me.name, "Ready to share", "ON $time", Color(0xFF248A3D))
    Card {
        Phones(searching = !linking)
        Label(
            if (linking) "Phone found. Linking… keep them together" else "Touch the tops of the two phones together",
            15.sp, FontWeight.Bold, modifier = Modifier.fillMaxWidth(), align = TextAlign.Center,
        )
    }
    Appear(0) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Action("Send", "Photos and files", up = true, Modifier.weight(1f), onSend)
            Action("Receive", "Be visible", up = false, Modifier.weight(1f), onReceive)
        }
    }
    if (onGroup != null) Primary("Start a group send", onClick = onGroup)
    Appear(1) {
        Card {
            Label("Discovery", 16.sp, FontWeight.SemiBold)
            Row(
                Modifier.fillMaxWidth().clip(CircleShape).background(Color.White.copy(alpha = 0.14f)).padding(3.dp),
            ) {
                listOf(Visibility.Off, Visibility.Paired, Visibility.Everyone).forEach { option ->
                    val selected = option == visibility
                    Pressable(Modifier.weight(1f), { onVisibility(option) }) {
                        Box(
                            Modifier.fillMaxWidth().height(40.dp).clip(CircleShape)
                                .background(if (selected) Color.White else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                option.name, 14.sp, FontWeight.SemiBold,
                                if (selected) Color(0xFF111114) else Color.White,
                            )
                        }
                    }
                }
            }
            Sub(
                when (visibility) {
                    Visibility.Off -> "Nobody can find you unless you tap Receive."
                    Visibility.Paired -> "Only paired devices can reach you, even with this closed."
                    Visibility.Everyone -> "Anyone nearby can send you a request, even with this closed."
                },
            )
        }
    }
    Appear(2) { Secondary(if (visibility == Visibility.Off) "Turn off" else "Close", onClick = onClose) }
}

@Composable
private fun Action(title: String, subtitle: String, up: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Pressable(modifier, onClick) {
        Column(
            Modifier.fillMaxWidth().surface(RoundedCornerShape(30.dp)).padding(vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier.size(68.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.95f)),
                contentAlignment = Alignment.Center,
            ) { Arrow(up) }
            Label(title, 17.sp, FontWeight.Bold)
            Sub(subtitle)
        }
    }
}

@Composable
private fun Arrow(up: Boolean) {
    Canvas(Modifier.size(28.dp)) {
        val w = size.width
        val stroke = 3.2.dp.toPx()
        val tip = if (up) w * 0.12f else w * 0.88f
        val tail = if (up) w * 0.88f else w * 0.12f
        val wing = if (up) w * 0.42f else w * 0.58f
        val color = Color(0xFF17181C)
        drawLine(color, Offset(w / 2, tail), Offset(w / 2, tip), stroke, StrokeCap.Round)
        drawLine(color, Offset(w / 2, tip), Offset(w * 0.2f, wing), stroke, StrokeCap.Round)
        drawLine(color, Offset(w / 2, tip), Offset(w * 0.8f, wing), stroke, StrokeCap.Round)
    }
}

@Composable
private fun Nearby(state: UiState, paired: List<Person>, controller: TransferController) {
    val nearest by controller.nearest.collectAsStateWithLifecycle()
    val close = state.peers.firstOrNull { it.tag == nearest }
    val view = LocalView.current
    LaunchedEffect(close?.id) {
        if (close != null) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
    Header("Universal Tap", "${state.selected.size} file(s) · ${fileSize(state.total)}")
    if (close != null) {
        val saved = paired.firstOrNull { it.id.startsWith(close.tag) }
        Card {
            Column(
                Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Radar { Avatar(close.name, saved?.avatar, 96.dp) }
                Label("Device detected", 13.sp, color = Green)
                Label(close.name, 22.sp, FontWeight.Bold, align = TextAlign.Center)
            }
        }
        Primary("Send to ${close.name}") { controller.connect(close) }
    } else {
        Card {
            Column(
                Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Phones(searching = true)
                Label("Touch the tops of the phones together", 17.sp, FontWeight.Bold, align = TextAlign.Center)
                Sub(
                    if (state.peers.isEmpty()) "Looking for nearby devices… On the other phone, tap Receive."
                    else "Or choose a device below",
                    align = TextAlign.Center,
                )
            }
        }
    }
    if (state.peers.isNotEmpty()) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            state.peers.forEach { peer -> key(peer.id) { PeerBubble(peer, paired, controller) } }
        }
    }
    if (state.message.isNotEmpty()) Sub(state.message, align = TextAlign.Center)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Secondary("Cancel", Modifier.weight(1f), controller::cancel)
        Secondary("Search again", Modifier.weight(1f), controller::discover)
    }
}

@Composable
private fun Connected(
    state: UiState, controller: TransferController, onSend: () -> Unit,
    onResumePending: () -> Unit, onSendUpdate: () -> Unit,
) {
    val pending by controller.pending.collectAsStateWithLifecycle()
    Avatar(state.peerName, state.peerAvatar, 104.dp)
    Label(if (state.refreshing) "Refreshing link…" else "Linked", 15.sp, color = Green)
    Label(state.peerName, 26.sp, FontWeight.Bold, align = TextAlign.Center)
    if (state.refreshing) return
    if (state.inGroup) {
        GroupGuest(state, controller)
        return
    }
    if (state.notice.isNotEmpty()) Sub(state.notice, align = TextAlign.Center)
    val unfinished = pending?.takeIf { it.peerId == state.peerId && state.selected.isEmpty() }
    if (state.selected.isNotEmpty()) {
        Card {
            Label("${state.selected.size} file(s) · ${fileSize(state.total)}", 16.sp, FontWeight.SemiBold)
            state.selected.take(3).forEach { Sub(it.name) }
            if (state.selected.size > 3) Sub("and ${state.selected.size - 3} more")
        }
        Primary("Send", onClick = controller::sendDraft)
        Secondary("Cancel", onClick = controller::clearDraft)
    } else {
        if (unfinished != null) {
            Card {
                Label("Unfinished transfer", 16.sp, FontWeight.SemiBold)
                Sub("${unfinished.files.size} file(s) · ${fileSize(unfinished.bytes)}")
                Primary("Resume", onClick = onResumePending)
                Secondary("Start new", onClick = controller::startNew)
            }
        } else {
            Appear(0) { Primary("Select files", onClick = onSend) }
        }
        if (state.peerVersion < controller.version) Secondary("Send them the update", onClick = onSendUpdate)
        val crowd by controller.crowd.collectAsStateWithLifecycle()
        if (crowd) Secondary("Start a group send", onClick = controller::startGroup)
        Appear(1) { Secondary("Unlink", onClick = controller::cancel) }
    }
}

/** A guest's page: wait for the host, invite a friend, or leave. */
@Composable
private fun GroupGuest(state: UiState, controller: TransferController) {
    if (state.notice.isNotEmpty()) Sub(state.notice, align = TextAlign.Center)
    Card {
        Label("You're in ${state.peerName}'s group", 16.sp, FontWeight.SemiBold)
        Sub("Waiting for ${state.peerName} to send. Only the host can send files.")
    }
    Card {
        Phones(searching = true)
        Label(
            "Invite a friend: they touch the top of their phone to yours",
            14.sp, FontWeight.SemiBold, modifier = Modifier.fillMaxWidth(), align = TextAlign.Center,
        )
    }
    Secondary("Leave group", onClick = controller::cancel)
}

/** Two phones meeting top edge to top edge, with a glow where they touch. */
@Composable
private fun Phones(searching: Boolean) {
    val t by rememberInfiniteTransition(label = "phones").animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(if (searching) 1500 else 800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "approach",
    )
    Canvas(Modifier.fillMaxWidth().height(150.dp)) {
        val w = 58.dp.toPx()
        val h = 68.dp.toPx()
        val gap = 2.dp.toPx() + (1f - t) * 14.dp.toPx()
        val middle = size.height / 2
        val left = (size.width - w) / 2
        val glow = 30.dp.toPx() + t * 30.dp.toPx()
        drawCircle(
            Brush.radialGradient(
                listOf(Color(0xFF64D2FF).copy(alpha = 0.2f + 0.6f * t), Color.Transparent),
                Offset(size.width / 2, middle), glow,
            ),
            glow, Offset(size.width / 2, middle),
        )
        val corner = CornerRadius(15.dp.toPx())
        val notch = Size(20.dp.toPx(), 5.dp.toPx())
        // The upper phone is upside down, so both heads meet in the middle.
        listOf(middle - gap / 2 - h to middle - gap / 2 - 11.dp.toPx(), middle + gap / 2 to middle + gap / 2 + 6.dp.toPx())
            .forEach { (top, notchTop) ->
                drawRoundRect(Color.White.copy(alpha = 0.16f), Offset(left, top), Size(w, h), corner)
                drawRoundRect(Color.White.copy(alpha = 0.75f), Offset(left, top), Size(w, h), corner, Stroke(1.5.dp.toPx()))
                drawRoundRect(
                    Color.White.copy(alpha = 0.85f), Offset((size.width - notch.width) / 2, notchTop), notch,
                    CornerRadius(notch.height / 2),
                )
            }
    }
}

@Composable
private fun PeerBubble(peer: Peer, paired: List<Person>, controller: TransferController) {
    // The short tag only picks which saved picture to show. Identity is verified after connecting.
    val saved = paired.firstOrNull { peer.tag.isNotEmpty() && it.id.startsWith(peer.tag) }
    val pop = remember { Animatable(0.3f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(0.5f, 260f)) }
    Pressable(Modifier.width(88.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value }, {
        controller.connect(peer)
    }) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Avatar(peer.name, saved?.avatar, 72.dp)
            Label(peer.name, 13.sp, lines = 1)
            if (peer.version < controller.version) Sub("Needs update")
            else if (peer.version > controller.version) Sub("Newer version")
            else if (saved != null) Sub("Paired")
        }
    }
}

@Composable
private fun Visible(state: UiState, me: Person, controller: TransferController) {
    val failed = state.message.isNotEmpty()
    Header(
        if (failed) "Not visible yet" else "Ready to receive",
        if (failed) state.message else "Nearby phones see you as ${me.name}",
    )
    Radar { Avatar(me.name, me.avatar, 96.dp) }
    if (!failed) Label("Touch the tops of the phones together", 17.sp, FontWeight.Bold, align = TextAlign.Center)
    if (failed) Primary("Try again", onClick = controller::receive)
    Secondary("Stop", onClick = controller::cancel)
}

@Composable
private fun Code(state: UiState, controller: TransferController) {
    Header("Pair with ${state.peerName}", "Both phones must show this code", "NEW")
    Appear(0) {
        Card {
            Column(
                Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Avatar(state.peerName, state.peerAvatar, 76.dp)
                Label(state.code.toList().joinToString(" "), 40.sp, FontWeight.Bold, lines = 1)
            }
        }
    }
    Primary("Codes match", onClick = controller::confirmCode)
    Secondary("Cancel", onClick = controller::cancel)
}

@Composable
private fun Request(state: UiState, controller: TransferController, onAccept: () -> Unit) {
    Appear(0) { Avatar(state.peerName, state.peerAvatar, 92.dp) }
    Label(state.peerName, 22.sp, FontWeight.Bold, align = TextAlign.Center)
    Sub("wants to send ${state.incoming.size} file(s) · ${fileSize(state.total)}", align = TextAlign.Center)
    if (state.resumed > 0) Label("Resumes: ${fileSize(state.resumed)} already received", 13.sp, color = Green)
    state.incoming.take(4).forEachIndexed { index, item ->
        Appear(index + 1) { Pill(item.name, fileSize(item.size)) }
    }
    if (state.incoming.size > 4) Sub("and ${state.incoming.size - 4} more")
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Secondary("Decline", Modifier.weight(1f), controller::rejectOffer)
        Primary("Accept", Modifier.weight(1f), onAccept)
    }
}

@Composable
private fun Working(state: UiState, controller: TransferController, onHide: () -> Unit) {
    val moving = state.phase == Phase.Transferring && state.total > 0
    val fraction by animateFloatAsState(
        if (state.total > 0) state.bytes.toFloat() / state.total else 0f, tween(400), label = "progress",
    )
    val title = when (state.phase) {
        Phase.Preparing -> "Preparing"
        Phase.Connecting -> "Connecting"
        Phase.AwaitingApproval -> "Waiting"
        Phase.Verifying -> "Verifying"
        else -> if (state.sending) "Sending" else "Receiving"
    }
    val fast = state.link.startsWith("Fast")
    Header(
        title, state.peerName,
        if (state.turbo) "TURBO" else if (state.link.isEmpty()) null else if (fast) "FAST" else "SLOWER",
        if (state.turbo) Blue else if (fast) Color(0xFF248A3D) else Orange,
    )
    if (state.phase == Phase.Connecting || state.phase == Phase.AwaitingApproval) {
        Phones(searching = false)
        Sub(
            if (state.phase == Phase.Connecting) "Establishing secure connection…" else "Connected to ${state.peerName}",
            align = TextAlign.Center,
        )
    } else Ring(if (moving) fraction else null, 188.dp) {
        if (moving) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Label("${(fraction * 100).toInt()}%", 42.sp, FontWeight.Bold)
                Sub(fileSize(state.bytes))
            }
        } else {
            Avatar(state.peerName.ifEmpty { "?" }, state.peerAvatar, 120.dp)
        }
    }
    if (state.fileCount > 0) {
        Sub("${state.fileCount} file(s) · ${fileSize(state.total)}", align = TextAlign.Center)
    } else if (state.currentFile.isNotEmpty()) {
        Label(state.currentFile, align = TextAlign.Center, lines = 1)
    }
    if (state.startedAt > 0) Elapsed(state.startedAt)
    if (moving) {
        Card {
            Bar(fraction)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Stat("Speed", state.speed?.let { "${fileSize(it.current.toLong())}/s" } ?: "–")
                Stat("Average", state.speed?.let { "${fileSize(it.average.toLong())}/s" } ?: "–")
                Stat("Left", state.speed?.etaSeconds?.let { "%d:%02d".format(it / 60, it % 60) } ?: "–")
            }
        }
    }
    val average = state.speed?.average ?: 0.0
    if (moving && average > 0 && average < SLOW && SystemClock.elapsedRealtime() - state.startedAt > 6000) {
        SpeedTips()
    }
    Secondary("Hide, keep transferring", onClick = onHide)
    HoldButton("Hold to cancel", controller::cancel)
}

private const val SLOW = 3_000_000.0

@Composable
private fun SpeedTips() {
    Card {
        Label("Slower than it should be. Next time:", 14.sp, FontWeight.SemiBold)
        Sub("• Turn Wi-Fi on for both phones before connecting")
        Sub("• Disconnect both from Wi-Fi networks, leaving Wi-Fi on")
        Sub("• Turn off hotspot, VPN and battery saver")
        Sub("• Keep the phones within a few steps")
    }
}

private fun duration(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

@Composable
private fun Elapsed(startedAt: Long) {
    val now by produceState(SystemClock.elapsedRealtime(), startedAt) {
        while (true) {
            value = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    Sub("Elapsed ${duration((now - startedAt).coerceAtLeast(0))}", align = TextAlign.Center)
}

@Composable
private fun Stat(name: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Sub(name)
        Label(value, 15.sp, FontWeight.Bold, lines = 1)
    }
}

@Composable
private fun Done(
    state: UiState, controller: TransferController, onClose: () -> Unit, onSendUpdate: () -> Unit,
    onResume: () -> Unit,
) {
    val draw = remember { Animatable(0f) }
    val pop = remember { Animatable(0.4f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(0.45f, 260f)) }
    LaunchedEffect(Unit) { draw.animateTo(1f, tween(500, delayMillis = 180)) }
    val view = LocalView.current
    LaunchedEffect(Unit) {
        if (state.success) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
    Box(
        Modifier.graphicsLayer { scaleX = pop.value; scaleY = pop.value }.size(112.dp).clip(CircleShape)
            .background(if (state.success) Green else Orange),
        contentAlignment = Alignment.Center,
    ) {
        if (state.success) {
            Canvas(Modifier.size(56.dp)) {
                val a = Offset(size.width * 0.12f, size.height * 0.54f)
                val b = Offset(size.width * 0.40f, size.height * 0.80f)
                val c = Offset(size.width * 0.90f, size.height * 0.24f)
                val first = (draw.value / 0.4f).coerceAtMost(1f)
                val second = ((draw.value - 0.4f) / 0.6f).coerceAtLeast(0f)
                val width = 7.dp.toPx()
                drawLine(Color.White, a, a + (b - a) * first, width, StrokeCap.Round)
                if (second > 0f) drawLine(Color.White, b, b + (c - b) * second, width, StrokeCap.Round)
            }
        } else {
            Label("!", 56.sp, FontWeight.Bold, Color.White)
        }
    }
    if (state.success) Label("Transfer complete", 24.sp, FontWeight.Bold)
    Label(state.message, 17.sp, FontWeight.Bold, modifier = Modifier.fillMaxWidth(), align = TextAlign.Center, lines = 4)
    if (state.elapsedMs > 0) {
        val rate = if (state.success && state.total > 0) (state.total - state.resumed) * 1000 / state.elapsedMs.coerceAtLeast(1) else 0L
        Sub(
            "Time: ${duration(state.elapsedMs)}" +
                if (rate > 0) " · ${fileSize(state.total)} at ${fileSize(rate)}/s" else "",
            align = TextAlign.Center,
        )
        if (rate in 1 until SLOW.toLong() && state.total > 20_000_000) SpeedTips()
    }
    if (state.peerVersion in 1 until controller.version) {
        Sub("${state.peerName} has an older AirLink.", align = TextAlign.Center)
        Secondary("Send them the update", onClick = onSendUpdate)
    } else if (state.peerVersion > controller.version) {
        Sub("${state.peerName} has a newer AirLink. Ask them to send it to you.", align = TextAlign.Center)
    }
    if (state.resumable) {
        Sub(
            if (state.sending) "Keep the other phone on AirLink, then resume."
            else "Tap Resume, then ask the sender to resume too.",
            align = TextAlign.Center,
        )
        Primary("Resume", onClick = onResume)
    }
    Primary("Done", onClick = onClose)
    Secondary("Share more", onClick = controller::reset)
}

@Composable
private fun Radar(center: @Composable () -> Unit) {
    val wave by rememberInfiniteTransition(label = "radar").animateFloat(
        0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "wave",
    )
    Box(Modifier.size(196.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            repeat(3) {
                val p = (wave + it / 3f) % 1f
                drawCircle(Color.White.copy(alpha = 0.22f * (1f - p)), radius = size.minDimension / 2 * p)
            }
        }
        center()
    }
}
