package io.obddash.tablet.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

enum class Kind { CLASSIC, BLE }

/** One adapter candidate. The same device can appear once per kind. */
data class Found(val address: String, val name: String, val kind: Kind, val rssi: Int?, val bonded: Boolean) {
    val key get() = "$kind/$address"
    /** Likely an OBD adapter by its name (shown first). */
    val likelyObd get() = OBD_NAMES.any { name.contains(it, ignoreCase = true) }

    companion object {
        val OBD_NAMES = listOf("OBD", "ELM", "Vlink", "V-LINK", "Vgate", "iCar", "VEEPEAK", "OBDLink", "KONNWEI", "Carista")
    }
}

/** Bonded devices + Classic discovery + BLE scan, results through [onFound]. */
@SuppressLint("MissingPermission")
class Scanner(private val context: Context, private val adapter: BluetoothAdapter, private val onFound: (Found) -> Unit) {
    private var receiver: BroadcastReceiver? = null

    private val bleCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) {
            val name = r.scanRecord?.deviceName ?: r.device.name ?: return
            onFound(Found(r.device.address, name, Kind.BLE, r.rssi, r.device.bondState == BluetoothDevice.BOND_BONDED))
        }
    }

    fun start() {
        for (d in adapter.bondedDevices.orEmpty()) {
            val kind = if (d.type == BluetoothDevice.DEVICE_TYPE_LE) Kind.BLE else Kind.CLASSIC
            onFound(Found(d.address, d.name ?: d.address, kind, null, true))
        }
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action != BluetoothDevice.ACTION_FOUND) return
                val d: BluetoothDevice = (if (Build.VERSION.SDK_INT >= 33)
                    i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)) ?: return
                if (d.type == BluetoothDevice.DEVICE_TYPE_LE) return       // the BLE scan reports those
                val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                onFound(Found(d.address, d.name ?: d.address, Kind.CLASSIC,
                    rssi.takeIf { it != Short.MIN_VALUE.toInt() }, d.bondState == BluetoothDevice.BOND_BONDED))
            }
        }
        receiver = rcv
        context.registerReceiver(rcv, IntentFilter(BluetoothDevice.ACTION_FOUND))
        adapter.startDiscovery()
        adapter.bluetoothLeScanner?.startScan(null,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), bleCb)
    }

    fun stop() {
        try { adapter.bluetoothLeScanner?.stopScan(bleCb) } catch (_: Exception) {}
        adapter.cancelDiscovery()
        receiver?.let { try { context.unregisterReceiver(it) } catch (_: Exception) {} }
        receiver = null
    }
}
