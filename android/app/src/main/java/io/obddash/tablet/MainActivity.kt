package io.obddash.tablet

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import io.obddash.tablet.ui.App

class MainActivity : ComponentActivity() {
    /** Text for the Adapter page when something is missing (permission, Bluetooth off, location off). */
    val problem = mutableStateOf<String?>(null)

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        checkReady()
    }
    /** GPS in logs: asked when the switch is turned on (Android 10 usually has it already from the BLE scan). */
    private val gpsPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        val app = application as ObdDashApp
        if (r[Manifest.permission.ACCESS_FINE_LOCATION] == true) app.gps.setEnabled(true)
        else app.link.say("GPS: location permission refused, positions are not logged")
        checkReady()
    }
    private fun askGps() = gpsPerm.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    private val btLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        checkReady()
    }

    private val pickDb = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) (application as ObdDashApp).diag.import(uri)
    }

    private val pickDbc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) (application as ObdDashApp).dash.import(uri)
    }

    private val needed: Array<String>
        get() = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)     // a dash stays on
        val link = (application as ObdDashApp).link
        val obd = (application as ObdDashApp).obd
        val dtcs = (application as ObdDashApp).dtcs
        val diag = (application as ObdDashApp).diag
        setContent { App(link, obd, dtcs, diag, { pickDb.launch(arrayOf("text/*", "application/octet-stream")) },
            (application as ObdDashApp).dash, { pickDbc.launch(arrayOf("*/*")) }, (application as ObdDashApp).logger, (application as ObdDashApp).dpf, (application as ObdDashApp).gps, ::askGps, (application as ObdDashApp).profiles, problem.value, ::fixProblem) }
        checkReady()
    }

    override fun onResume() {
        super.onResume()
        checkReady()
    }

    /** Fills [problem]; null = ready to scan and connect. */
    fun checkReady(): Boolean {
        val link = (application as ObdDashApp).link
        problem.value = when {
            !link.hasBluetooth -> "This device has no Bluetooth. Use the simulated adapter."
            needed.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } ->
                if (Build.VERSION.SDK_INT >= 31) "Allow \"Nearby devices\" to find and connect the adapter."
                else "Allow location: Android 10 needs it to scan for Bluetooth devices."
            !link.bluetoothOn -> "Bluetooth is off."
            Build.VERSION.SDK_INT < 31 && !(getSystemService(LOCATION_SERVICE) as LocationManager).isLocationEnabled ->
                "Switch location on (quick settings): Android 10 finds no BLE adapters without it."
            else -> null
        }
        return problem.value == null
    }

    /** The button next to the problem text. */
    private fun fixProblem() {
        val link = (application as ObdDashApp).link
        when {
            needed.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } -> permLauncher.launch(needed)
            link.hasBluetooth && !link.bluetoothOn -> try {
                btLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: SecurityException) {
                permLauncher.launch(needed)
            }
            else -> startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
    }
}
