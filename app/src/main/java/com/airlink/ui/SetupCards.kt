package com.airlink.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.animateContentSize

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.airlink.core.Diag
import com.airlink.people.Visibility
import com.airlink.transfer.TransferController
import kotlinx.coroutines.delay

private class Check(val name: String, val ok: Boolean, val fix: () -> Unit)

private fun granted(context: Context, vararg permissions: String) =
    permissions.all { context.checkSelfPermission(it) == 0 }

private fun nearbyPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) {
        add(Manifest.permission.BLUETOOTH_ADVERTISE)
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.BLUETOOTH_SCAN)
    }
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    if (Build.VERSION.SDK_INT <= 32) {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
}.toTypedArray()

private fun open(context: Context, intent: Intent) {
    runCatching { context.startActivity(intent) }
        .onFailure { Toast.makeText(context, "Open this in your phone's Settings.", Toast.LENGTH_LONG).show() }
}

private fun checks(context: Context, controller: TransferController): List<Check> {
    val app = context.applicationContext
    val appPage = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}"))
    return buildList {
        add(
            Check(
                "Permissions", granted(context, *nearbyPermissions()) &&
                    (Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.POST_NOTIFICATIONS)),
            ) { open(context, appPage) },
        )
        add(
            Check(
                "Bluetooth",
                runCatching { app.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true }
                    .getOrDefault(false),
            ) { open(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
        )
        add(
            Check("Wi-Fi", app.getSystemService(WifiManager::class.java).isWifiEnabled) {
                open(context, Intent(Settings.Panel.ACTION_WIFI))
            },
        )
        if (Build.VERSION.SDK_INT <= 32) {
            add(
                Check("Location", app.getSystemService(LocationManager::class.java).isLocationEnabled) {
                    open(context, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                },
            )
        }
        add(
            Check("Pop up over other apps", Settings.canDrawOverlays(context)) {
                open(
                    context,
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${app.packageName}")),
                )
            },
        )
        add(
            Check(
                "Allowed to run in background",
                app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName),
            ) { open(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
        )
        add(
            Check("Discovery turned on", controller.visibility.value != Visibility.Off) {
                controller.setVisibility(Visibility.Everyone)
            },
        )
    }
}

/** What has to be on for linking to work, each with a way to fix it. */
@Composable
internal fun SetupCheck(controller: TransferController) {
    val context = LocalContext.current
    var list by remember { mutableStateOf(checks(context, controller)) }
    // Re-read while the screen is up, so a fix made in system settings shows on return.
    LaunchedEffect(Unit) {
        while (true) {
            list = checks(context, controller)
            delay(1000)
        }
    }
    val missing = list.count { !it.ok }
    Card(Modifier.animateContentSize()) {
        Label("Setup check", 16.sp, FontWeight.SemiBold)
        Sub(if (missing == 0) "Everything is ready." else "Tap an item marked Fix.")
        list.forEach { check ->
            Pill(check.name, if (check.ok) "OK" else "Fix", if (check.ok) Green else Orange, if (check.ok) null else check.fix)
        }
        Sub("Some phones also need AirLink allowed to auto-start, in the phone's app settings.")
    }
}

/** Shares the log as text, through whichever app the person picks. */
@Composable
internal fun ProblemReport(controller: TransferController, versionName: String) {
    val context = LocalContext.current
    Card {
        Label("Problem report", 16.sp, FontWeight.SemiBold)
        Sub("Something failed? Send this from both phones. It has no file names or people's names.")
        Pill("Send report", "›", onClick = {
            val state = checks(context, controller).joinToString(", ") { "${it.name}=${if (it.ok) "ok" else "NO"}" }
            val header = "AirLink $versionName\n${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n" +
                "$state\n\n"
            // Kept well under the size Android allows one app to hand another.
            val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "AirLink report")
                .putExtra(Intent.EXTRA_TEXT, header + Diag.read().takeLast(80_000))
            open(context, Intent.createChooser(share, "Send report"))
        })
        Pill("Clear the log", "›", onClick = {
            Diag.clear()
            Toast.makeText(context, "Cleared. Now repeat what failed.", Toast.LENGTH_SHORT).show()
        })
    }
}
