package com.banglejs2.biometrics.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

data class ScannedWatch(
    val name: String,
    val address: String,
    val rssi: Int,
)

class BangleScanner(context: Context) {

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    @SuppressLint("MissingPermission")
    fun scanWatches(): Flow<List<ScannedWatch>> = callbackFlow {
        val adapter = bluetoothManager.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            trySend(emptyList())
            close(IllegalStateException("Bluetooth is turned off or unavailable"))
            return@callbackFlow
        }

        val found = linkedMapOf<String, ScannedWatch>()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val name = result.scanRecord?.deviceName ?: device.name ?: return
                val isBangle = name.contains("Bangle", ignoreCase = true) ||
                    name.contains("Espruino", ignoreCase = true)
                val hasNus = result.scanRecord?.serviceUuids?.any {
                    it.uuid == NusBleClient.UUID_SERVICE_NORDIC_UART
                } == true

                if (!isBangle && !hasNus) return

                found[device.address] = ScannedWatch(
                    name = name,
                    address = device.address,
                    rssi = result.rssi,
                )
                trySend(found.values.sortedByDescending { it.rssi })
            }

            override fun onScanFailed(errorCode: Int) {
                close(IllegalStateException("BLE scan failed with code $errorCode"))
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(null, settings, callback)

        awaitClose {
            runCatching { scanner.stopScan(callback) }
        }
    }
}
