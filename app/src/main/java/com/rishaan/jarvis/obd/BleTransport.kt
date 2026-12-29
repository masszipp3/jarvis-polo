package com.rishaan.jarvis.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Bluetooth LE link, used by the iCar Pro 2S (BLE 5.2) and other BLE ELM327 adapters.
 * No pairing needed: the app finds the adapter by scanning.
 *
 * BLE adapters expose a "serial" service with one characteristic to write commands to
 * and one that notifies replies. Vendors use different UUIDs, so we look for known ones
 * first and otherwise take any service that has both a writable and a notifying characteristic.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleTransport(private val context: Context, private val device: BluetoothDevice) : ObdTransport {

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    private val ready = CountDownLatch(1)
    private val writeDone = Semaphore(0)
    private val lock = ReentrantLock()
    private val dataArrived = lock.newCondition()
    private val buffer = StringBuilder()

    @Volatile
    private var failure: String? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                fail("Bluetooth LE disconnected (status $status)")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail("Could not read the adapter's services (status $status)")
                return
            }
            if (!pickCharacteristics(g)) {
                fail("This device doesn't look like an OBD adapter (no serial service found)")
                return
            }
            enableNotifications(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            ready.countDown()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeDone.release()
        }

        // Android 12 and older
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            characteristic.value?.let { onData(it) }
        }

        // Android 13 and newer
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onData(value)
        }
    }

    private fun fail(msg: String) {
        failure = msg
        ready.countDown()
        lock.withLock { dataArrived.signalAll() }
    }

    private fun onData(bytes: ByteArray) {
        lock.withLock {
            buffer.append(String(bytes, Charsets.US_ASCII))
            dataArrived.signalAll()
        }
    }

    private fun pickCharacteristics(g: BluetoothGatt): Boolean {
        val skip = listOf("00001800", "00001801", "0000180a", "0000180f")
        val services = g.services
            .filter { s -> skip.none { s.uuid.toString().lowercase().startsWith(it) } }
            .sortedBy { s ->
                val id = s.uuid.toString().lowercase()
                val i = PREFERRED_SERVICES.indexOfFirst { id.startsWith(it) }
                if (i < 0) 99 else i
            }
        for (s in services) {
            var n: BluetoothGattCharacteristic? = null
            var w: BluetoothGattCharacteristic? = null
            for (c in s.characteristics) {
                val p = c.properties
                if (n == null && (p and (PROP_NOTIFY or PROP_INDICATE)) != 0) n = c
                if (w == null && (p and (PROP_WRITE or PROP_WRITE_NR)) != 0) w = c
            }
            if (n != null && w != null) {
                notifyChar = n
                writeChar = w
                return true
            }
        }
        return false
    }

    private fun enableNotifications(g: BluetoothGatt) {
        val c = notifyChar ?: return
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD_UUID)
        if (d == null) {
            ready.countDown()
            return
        }
        val value = if ((c.properties and PROP_NOTIFY) != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        else
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, value)
        } else {
            d.value = value
            g.writeDescriptor(d)
        }
    }

    override fun connect() {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("Bluetooth LE is not available")
        if (!ready.await(15, TimeUnit.SECONDS)) {
            close()
            throw IOException("Bluetooth LE connection timed out")
        }
        failure?.let {
            close()
            throw IOException(it)
        }
    }

    override fun write(data: String) {
        val g = gatt ?: throw IOException("Not connected")
        val c = writeChar ?: throw IOException("Not connected")
        failure?.let { throw IOException(it) }
        val bytes = data.toByteArray(Charsets.US_ASCII)
        val type = if ((c.properties and PROP_WRITE_NR) != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        var i = 0
        while (i < bytes.size) {
            val chunk = bytes.copyOfRange(i, minOf(i + 20, bytes.size))
            writeDone.drainPermits()
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, chunk, type) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = type
                c.value = chunk
                g.writeCharacteristic(c)
            }
            if (!ok) throw IOException("Bluetooth LE write failed")
            writeDone.tryAcquire(1, TimeUnit.SECONDS)
            i += 20
        }
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        lock.lock()
        try {
            while (true) {
                val idx = buffer.indexOf(">")
                if (idx >= 0) {
                    val out = buffer.substring(0, idx)
                    buffer.delete(0, idx + 1)
                    return out
                }
                val err = failure
                if (err != null) throw IOException(err)
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) {
                    val partial = buffer.toString()
                    buffer.setLength(0)
                    throw ObdTimeoutException(partial)
                }
                dataArrived.await(left, TimeUnit.MILLISECONDS)
            }
        } finally {
            lock.unlock()
        }
    }

    override fun clearInput() {
        lock.withLock { buffer.setLength(0) }
    }

    override fun close() {
        if (failure == null) fail("Disconnected")
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (ignored: Exception) {
        }
        gatt = null
    }

    companion object {
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val PREFERRED_SERVICES = listOf("0000fff0", "0000ffe0", "000018f0", "e7810a71")
        private const val PROP_NOTIFY = BluetoothGattCharacteristic.PROPERTY_NOTIFY
        private const val PROP_INDICATE = BluetoothGattCharacteristic.PROPERTY_INDICATE
        private const val PROP_WRITE = BluetoothGattCharacteristic.PROPERTY_WRITE
        private const val PROP_WRITE_NR = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
    }
}
