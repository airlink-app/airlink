package com.airlink.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import com.airlink.R
import com.airlink.tile.AirLinkTile
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import com.airlink.AirLinkApp

class MainActivity : ComponentActivity() {
    private val controller get() = (application as AirLinkApp).controller
    private var afterPermissions: (() -> Unit)? = null

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = afterPermissions
        afterPermissions = null
        if (required().all { checkSelfPermission(it) == 0 }) action?.let(::whenRadiosOn)
        else toast("AirLink needs the Nearby devices permission to find the other phone.")
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) controller.select(uris)
    }

    private val photo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null && !controller.people.setAvatar(uri)) toast("Couldn't use that picture.")
    }

    private fun addTile() {
        if (Build.VERSION.SDK_INT < 33) {
            return toast("Pull down quick settings, tap edit, then drag AirLink to the top.")
        }
        getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(this, AirLinkTile::class.java), "AirLink",
            Icon.createWithResource(this, R.drawable.ic_airlink), mainExecutor,
        ) { result ->
            if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) toast("Already added.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.light(0, 0)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            AirLinkScreen(
                controller = controller,
                onSend = { withAccess { picker.launch(arrayOf("*/*")) } },
                onReceive = { withAccess { controller.receive() } },
                onPhoto = { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onAddTile = ::addTile,
            )
        }
        if (savedInstanceState == null) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onStart() {
        super.onStart()
        controller.resume()
    }

    override fun onStop() {
        if (!isChangingConfigurations) controller.pause()
        super.onStop()
    }

    private fun handleShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        // Read both EXTRA_STREAM and ClipData; distinct() removes the duplicates.
        val uris = buildList {
            if (intent.action == Intent.ACTION_SEND) {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::add)
            } else {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::addAll)
            }
            intent.clipData?.let { clip -> repeat(clip.itemCount) { i -> clip.getItemAt(i).uri?.let(::add) } }
        }.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }.distinct()
        withAccess { controller.select(uris) }
    }

    private fun required(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        if (Build.VERSION.SDK_INT <= 32) add(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun withAccess(action: () -> Unit) {
        val wanted = required() + buildList {
            if (Build.VERSION.SDK_INT <= 32) add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (wanted.all { checkSelfPermission(it) == 0 }) return whenRadiosOn(action)
        afterPermissions = action
        permissions.launch(wanted.toTypedArray())
    }

    /** Apps can't switch radios on, so open the matching system screen and let the person retry. */
    private fun whenRadiosOn(action: () -> Unit) {
        val missing = when {
            getSystemService(BluetoothManager::class.java).adapter?.isEnabled != true ->
                "Bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS
            !applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled ->
                "Wi-Fi" to Settings.ACTION_WIFI_SETTINGS
            Build.VERSION.SDK_INT <= 32 && !getSystemService(LocationManager::class.java).isLocationEnabled ->
                "Location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS
            else -> null
        }
        // The action still runs after the prompt so shared files stay selected.
        action()
        if (missing != null) {
            toast("Turn on ${missing.first}, then come back to AirLink.")
            startActivity(Intent(missing.second))
        }
    }

    private fun toast(text: String) = android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
}
