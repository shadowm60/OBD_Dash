package io.obddash.tablet

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import io.obddash.tablet.bt.BleTransport
import io.obddash.tablet.bt.ClassicTransport
import io.obddash.tablet.bt.Found
import io.obddash.tablet.bt.Kind
import io.obddash.tablet.bt.Scanner
import io.obddash.tablet.bt.SimTransport
import io.obddash.tablet.bt.Transport
import io.obddash.tablet.elm.Elm327
import io.obddash.tablet.elm.ElmReply
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface LinkState {
    data object Idle : LinkState
    data class Connecting(val what: String) : LinkState
    data class Ready(val what: String, val elm: String, val detail: String) : LinkState
    data class Failed(val why: String) : LinkState
}

/**
 * The car link for the whole app (like comsm on the dash): adapter scan, connect,
 * ELM327 set-up, console. Survives screen changes; one instance in [ObdDashApp].
 */
@SuppressLint("MissingPermission")
class Link(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("link", Context.MODE_PRIVATE)
    private val btAdapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private val _state = MutableStateFlow<LinkState>(LinkState.Idle)
    val state: StateFlow<LinkState> = _state.asStateFlow()
    private val _devices = MutableStateFlow<List<Found>>(emptyList())
    val devices: StateFlow<List<Found>> = _devices.asStateFlow()
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()
    private val _console = MutableStateFlow<List<String>>(emptyList())
    val console: StateFlow<List<String>> = _console.asStateFlow()

    private var transport: Transport? = null
    var elm: Elm327? = null
        private set
    private var scanner: Scanner? = null
    private var scanJob: Job? = null
    private var openJob: Job? = null

    /** Raw log hook handed to every adapter connection (Logger). */
    var frameTap: ((Boolean, Int, ByteArray) -> Unit)? = null
        set(v) { field = v; elm?.tap = v }
    /** Every console / status line (Logger: evt_ file). */
    var onSay: ((String) -> Unit)? = null

    val bluetoothOn get() = btAdapter?.isEnabled == true
    val hasBluetooth get() = btAdapter != null

    /** Last adapter that worked: kind, address, name (or null). */
    val last: Triple<Kind, String, String>?
        get() {
            val a = prefs.getString("addr", null) ?: return null
            return Triple(Kind.valueOf(prefs.getString("kind", "BLE")!!), a, prefs.getString("name", a)!!)
        }

    fun scan(seconds: Int = 12) {
        val a = btAdapter ?: return say("no Bluetooth on this device")
        stopScan()
        _devices.value = emptyList()
        val s = Scanner(context, a) { f ->
            _devices.update { list ->
                (list.filter { it.key != f.key } + f).sortedWith(compareBy({ !it.likelyObd }, { -(it.rssi ?: -200) }))
            }
        }
        scanner = s
        try {
            s.start()
        } catch (e: SecurityException) {
            return say("scan refused: ${e.message}")
        }
        _scanning.value = true
        scanJob = scope.launch { delay(seconds * 1000L); stopScan() }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanner?.stop()
        scanner = null
        _scanning.value = false
    }

    fun connect(kind: Kind, address: String, name: String) {
        val a = btAdapter ?: return say("no Bluetooth on this device")
        val dev = a.getRemoteDevice(address)
        open(if (kind == Kind.BLE) BleTransport(context, dev) else ClassicTransport(a, dev)) {
            prefs.edit().putString("addr", address).putString("kind", kind.name).putString("name", name).apply()
        }
    }

    fun connectSimulator() = open(SimTransport()) {}

    private fun open(t: Transport, onOk: () -> Unit) {
        stopScan()
        disconnect()
        transport = t
        _state.value = LinkState.Connecting(t.title)
        say("connecting: ${t.title}")
        openJob = scope.launch {
            try {
                t.open()
                if (transport !== t) { t.close(); return@launch }    // replaced meanwhile
                val e = Elm327(t, scope)
                e.tap = frameTap
                elm = e
                val id = e.setup { say(fmt(it)) }
                if (transport !== t) { t.close(); return@launch }
                val detail = (t as? BleTransport)?.info ?: ""
                _state.value = LinkState.Ready(t.title, id, detail)
                say("ready: $id${if (detail.isNotEmpty()) " ($detail)" else ""}")
                onOk()
                watch(e)
            } catch (ex: Exception) {
                t.close()
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                if (transport === t) {
                    transport = null; elm = null
                    _state.value = LinkState.Failed(ex.message ?: ex.toString())
                }
                say("failed: ${ex.message}")
            }
        }
    }

    /** Notices a lost connection. */
    private fun watch(e: Elm327) = scope.launch {
        while (!e.closed) delay(500)
        if (elm === e) {
            elm = null; transport = null
            _state.value = LinkState.Failed("connection lost")
            say("connection lost${e.closeReason?.let { ": $it" } ?: ""}")
        }
    }

    fun disconnect() {
        openJob?.cancel()
        openJob = null
        transport?.close()
        transport = null
        elm = null
        if (_state.value !is LinkState.Failed) _state.value = LinkState.Idle
    }

    /** Console: one command, answer into the log. */
    fun send(cmd: String) {
        val e = elm ?: return say("not connected")
        if (cmd.isBlank()) return
        scope.launch {
            try {
                say(fmt(e.command(cmd, if (cmd.startsWith("AT", true)) 2500 else 5000)))
            } catch (ex: Exception) {
                say("$cmd: ${ex.message}")
            }
        }
    }

    private fun fmt(r: ElmReply) = "> ${r.command}   ${r.text.ifEmpty { "(empty)" }}   [${r.ms} ms]"

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
    fun say(text: String) {
        onSay?.invoke(text)
        _console.update { (it + "${clock.format(Date())}  $text").takeLast(300) }
    }
}
