package com.airlink.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.airlink.files.FileStore
import com.airlink.people.Visibility
import com.airlink.service.TransferService
import com.airlink.transfer.Phase
import java.io.File
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.SystemBarStyle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.airlink.AirLinkApp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The see-through pop-up opened by the quick settings button and the Share menu. */
class PanelActivity : ComponentActivity() {
    companion object {
        const val SEND_APP = "com.airlink.SEND_APP"
        const val TAP = "com.airlink.TAP"
    }

    private val controller get() = (application as AirLinkApp).controller

    private var bluetoothOn by mutableStateOf(false)
    private var wifiOn by mutableStateOf(false)
    private var ready by mutableStateOf(false)
    private var secondsLeft by mutableStateOf(0L)
    private var deadline = 0L
    private var granted = false
    private var shared: List<Uri>? = null
    private var shareTarget: String? = null
    /** Opened by holding phones together: close again if that is abandoned. */
    private var openedByTap = false
    private var wifiWasOff = false
    private var pendingVisibility: Visibility? = null
    private var needsWifi by mutableStateOf(false)
    private var wifiAsked = false

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = required().all { checkSelfPermission(it) == 0 }
        if (granted) {
            promptRadios()
        } else {
            toast("AirLink needs the Nearby devices permission.")
            close()
        }
    }

    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshRadios()
        val wanted = pendingVisibility
        pendingVisibility = null
        if (bluetoothOn) {
            wanted?.let(::applyVisibility)
        } else {
            // Without Bluetooth AirLink can't be found, so it stays off.
            controller.setVisibility(Visibility.Off)
            toast("Bluetooth is needed to turn AirLink on.")
            close()
        }
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        extend()
        // Lets an unfinished send be read again after a restart, where Android allows it.
        uris.forEach {
            runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        if (uris.isNotEmpty()) controller.select(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(0)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        var blurred = false
        if (Build.VERSION.SDK_INT >= 31 && getSystemService(WindowManager::class.java).isCrossWindowBlurEnabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = 80 }
            blurred = true
        }
        setContent {
            PanelScreen(
                controller = controller,
                blurred = blurred,
                ready = ready,
                bluetoothOn = bluetoothOn,
                wifiOn = wifiOn,
                secondsLeft = secondsLeft,
                onBluetooth = ::promptBluetooth,
                onWifi = ::promptWifi,
                onSend = { extend(); withWifi { picker.launch(arrayOf("*/*")) } },
                onAccept = { extend(); withWifi { controller.acceptOffer() } },
                needsWifi = needsWifi,
                onReceive = { extend(); withWifi { controller.receive() } },
                onHide = ::hidePanel,
                onResume = { extend(); withWifi { controller.resumeTransfer() } },
                onClose = ::close,
                onSendUpdate = ::sendApp,
                onVisibility = ::changeVisibility,
                onResumePending = {
                    extend()
                    withWifi {
                        if (!controller.resumePending()) {
                            toast("Pick the same files again. What already arrived is kept.")
                            picker.launch(arrayOf("*/*"))
                        }
                    }
                },
                onTurbo = {
                    extend()
                    withWifi {
                        if (locationOn()) controller.toggleTurbo()
                        else startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }
                },
            )
        }
        if (savedInstanceState == null) {
            openedByTap = intent.action == TAP
            readShare(intent)
            if (intent.action == SEND_APP) sendApp()
        }
        extend()
        watch()
        permissions.launch(wanted())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extend()
        readShare(intent)
        if (intent.action == SEND_APP) sendApp()
    }

    override fun onStart() {
        super.onStart()
        AirLinkApp.panelVisible = true
        controller.resume()
    }

    override fun onStop() {
        if (!isChangingConfigurations) controller.pause()
        AirLinkApp.panelVisible = false
        super.onStop()
    }

    /** Follows the radios, hands over shared files once ready, and switches AirLink off on time. */
    private fun watch() = lifecycleScope.launch {
        while (true) {
            refreshRadios()
            needsWifi = shared != null
            val on = granted && bluetoothOn && locationOn() && (!needsWifi || wifiOn)
            if (on && !ready) {
                delay(1200) // the radios need a moment after switching on
                ready = true
            } else if (!on) {
                ready = false
            }
            val files = shared
            // Once two phones are linked, ask for Wi-Fi so files can travel fast.
            val phase = controller.state.value.phase
            if (phase == Phase.Idle) wifiAsked = false
            if ((phase == Phase.Connected || phase == Phase.Offered) && !wifiOn && !wifiAsked) {
                wifiAsked = true
                promptWifi()
            }
            // If Wi-Fi comes on after linking, reconnect quietly so the link gets fast.
            if (phase == Phase.Idle) wifiWasOff = false
            if (!wifiOn && (phase == Phase.Connecting || phase == Phase.Connected)) wifiWasOff = true
            if (wifiOn && wifiWasOff && phase == Phase.Connected) {
                wifiWasOff = false
                delay(1500)
                controller.refreshLink()
            }
            val connected = phase == Phase.Connected
            if (ready && files != null && (!controller.busy || connected)) {
                shared = null
                controller.select(files)
                shareTarget?.let(controller::prefer)
                shareTarget = null
            }
            val now = controller.state.value
            if (openedByTap && now.phase == Phase.Idle && now.pairing == null && !now.refreshing && AirLinkApp.panelVisible) close()
            if (controller.busy && controller.state.value.phase != Phase.Connected) {
                extend()
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            if (ready && controller.visibility.value != Visibility.Off && !TransferService.running) startStandby()
            secondsLeft = ((deadline - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)
            if (secondsLeft == 0L) close()
            delay(500)
        }
    }

    private fun startStandby() {
        runCatching { TransferService.start(this) }
    }

    /** The transfer carries on. The activity stays alive so access to the shared files isn't lost. */
    private fun hidePanel() {
        if (!Settings.canDrawOverlays(this)) toast("Still transferring. Open it again from the notification.")
        AirLinkApp.panelVisible = false
        runCatching { TransferService.start(this) }
        moveTaskToBack(true)
    }

    /** Sending and accepting files require Wi-Fi: Bluetooth alone is far too slow. */
    private fun withWifi(action: () -> Unit) {
        refreshRadios()
        if (wifiOn) return action()
        toast("Turn on Wi-Fi for fast transfer, then tap again. No internet needed.")
        promptWifi()
    }

    private fun changeVisibility(value: Visibility) {
        extend()
        refreshRadios()
        if (value != Visibility.Off && !bluetoothOn) {
            pendingVisibility = value
            return promptBluetooth()
        }
        applyVisibility(value)
    }

    private fun applyVisibility(value: Visibility) {
        controller.setVisibility(value)
        if (value == Visibility.Off) return
        startStandby()
        if (!Settings.canDrawOverlays(this)) {
            toast("Allow AirLink to display over other apps, so requests can pop up.")
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
            )
        }
    }

    private fun extend() {
        deadline = SystemClock.elapsedRealtime() + controller.people.onMinutes * 60_000L
    }

    private fun close() {
        controller.reset()
        finishAndRemoveTask()
    }

    private fun refreshRadios() {
        bluetoothOn = runCatching {
            getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true
        }.getOrDefault(false)
        wifiOn = applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled
    }

    private fun locationOn() =
        Build.VERSION.SDK_INT > 32 || getSystemService(LocationManager::class.java).isLocationEnabled

    // Android doesn't let apps switch radios silently, so ask with the system's one-tap prompts.
    private fun promptRadios() {
        refreshRadios()
        if (!bluetoothOn) promptBluetooth()
        if (shared != null && bluetoothOn && !wifiOn) promptWifi()
        if (!locationOn()) startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
    }

    private fun promptBluetooth() {
        if (!granted) return permissions.launch(wanted())
        enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
    }

    private fun promptWifi() {
        if (!wifiOn) startActivity(Intent(Settings.Panel.ACTION_WIFI))
    }

    private fun readShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val connected = controller.state.value.phase == Phase.Connected
        if (controller.busy && !connected) return toast("Finish the current transfer first.")
        if (!connected) controller.reset()
        // Read both EXTRA_STREAM and ClipData; distinct() removes the duplicates.
        val uris = buildList {
            if (intent.action == Intent.ACTION_SEND) {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::add)
            } else {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(::addAll)
            }
            intent.clipData?.let { clip -> repeat(clip.itemCount) { i -> clip.getItemAt(i).uri?.let(::add) } }
        }.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }.distinct()
        shareTarget = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        shared = when {
            uris.isNotEmpty() -> uris
            !text.isNullOrBlank() ->
                listOf(Uri.fromFile(File(cacheDir, "Shared text.txt").apply { writeText(text) }))
            else -> null.also { toast("Nothing to share was found.") }
        }
    }

    private fun sendApp() {
        if (controller.busy) return toast("Finish the current transfer first.")
        extend()
        lifecycleScope.launch {
            controller.reset()
            shared = listOf(FileStore(applicationContext).appPackage())
        }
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

    private fun wanted() = (required() + buildList {
        if (Build.VERSION.SDK_INT <= 32) add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }).toTypedArray()

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
