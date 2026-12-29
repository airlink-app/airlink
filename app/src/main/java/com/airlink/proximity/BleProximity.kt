package com.airlink.proximity

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.airlink.core.Closeness
import java.util.UUID

/**
 * A small Bluetooth LE beacon carrying the short device tag, used only to tell which phone is near.
 * Files never travel over it. If a phone can't do this, the normal device list still works.
 */
@SuppressLint("MissingPermission") // Callers run only after the Nearby permissions are granted; failures are caught.
class BleProximity(context: Context) {
    private val service = ParcelUuid(UUID.fromString("7d0e6a52-6c1b-4f7a-9a43-41c2a1b6e0d5"))
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val closeness = Closeness()
    private var advertising = false
    private var beacon = ""
    private var scanning = false

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            Log.w("AirLink", "Proximity beacon unavailable: $errorCode")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getServiceData(service) ?: return
            if (data.size != 4) return
            val tag = data.joinToString("") { "%02x".format(it) }
            closeness.seen(tag, result.rssi, SystemClock.elapsedRealtime())
        }
    }

    fun closest(): String? = closeness.closest(SystemClock.elapsedRealtime())

    fun anyNearby() = closeness.anyAbove(-80.0, SystemClock.elapsedRealtime())

    fun tags() = closeness.tags(-80.0, SystemClock.elapsedRealtime())

    fun movedAway(tag: String) = closeness.movedAway(tag, SystemClock.elapsedRealtime())

    fun advertise(on: Boolean, tag: String) {
        // A group guest sends its host's tag, so the beacon can change while running.
        if (on == advertising && (!on || tag == beacon)) return
        if (on && advertising) advertise(false, beacon)
        beacon = tag
        runCatching {
            val advertiser = adapter?.bluetoothLeAdvertiser ?: return
            if (on) {
                val bytes = ByteArray(4) { tag.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(false)
                    .build()
                val data = AdvertiseData.Builder().addServiceData(service, bytes).build()
                advertiser.startAdvertising(settings, data, advertiseCallback)
            } else {
                advertiser.stopAdvertising(advertiseCallback)
            }
            advertising = on
        }.onFailure { advertising = false }
    }

    fun scan(on: Boolean) {
        if (on == scanning) return
        runCatching {
            val scanner = adapter?.bluetoothLeScanner ?: return
            if (on) {
                closeness.clear()
                val filter = ScanFilter.Builder().setServiceData(service, ByteArray(0)).build()
                val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                scanner.startScan(listOf(filter), settings, scanCallback)
            } else {
                scanner.stopScan(scanCallback)
            }
            scanning = on
        }.onFailure { scanning = false }
    }

    /** Bluetooth was switched off: the system dropped everything. */
    fun reset() {
        advertising = false
        scanning = false
        closeness.clear()
    }

    val bluetoothOn get() = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
}
