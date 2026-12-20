package com.banglejs2.biometrics.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Lightweight Nordic UART Service (NUS) BLE client modeled after Gadgetbridge's
 * BangleJSConstants and BangleJSDeviceSupport GATT transaction flow.
 */
@SuppressLint("MissingPermission")
class NusBleClient(private val context: Context) {

    companion object {
        val UUID_SERVICE_NORDIC_UART: UUID =
            UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val UUID_CHARACTERISTIC_NORDIC_UART_TX: UUID =
            UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        val UUID_CHARACTERISTIC_NORDIC_UART_RX: UUID =
            UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val UUID_CCCD: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var gatt: BluetoothGatt? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private val txChunkBytes: Int = 20

    private val writeMutex = Mutex()
    private var writeCompletion: CompletableDeferred<Unit>? = null
    private var connectCompletion: CompletableDeferred<Unit>? = null
    private var descriptorCompletion: CompletableDeferred<Unit>? = null

    private val rxLineBuffer = StringBuilder()
    @Volatile
    private var binaryMode: Boolean = false
    @Volatile
    var rxBytesTotal: Long = 0L
        private set
    val incomingLines = Channel<String>(capacity = Channel.UNLIMITED)
    val incomingBytes = Channel<ByteArray>(capacity = Channel.UNLIMITED)

    fun setBinaryMode(enabled: Boolean) {
        synchronized(rxLineBuffer) {
            binaryMode = enabled
            rxLineBuffer.setLength(0)
        }
        if (enabled) {
            while (incomingBytes.tryReceive().isSuccess) {
                // drain stale chunks
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connectCompletion?.completeExceptionally(
                    IllegalStateException("GATT connection error: status=$status"),
                )
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                gatt.requestMtu(131)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectCompletion?.completeExceptionally(
                    IllegalStateException("Disconnected from watch"),
                )
                incomingLines.close()
                incomingBytes.close()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connectCompletion?.completeExceptionally(
                    IllegalStateException("Service discovery failed: status=$status"),
                )
                return
            }
            val nus = gatt.getService(UUID_SERVICE_NORDIC_UART)
            val tx = nus?.getCharacteristic(UUID_CHARACTERISTIC_NORDIC_UART_TX)
            val rx = nus?.getCharacteristic(UUID_CHARACTERISTIC_NORDIC_UART_RX)
            if (nus == null || tx == null || rx == null) {
                connectCompletion?.completeExceptionally(
                    IllegalStateException("Nordic UART service not found on device"),
                )
                return
            }
            txChar = tx
            rxChar = rx

            gatt.setCharacteristicNotification(rx, true)
            val cccd = rx.getDescriptor(UUID_CCCD)
            if (cccd == null) {
                connectCompletion?.complete(Unit)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                connectCompletion?.complete(Unit)
                descriptorCompletion?.complete(Unit)
            } else {
                val err = IllegalStateException("CCCD write failed: status=$status")
                connectCompletion?.completeExceptionally(err)
                descriptorCompletion?.completeExceptionally(err)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                writeCompletion?.complete(Unit)
            } else {
                writeCompletion?.completeExceptionally(
                    IllegalStateException("TX write failed: status=$status"),
                )
            }
        }

        @Deprecated("Required for API < 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value ?: return
                handleRxBytes(bytes)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleRxBytes(value)
        }
    }

    private fun handleRxBytes(bytes: ByteArray) {
        rxBytesTotal += bytes.size
        if (binaryMode) {
            incomingBytes.trySend(bytes.copyOf())
            return
        }
        val text = String(bytes, StandardCharsets.UTF_8)
        synchronized(rxLineBuffer) {
            rxLineBuffer.append(text)
            while (true) {
                val idx = rxLineBuffer.indexOf("\n")
                if (idx < 0) break
                val line = rxLineBuffer.substring(0, idx).trimEnd('\r')
                rxLineBuffer.delete(0, idx + 1)
                incomingLines.trySend(line)
            }
        }
    }

    suspend fun connect(address: String, timeoutMs: Long = 15_000L) {
        val adapter = bluetoothManager.adapter
            ?: throw IllegalStateException("Bluetooth adapter unavailable")
        val device: BluetoothDevice = adapter.getRemoteDevice(address)

        var lastError: Throwable? = null
        repeat(2) { attempt ->
            val ready = CompletableDeferred<Unit>()
            connectCompletion = ready
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            try {
                withTimeout(timeoutMs) { ready.await() }
                return
            } catch (e: Throwable) {
                lastError = e
                runCatching { gatt?.disconnect() }
                runCatching { gatt?.close() }
                gatt = null
                if (attempt == 0) delay(600L)
            }
        }
        val msg = lastError?.message ?: "BLE connection failed"
        if (msg.contains("status=147")) {
            throw IllegalStateException(
                "BLE connection timed out (status=147). Make sure Web IDE and Gadgetbridge are disconnected from the watch.",
            )
        }
        throw lastError ?: IllegalStateException(msg)
    }

    /**
     * Sends an Espruino JS command with leading \u0010 to suppress REPL echo.
     */
    suspend fun sendCommand(js: String) = writeMutex.withLock {
        val activeGatt = gatt ?: throw IllegalStateException("Not connected")
        val tx = txChar ?: throw IllegalStateException("TX characteristic unavailable")
        val payload = "\u0010$js\n".toByteArray(StandardCharsets.UTF_8)

        var offset = 0
        while (offset < payload.size) {
            val end = (offset + txChunkBytes).coerceAtMost(payload.size)
            val chunk = payload.copyOfRange(offset, end)
            val ack = CompletableDeferred<Unit>()
            writeCompletion = ack

            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activeGatt.writeCharacteristic(
                    tx,
                    chunk,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                tx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                tx.value = chunk
                @Suppress("DEPRECATION")
                activeGatt.writeCharacteristic(tx)
            }
            if (!started) throw IllegalStateException("Failed to initiate BLE write")
            withTimeout(5_000L) { ack.await() }
            offset = end
            if (offset < payload.size) {
                delay(20L)
            }
        }
    }

    fun close() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        txChar = null
        rxChar = null
        incomingLines.close()
        incomingBytes.close()
    }
}
