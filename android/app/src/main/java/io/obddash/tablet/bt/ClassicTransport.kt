package io.obddash.tablet.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Bluetooth Classic adapter (SPP / RFCOMM), the common cheap ELM327 kind. */
@SuppressLint("MissingPermission")      // checked by MainActivity before any connect
class ClassicTransport(
    private val adapter: BluetoothAdapter,
    private val device: BluetoothDevice,
) : BaseTransport() {
    override val title = "Classic ${device.name ?: device.address}"
    private var socket: BluetoothSocket? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun open() = withContext(Dispatchers.IO) {
        adapter.cancelDiscovery()           // discovery slows RFCOMM connects down a lot
        val s = try {
            device.createRfcommSocketToServiceRecord(SPP).also { it.connect() }
        } catch (e: IOException) {
            // many ELM327 clones only accept the plain channel 1 socket
            try {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                (m.invoke(device, 1) as BluetoothSocket).also { it.connect() }
            } catch (e2: Exception) {
                throw IOException("Bluetooth connect failed: ${e.message}")
            }
        }
        socket = s
        scope.launch {
            val buf = ByteArray(1024)
            try {
                val input = s.inputStream
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) rxChannel.trySend(buf.copyOf(n))
                }
            } catch (_: IOException) {
            }
            rxChannel.close(IOException("connection lost"))
        }
        Unit
    }

    override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        val s = socket ?: throw IOException("not connected")
        s.outputStream.write(data)
        s.outputStream.flush()
    }

    override fun close() {
        try { socket?.close() } catch (_: IOException) {}
        socket = null
        scope.cancel()
        rxChannel.close()
    }

    companion object {
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
