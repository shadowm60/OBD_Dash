package io.obddash.tablet.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.UUID

/**
 * BLE "serial port" of an ELM327 adapter. Same choice as the dash's ble_svc.c:
 * Vgate (iCar Pro 2S, IOS-Vlink) bef8d6c9 > 18F0 (write 2AF1 / notify 2AF0) > FFE0 / FFE1.
 * Characteristics are looked up by UUID, never by handle. Vendor service FF12 is left alone.
 */
@SuppressLint("MissingPermission")      // checked by MainActivity before any connect
@Suppress("DEPRECATION")                // the pre-Android-13 GATT calls also work on 13+
class BleTransport(
    private val context: Context,
    private val device: BluetoothDevice,
) : BaseTransport() {
    override val title = "BLE ${device.name ?: device.address}"

    private var gatt: BluetoothGatt? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private var step: CompletableDeferred<Unit>? = null
    private var writeDone: CompletableDeferred<Boolean>? = null
    private val writeLock = Mutex()
    /** Negotiated MTU and chosen layout, for the console. */
    var info = ""
        private set

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                step?.complete(Unit)
            } else {
                val e = IOException((if (step?.isActive == true) "BLE connect failed" else "BLE connection lost") + " (${gattStatus(status)})")
                step?.completeExceptionally(e)
                writeDone?.complete(false)
                rxChannel.close(e)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) step?.complete(Unit)
            else step?.completeExceptionally(IOException("service discovery failed ($status)"))
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            step?.complete(Unit)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) step?.complete(Unit)
            else step?.completeExceptionally(IOException("notify enable failed ($status)"))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeDone?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { rxChannel.trySend(it.copyOf()) }
        }
    }

    private suspend fun await(what: String, ms: Long = 8000, start: () -> Boolean) {
        val d = CompletableDeferred<Unit>()
        step = d
        if (!start()) throw IOException("$what: request refused")
        try {
            withTimeout(ms) { d.await() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw IOException("$what: timeout")
        } finally {
            step = null
        }
    }

    override suspend fun open() {
        var g: BluetoothGatt? = null
        await("BLE connect") {
            g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            gatt = g
            g != null
        }
        val gg = g!!
        gg.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        await("service discovery") { gg.discoverServices() }
        val (rxC, txC, layout) = pick(gg) ?: throw IOException("no ELM327 serial characteristic found")
        txChar = txC
        await("MTU", 3000) { gg.requestMtu(247) }
        gg.setCharacteristicNotification(rxC, true)
        val cccd = rxC.getDescriptor(CCCD) ?: throw IOException("notify characteristic has no CCCD")
        cccd.value = if (rxC.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        await("notify enable") { gg.writeDescriptor(cccd) }
        info = "$layout, MTU $mtu"
    }

    private fun pick(g: BluetoothGatt): Triple<BluetoothGattCharacteristic, BluetoothGattCharacteristic, String>? {
        for (s in g.services) {
            s.getCharacteristic(VGATE)?.let { return Triple(it, it, "Vgate bef8d6c9") }
        }
        g.getService(uuid16(0x18F0))?.let { s ->
            val n = s.getCharacteristic(uuid16(0x2AF0))
            val w = s.getCharacteristic(uuid16(0x2AF1))
            if (n != null && w != null) return Triple(n, w, "18F0 (2AF1 / 2AF0)")
        }
        for (s in g.services) {
            s.getCharacteristic(uuid16(0xFFE1))?.let { return Triple(it, it, "FFE1") }
        }
        return null
    }

    override suspend fun write(data: ByteArray) = writeLock.withLock {
        val g = gatt ?: throw IOException("not connected")
        val c = txChar ?: throw IOException("not connected")
        val noResp = c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        c.writeType = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        var i = 0
        val chunk = (mtu - 3).coerceAtLeast(20)
        while (i < data.size) {
            val part = data.copyOfRange(i, minOf(data.size, i + chunk))
            val d = CompletableDeferred<Boolean>()
            writeDone = d
            c.value = part
            if (!g.writeCharacteristic(c)) throw IOException("BLE write refused")
            // only a timeout is a failed write: a cancellation (OBD Stop) must go through, or the
            // caller's loop sees "write failed", retries at once and spins on the main thread
            val ok = try { withTimeout(2000) { d.await() } } catch (e: kotlinx.coroutines.TimeoutCancellationException) { false }
            if (!ok) throw IOException("BLE write failed")
            i += part.size
        }
    }

    override fun close() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        rxChannel.close()
    }

    companion object {
        val VGATE: UUID = UUID.fromString("bef8d6c9-9c21-4c9e-b632-bd58c1009f9f")
        val CCCD: UUID = uuid16(0x2902)
        fun uuid16(v: Int): UUID = UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", v))
    }
}

/** Common GATT disconnect / connect status codes (Android's hci / gatt values). */
fun gattStatus(s: Int): String = "status $s" + when (s) {
    0 -> ": closed normally"
    8 -> ": supervision timeout (out of range / adapter lost power)"
    19 -> ": closed by the adapter"
    22 -> ": closed by the tablet"
    34 -> ": link layer response timeout"
    62 -> ": connection could not be established"
    133 -> ": GATT error (often a stale connection: retry, or toggle Bluetooth)"
    else -> ""
}
