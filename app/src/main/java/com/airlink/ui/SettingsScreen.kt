package com.airlink.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airlink.transfer.TransferController

private val durations = listOf(1, 3, 5, 10)

/** The app itself: profile and settings only, on plain white. */
@Composable
fun SettingsScreen(
    controller: TransferController, versionName: String, onPhoto: () -> Unit, onAddTile: () -> Unit,
    onSendApp: () -> Unit, onCheckUpdate: () -> Unit,
) {
    val me by controller.people.profile.collectAsStateWithLifecycle()
    val paired by controller.people.paired.collectAsStateWithLifecycle()
    var minutes by remember { mutableStateOf(controller.people.onMinutes) }
    var groupTest by remember { mutableStateOf(controller.people.groupTest) }
    AirLinkTheme(WhitePalette) {
        Column(
            Modifier.fillMaxSize().background(Color.White).safeDrawingPadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Label("AirLink", 34.sp, FontWeight.Bold, modifier = Modifier.padding(start = 6.dp, bottom = 4.dp))
            Appear(0) {
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Pressable(Modifier, onPhoto) { Avatar(me.name, me.avatar, 72.dp) }
                        Column(Modifier.weight(1f).padding(start = 16.dp)) {
                            BasicTextField(
                                value = me.name,
                                onValueChange = controller.people::rename,
                                singleLine = true,
                                textStyle = TextStyle(
                                    color = WhitePalette.text, fontSize = 21.sp,
                                    fontFamily = Inter, fontWeight = FontWeight.Bold,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Sub("Tap the name or picture to change it")
                        }
                    }
                }
            }
            Appear(1) {
                Card {
                    Label("Stay on for", 16.sp, FontWeight.SemiBold)
                    Segments(minutes) { minutes = it; controller.people.onMinutes = it }
                    Sub("AirLink stops searching and hides itself after this.")
                }
            }
            Appear(2) {
                Card {
                    Label("Group send · speed test", 16.sp, FontWeight.SemiBold)
                    Pill("Connection mode", if (groupTest) "Group" else "Normal", if (groupTest) Green else null) {
                        groupTest = !groupTest
                        controller.setGroupTest(groupTest)
                    }
                    Sub("Set both phones the same, then link again. The result of each send shows the speed.")
                }
            }
            Appear(2) {
                Card(Modifier.animateContentSize(spring(0.85f, 350f))) {
                    Label("Paired devices", 16.sp, FontWeight.SemiBold)
                    if (paired.isEmpty()) Sub("Devices appear here after you pair them once.")
                    paired.forEachIndexed { index, person ->
                        key(person.id) {
                            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(WhitePalette.track))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Avatar(person.name, person.avatar, 42.dp)
                                Label(person.name, modifier = Modifier.weight(1f).padding(horizontal = 12.dp), lines = 1)
                                Pressable(Modifier.padding(8.dp), { controller.people.forget(person.id) }) {
                                    Label("Forget", color = Color(0xFFFF3B30))
                                }
                            }
                        }
                    }
                }
            }
            Appear(3) {
                Card {
                    Label("Updates · version $versionName", 16.sp, FontWeight.SemiBold)
                    Pill("Send AirLink to another phone", "›", onClick = onSendApp)
                    Pill("Check for a newer version", "›", onClick = onCheckUpdate)
                }
            }
            Appear(4) { Primary("Add to quick settings", onClick = onAddTile) }
            Sub(
                "Send and receive from quick settings or the Share menu.",
                Modifier.fillMaxWidth(), TextAlign.Center,
            )
        }
    }
}

/** A segmented control with a sliding selection. */
@Composable
private fun Segments(selected: Int, onSelect: (Int) -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(44.dp).clip(CircleShape).background(WhitePalette.track).padding(3.dp),
    ) {
        val width = maxWidth / durations.size
        val x by animateDpAsState(width * durations.indexOf(selected).coerceAtLeast(0), spring(0.75f, 400f), "slide")
        Box(Modifier.offset(x = x).width(width).fillMaxHeight().shadow(3.dp, CircleShape).background(Color.White))
        Row(Modifier.fillMaxSize()) {
            durations.forEach { option ->
                Pressable(Modifier.weight(1f).fillMaxHeight(), { onSelect(option) }) {
                    Label("$option min", 14.sp, if (option == selected) FontWeight.Bold else FontWeight.Medium)
                }
            }
        }
    }
}
