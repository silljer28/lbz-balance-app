package ca.silljer.lbzbalance

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import ca.silljer.lbzbalance.core.ElmException
import ca.silljer.lbzbalance.core.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Serial style services used by ELM327 Bluetooth LE adapters, vLinker's first. */
private val KNOWN_SERVICES = listOf(
    "e7810a71-73ae-499d-8c15-faa9aef0c3f2",
    "0000fff0-0000-1000-8000-00805f9b34fb",
    "0000ffe0-0000-1000-8000-00805f9b34fb",
    "000018f0-0000-1000-8000-00805f9b34fb",
    "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
).map { UUID.fromString(it) }

private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** Bluetooth LE link to the vLinker: finds its serial data channel and passes text both ways. */
@SuppressLint("MissingPermission")
class BleTransport(private val context: Context) : Transport {

    override var onData: ((String) -> Unit)? = null

    /** Called on a Bluetooth thread if the link drops after it was up. */
    var onDisconnected: (() -> Unit)? = null

    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var ready: CompletableDeferred<Unit>? = null
    private var writeDone: CompletableDeferred<Boolean>? = null

    @Volatile
    private var up = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val wasUp = up
                up = false
                ready?.completeExceptionally(ElmException("Bluetooth connection failed (status $status). Tap Connect to try again."))
                writeDone?.complete(false)
                try {
                    g.close()
                } catch (_: Exception) {
                }
                if (gatt === g) gatt = null
                if (wasUp) onDisconnected?.invoke()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val pair = pickChannels(g)
            if (pair == null) {
                ready?.completeExceptionally(ElmException("Could not find the adapter's data channel"))
                return
            }
            val (rx, w) = pair
            tx = w
            g.setCharacteristicNotification(rx, true)
            val cccd = rx.getDescriptor(CCCD)
            if (cccd == null) {
                up = true
                ready?.complete(Unit)
                return
            }
            val value = if ((rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            val started = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            else legacyWriteDescriptor(g, cccd, value)
            if (!started) ready?.completeExceptionally(ElmException("Could not turn on adapter notifications"))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            up = true
            ready?.complete(Unit)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeDone?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // Android 13 and newer call this one.
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            deliver(value)
        }

        // Android 12 and older (the head unit) call this one.
        @Deprecated("Deprecated in Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) characteristic.value?.let { deliver(it) }
        }
    }

    private fun deliver(bytes: ByteArray) {
        onData?.invoke(String(bytes, Charsets.ISO_8859_1))
    }

    private fun pickChannels(g: BluetoothGatt): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        val known = KNOWN_SERVICES.mapNotNull { g.getService(it) }
        val others = g.services.filter { s -> KNOWN_SERVICES.none { it == s.uuid } }
        for (s in known + others) {
            val n = s.characteristics.firstOrNull {
                (it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
            }
            val w = s.characteristics.firstOrNull {
                (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
            }
            if (n != null && w != null) return Pair(n, w)
        }
        return null
    }

    suspend fun connect(address: String) {
        close()
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = mgr.adapter ?: throw ElmException("This device has no Bluetooth")
        if (!adapter.isEnabled) throw ElmException("Bluetooth is off. Turn it on and tap Connect.")
        val device = adapter.getRemoteDevice(address)
        val r = CompletableDeferred<Unit>()
        ready = r
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        val ok = try {
            withTimeoutOrNull(15_000) { r.await(); true } ?: false
        } catch (e: ElmException) {
            close()
            throw e
        }
        if (!ok) {
            close()
            throw ElmException("The adapter did not answer over Bluetooth. Is it plugged in, and is Car Scanner closed?")
        }
    }

    override suspend fun write(text: String) {
        val g = gatt ?: throw ElmException("Not connected")
        val c = tx ?: throw ElmException("Not connected")
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        val type = if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        var i = 0
        while (i < bytes.size) {
            val chunk = bytes.copyOfRange(i, minOf(bytes.size, i + 20))
            val done = CompletableDeferred<Boolean>()
            writeDone = done
            val started = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, chunk, type) == BluetoothStatusCodes.SUCCESS
            else legacyWriteCharacteristic(g, c, chunk, type)
            if (!started) throw ElmException("Bluetooth write failed")
            if (withTimeoutOrNull(3000) { done.await() } != true) throw ElmException("Bluetooth write timed out")
            i += 20
        }
    }

    fun close() {
        up = false
        val g = gatt
        gatt = null
        tx = null
        try {
            g?.disconnect()
        } catch (_: Exception) {
        }
        try {
            g?.close()
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyWriteDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean {
        d.value = value
        return g.writeDescriptor(d)
    }

    @Suppress("DEPRECATION")
    private fun legacyWriteCharacteristic(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, type: Int): Boolean {
        c.writeType = type
        c.value = value
        return g.writeCharacteristic(c)
    }
}

/** Looks for nearby Bluetooth LE devices for a few seconds, for the one time pick of the adapter. */
@SuppressLint("MissingPermission")
class AdapterScanner(private val context: Context) {
    data class Found(val name: String, val address: String)

    fun scan(seconds: Int, onFound: (Found) -> Unit, onDone: (String?) -> Unit) {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = mgr.adapter
        if (adapter == null || !adapter.isEnabled) {
            onDone("Bluetooth is off. Turn it on and try again.")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            onDone("Bluetooth scanning is not available")
            return
        }
        var finished = false
        val seen = HashSet<String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName
                    ?: (try {
                        result.device.name
                    } catch (e: SecurityException) {
                        null
                    })
                    ?: return
                if (seen.add(result.device.address)) onFound(Found(name, result.device.address))
            }

            override fun onScanFailed(errorCode: Int) {
                if (!finished) {
                    finished = true
                    onDone("Bluetooth scan failed (code $errorCode)")
                }
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                scanner.stopScan(cb)
            } catch (_: Exception) {
            }
            if (!finished) {
                finished = true
                onDone(null)
            }
        }, seconds * 1000L)
    }
}
