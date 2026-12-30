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
import ca.silljer.lbzbalance.core.ElmException
import ca.silljer.lbzbalance.core.LinkException
import ca.silljer.lbzbalance.core.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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

private const val CONNECT_TRIES = 3
private const val CONNECT_TIMEOUT_MS = 15_000L
private const val RETRY_PAUSE_MS = 700L

/** Bluetooth LE link to the vLinker: finds its serial data channel and passes text both ways. */
@SuppressLint("MissingPermission")
class BleTransport(private val context: Context, private val onEvent: (String) -> Unit) : Transport {

    @Volatile
    override var onData: ((String) -> Unit)? = null

    /** Called on a Bluetooth thread if the link drops after it was up. */
    @Volatile
    var onDisconnected: (() -> Unit)? = null

    @Volatile
    private var link: Link? = null

    /** Android often refuses a first attempt (status 133) and accepts the next, so try a few times. */
    suspend fun connect(device: BluetoothDevice) {
        for (n in 1..CONNECT_TRIES) {
            close()
            val attempt = Link()
            link = attempt
            try {
                attempt.open(device)
                onEvent("Connected on try $n")
                return
            } catch (e: ElmException) {
                close()
                onEvent("Connect try $n of $CONNECT_TRIES failed: ${e.message}")
                if (n == CONNECT_TRIES) throw e
                delay(RETRY_PAUSE_MS)
            }
        }
    }

    override suspend fun write(text: String) {
        val l = link ?: throw LinkException("Not connected")
        l.write(text.toByteArray(Charsets.ISO_8859_1))
    }

    fun close() {
        link?.close()
        link = null
    }

    /** One connection attempt. Each has its own state, so a late callback from an old attempt cannot disturb a new one. */
    private inner class Link : BluetoothGattCallback() {
        private val ready = CompletableDeferred<Unit>()

        @Volatile
        private var gatt: BluetoothGatt? = null

        @Volatile
        private var tx: BluetoothGattCharacteristic? = null

        @Volatile
        private var writeDone: CompletableDeferred<Boolean>? = null

        @Volatile
        private var up = false

        suspend fun open(device: BluetoothDevice) {
            gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
                ?: throw LinkException("Android would not start a Bluetooth connection")
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) { ready.await() }
                ?: throw LinkException("The adapter did not answer over Bluetooth. Is it plugged in, and is Car Scanner closed?")
        }

        fun close() {
            up = false
            writeDone?.complete(false)
            val g = gatt
            gatt = null
            try {
                g?.disconnect()
                g?.close()
            } catch (_: Exception) {
                // Bluetooth may have been switched off underneath us. There is nothing left to let go of.
            }
        }

        private fun fail(message: String) {
            ready.completeExceptionally(LinkException(message))
        }

        private fun nowUp() {
            up = true
            ready.complete(Unit)
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            onEvent("Bluetooth state $newState, status $status")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!g.discoverServices()) fail("Could not ask the adapter for its Bluetooth services")
            } else {
                val wasUp = up
                fail("Bluetooth connection failed (status $status)")
                close()
                if (wasUp) onDisconnected?.invoke()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return fail("Could not read the adapter's Bluetooth services (status $status)")
            val (rx, w) = pickChannels(g) ?: return fail("Could not find the adapter's data channel")
            onEvent("Data channel: service ${rx.service.uuid}, listening on ${rx.uuid}, writing to ${w.uuid} (properties ${w.properties})")
            tx = w
            if (!g.setCharacteristicNotification(rx, true)) return fail("Could not listen to the adapter's data channel")
            val cccd = rx.getDescriptor(CCCD) ?: return nowUp()
            val value = if ((rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            val started = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            else legacyWriteDescriptor(g, cccd, value)
            if (!started) fail("Could not turn on adapter notifications")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) nowUp() else fail("The adapter refused notifications (status $status)")
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeDone?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // Android 13 and newer call this one.
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            deliver(value)
        }

        // Android 12 and older call this one.
        @Deprecated("Deprecated in Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) characteristic.value?.let { deliver(it) }
        }

        private fun deliver(bytes: ByteArray) {
            if (up) onData?.invoke(String(bytes, Charsets.ISO_8859_1))
        }

        suspend fun write(bytes: ByteArray) {
            val g = gatt
            val c = tx
            if (!up || g == null || c == null) throw LinkException("Not connected")
            val type = if ((c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            var i = 0
            while (i < bytes.size) {
                val chunk = bytes.copyOfRange(i, minOf(bytes.size, i + 20))
                val done = CompletableDeferred<Boolean>()
                writeDone = done
                val started = if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(c, chunk, type) == BluetoothStatusCodes.SUCCESS
                else legacyWriteCharacteristic(g, c, chunk, type)
                if (!started) throw LinkException("Android would not send to the adapter")
                when (withTimeoutOrNull(3000) { done.await() }) {
                    null -> throw LinkException("Sending to the adapter timed out")
                    false -> throw LinkException("Sending to the adapter failed")
                    true -> i += chunk.size
                }
            }
        }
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

/** Looks for nearby Bluetooth LE devices. */
@SuppressLint("MissingPermission")
class AdapterScanner(private val context: Context) {
    class Found(val name: String, val device: BluetoothDevice)

    /** Everything with a name heard within [timeoutMs], or sooner if [enough] says a device will do. */
    suspend fun scan(timeoutMs: Long, enough: (Found) -> Boolean = { false }): List<Found> {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = mgr.adapter ?: throw LinkException("This device has no Bluetooth")
        if (!adapter.isEnabled) throw LinkException("Bluetooth is off. Turn it on and try again.")
        val scanner = adapter.bluetoothLeScanner ?: throw LinkException("This device does not offer Bluetooth LE to apps")

        val found = LinkedHashMap<String, Found>()
        val done = CompletableDeferred<Unit>()
        val cb = object : ScanCallback() { // called on the main thread
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name ?: return
                val f = Found(name, result.device)
                if (found.put(result.device.address, f) == null && enough(f)) done.complete(Unit)
            }

            override fun onScanFailed(errorCode: Int) {
                done.completeExceptionally(LinkException("Bluetooth scan failed (code $errorCode)"))
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        try {
            withTimeoutOrNull(timeoutMs) { done.await() }
        } finally {
            try {
                scanner.stopScan(cb)
            } catch (_: Exception) {
                // Bluetooth was switched off during the scan, which stops it anyway.
            }
        }
        return found.values.toList()
    }
}
