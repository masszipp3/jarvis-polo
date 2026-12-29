package com.rishaan.jarvis.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Classic Bluetooth serial (SPP), used by the iCar Pro Bluetooth 3.0. Pair it in Android settings first (PIN 1234). */
@SuppressLint("MissingPermission")
class ClassicTransport(private val device: BluetoothDevice) : ObdTransport {

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    override fun connect() {
        val makers: List<() -> BluetoothSocket> = listOf(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            {
                // Fallback that many cheap adapters need: RFCOMM channel 1 directly.
                device.javaClass
                    .getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    .invoke(device, 1) as BluetoothSocket
            }
        )
        var last: Exception? = null
        for (make in makers) {
            var s: BluetoothSocket? = null
            try {
                s = make()
                s.connect()
                socket = s
                input = s.inputStream
                output = s.outputStream
                return
            } catch (e: Exception) {
                last = e
                try {
                    s?.close()
                } catch (ignored: Exception) {
                }
            }
        }
        throw IOException("Classic Bluetooth connection failed: ${last?.message}", last)
    }

    override fun write(data: String) {
        val out = output ?: throw IOException("Not connected")
        out.write(data.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val inp = input ?: throw IOException("Not connected")
        val sb = StringBuilder()
        val buf = ByteArray(256)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val avail = inp.available()
            if (avail > 0) {
                val n = inp.read(buf, 0, minOf(avail, buf.size))
                if (n < 0) throw IOException("Bluetooth stream closed")
                for (i in 0 until n) {
                    val ch = (buf[i].toInt() and 0xFF).toChar()
                    if (ch == '>') return sb.toString()
                    sb.append(ch)
                }
            } else {
                Thread.sleep(5)
            }
        }
        throw ObdTimeoutException(sb.toString())
    }

    override fun clearInput() {
        val inp = input ?: return
        while (inp.available() > 0) inp.read()
    }

    override fun close() {
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
        socket = null
        input = null
        output = null
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
