package com.airlink.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airlink.transfer.Phase
import com.airlink.transfer.TransferController
import com.airlink.transfer.UiState

@Composable
fun AirLinkScreen(controller: TransferController, onSend: () -> Unit, onReceive: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(Modifier.fillMaxSize()) {
            BackHandler(enabled = state.phase != Phase.Idle) { controller.cancel() }
            Column(
                Modifier.safeDrawingPadding().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("AirLink", style = MaterialTheme.typography.displaySmall)
                when (state.phase) {
                    Phase.Idle -> {
                        Text("Share original files with a nearby phone. No internet needed.")
                        BigButton("Send", onSend)
                        OutlinedButton(onReceive, Modifier.fillMaxWidth().height(56.dp)) { Text("Receive") }
                    }
                    Phase.Discovering -> Discover(state, controller)
                    Phase.Advertising -> {
                        Text(if (state.message.isEmpty()) "Visible to everyone nearby" else "Not visible yet", style = MaterialTheme.typography.titleLarge)
                        Text("Keep this screen open while the sender chooses your phone.")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        TextButton(controller::receive) { Text("Try again") }
                        CancelButton("Hide", controller)
                    }
                    Phase.Confirm -> {
                        Text("Does ${state.peerName} show this code?", style = MaterialTheme.typography.titleLarge)
                        Text(state.code, style = MaterialTheme.typography.displayLarge)
                        BigButton("Yes, codes match", controller::confirmCode)
                        CancelButton("Cancel", controller)
                    }
                    Phase.Offered -> Offered(state, controller)
                    Phase.Done -> {
                        Text(state.message, style = MaterialTheme.typography.titleLarge)
                        BigButton("Done", controller::reset)
                    }
                    else -> Progress(state, controller)
                }
                if (state.message.isNotEmpty() && state.phase != Phase.Done) Text(state.message)
            }
        }
    }
}

@Composable
private fun ColumnScope.Discover(state: UiState, controller: TransferController) {
    Text("${state.selected.size} file(s) · ${size(state.total)}", style = MaterialTheme.typography.titleMedium)
    LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 200.dp)) {
        items(state.selected) { FileRow(it.name, it.size, it.mime) }
    }
    Text("Choose a device", style = MaterialTheme.typography.titleLarge)
    if (state.peers.isEmpty()) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("On the other phone, open AirLink and tap Receive.")
    }
    state.peers.forEach { peer ->
        Card(onClick = { controller.connect(peer) }, modifier = Modifier.fillMaxWidth()) {
            Text(peer.name, Modifier.padding(20.dp), style = MaterialTheme.typography.titleMedium)
        }
    }
    TextButton(controller::discover) { Text("Search again") }
    CancelButton("Cancel", controller)
}

@Composable
private fun ColumnScope.Offered(state: UiState, controller: TransferController) {
    Text("${state.peerName} wants to send", style = MaterialTheme.typography.titleLarge)
    Text("${state.incoming.size} file(s) · ${size(state.total)}")
    LazyColumn(Modifier.weight(1f)) { items(state.incoming) { FileRow(it.name, it.size, it.mime) } }
    BigButton("Accept", controller::acceptOffer)
    OutlinedButton(controller::rejectOffer, Modifier.fillMaxWidth()) { Text("Reject") }
}

@Composable
private fun ColumnScope.Progress(state: UiState, controller: TransferController) {
    val title = when (state.phase) {
        Phase.Preparing -> "Preparing files…"
        Phase.Connecting -> "Connecting…"
        Phase.AwaitingApproval -> "Waiting for the other phone…"
        Phase.Verifying -> "Verifying…"
        else -> if (state.sending) "Sending to ${state.peerName}" else "Receiving from ${state.peerName}"
    }
    Text(title, style = MaterialTheme.typography.titleLarge)
    Text(state.currentFile, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (state.phase == Phase.Transferring && state.total > 0) {
        val fraction = state.bytes.toFloat() / state.total
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        Text("${(fraction * 100).toInt()}% · ${size(state.bytes)} of ${size(state.total)}")
        state.speed?.let { s ->
            Text("Now ${size(s.current.toLong())}/s · Average ${size(s.average.toLong())}/s")
            s.etaSeconds?.let { Text("About ${it / 60}m ${it % 60}s left") }
        }
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    CancelButton("Cancel", controller)
}

@Composable
private fun FileRow(name: String, bytes: Long?, mime: String) {
    Column(Modifier.padding(vertical = 6.dp)) {
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${bytes?.let { size(it) } ?: "Size unknown"} · $mime", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun size(bytes: Long): String = Formatter.formatFileSize(LocalContext.current, bytes)

@Composable
private fun BigButton(label: String, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().height(56.dp)) { Text(label) }
}

@Composable
private fun ColumnScope.CancelButton(label: String, controller: TransferController) {
    TextButton(controller::cancel, Modifier.align(Alignment.CenterHorizontally)) { Text(label) }
}
