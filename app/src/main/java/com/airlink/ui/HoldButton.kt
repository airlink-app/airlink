package com.airlink.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Fills while held for three seconds; letting go early drains it back. */
@Composable
internal fun HoldButton(label: String, onDone: () -> Unit) {
    val fill = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val done by rememberUpdatedState(onDone)
    Box(
        Modifier.fillMaxWidth().height(54.dp).surface(CircleShape)
            // Screen readers already require a deliberate double tap.
            .semantics { onClick(label) { done(); true } }
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    val filling = scope.launch {
                        fill.animateTo(1f, tween(((1f - fill.value) * 3000).toInt(), easing = LinearEasing))
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        done()
                    }
                    tryAwaitRelease()
                    if (fill.value < 1f) {
                        filling.cancel()
                        scope.launch { fill.animateTo(0f, tween(900)) }
                    }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().fillMaxWidth(fill.value).background(Color(0xFFFF453A)))
        Label(label, 16.sp, FontWeight.SemiBold)
    }
}
