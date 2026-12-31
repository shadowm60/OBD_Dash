package io.obddash.tablet.elm

import io.obddash.tablet.bt.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import java.io.IOException

/** One adapter answer: the text lines before the '>' prompt, and how long it took. */
data class ElmReply(val command: String, val lines: List<String>, val ms: Long) {
    val text get() = lines.joinToString(" | ")
    val ok get() = lines.isNotEmpty() && lines.none { it == "?" || it.startsWith("UNABLE") || it.contains("ERROR") }
}

/**
 * ELM327 command layer over any [Transport]: one command at a time, the answer is
 * everything up to the '>' prompt (same rule as the dash's obd_elm.c).
 */
class Elm327(private val transport: Transport, scope: CoroutineScope) {
    private val prompts = Channel<String>(Channel.UNLIMITED)
    private val splitter = PromptSplitter { prompts.trySend(it) }
    private val lock = Mutex()
    @Volatile var closed = false
        private set
    /** Why the link closed, if the transport said (e.g. BLE status). */
    @Volatile var closeReason: String? = null
        private set
    /** Protocol set with ATSP (null = not chosen yet). */
    @Volatile var protocol: Protocol? = null
        private set
    /** True when an ECU answered 01 00 on [protocol] (false: chosen as fallback, nothing answered). */
    @Volatile var protocolFound = false

    // protocol search: other callers wait until it is over (the search changes ATSP)
    @Volatile private var searchOwner: Job? = null
    private val searchIdle = kotlinx.coroutines.flow.MutableStateFlow(true)

    /** Runs [block] as the protocol search: requests from other coroutines wait for it. */
    suspend fun <T> searching(block: suspend () -> T): T {
        waitSearch()
        searchOwner = currentCoroutineContext()[Job]; searchIdle.value = false
        try { return block() } finally { searchOwner = null; searchIdle.value = true }
    }

    private suspend fun waitSearch() {
        val o = searchOwner ?: return
        if (o !== currentCoroutineContext()[Job]) searchIdle.first { it }
    }

    init {
        scope.launch {
            try {
                for (chunk in transport.rx) {
                    val t = String(chunk, Charsets.ISO_8859_1)
                    monitorSink?.let { sink -> feedLines(t, sink) }
                    splitter.feed(t)
                }
            } catch (ex: Exception) {
                closeReason = ex.message
            }
            closed = true
            prompts.close()
        }
    }

    // ------------------------------------------------------------ monitor (ATMA)
    @Volatile private var monitorSink: ((String) -> Unit)? = null
    @Volatile private var monitorJob: Job? = null
    private val lineBuf = StringBuilder()
    val monitoring get() = monitorJob?.isActive == true

    private fun feedLines(t: String, sink: (String) -> Unit) {
        for (ch in t) when (ch) {
            '\r', '\n', '>' -> { if (lineBuf.isNotEmpty()) sink(lineBuf.toString()); lineBuf.setLength(0) }
            else -> if (ch.code in 0x20..0x7E) lineBuf.append(ch)
        }
    }

    /**
     * Raw CAN frames of the IDs matching [filter] / [mask] (ATCF / ATCM, 11-bit), like the
     * dash's obd_elm monitor: CAF0 (no ISO-TP), CSM0 (the adapter ACKs, so a sender that
     * nobody else ACKs keeps going), ATMA; a prompt = the adapter stopped (BUFFER FULL) and
     * it is started again. Runs until the calling coroutine is cancelled, or any other
     * request / command needs the adapter (it stops the monitor first).
     */
    suspend fun monitor(filter: Int, mask: Int, onFrame: (Int, ByteArray) -> Unit, onEvent: (String) -> Unit) {
        waitSearch()
        protocol?.let { if (!it.can11) throw IOException("the CAN monitor needs a car with 11-bit CAN (now: ${it.name})") }
        lock.withLock {
            monitorJob = currentCoroutineContext()[Job]
            curTx = -1; curRx = -1
            for (c in listOf("ATCAF0", "ATCSM0", "ATCF%03X".format(filter and 0x7FF), "ATCM%03X".format(mask and 0x7FF))) {
                val r = raw(c, 2500)
                if (!r.ok && c != "ATCSM0") throw IOException("$c refused: ${r.text}")
            }
            lineBuf.setLength(0)
            monitorSink = { l -> parseMonitorLine(l)?.let { (id, d) -> tap?.invoke(false, id, d); onFrame(id, d) } ?: onEvent(l) }
            try {
                while (true) {
                    while (prompts.tryReceive().isSuccess) { }
                    transport.write("ATMA\r".toByteArray())
                    prompts.receive()                    // only comes when the adapter stops by itself
                    onEvent("restart")
                }
            } finally {
                monitorSink = null
                withContext(NonCancellable) {
                    try {
                        while (prompts.tryReceive().isSuccess) { }
                        transport.write("\r".toByteArray())          // any character stops ATMA
                        withTimeoutOrNull(1500) { prompts.receive() }
                        raw("ATCAF1", 2500); raw("ATCSM1", 2500); raw("ATCRA", 2500)   // CRA also resets CF / CM
                        curTx = -1; curRx = 0
                    } catch (_: Exception) {
                    }
                }
                monitorJob = null
            }
        }
    }

    private suspend fun stopMonitor() {
        val j = monitorJob ?: return
        if (j !== currentCoroutineContext()[Job]) j.cancelAndJoin()
    }

    /** Sends one command (no CR needed) and waits for the prompt. */
    suspend fun command(cmd: String, timeoutMs: Long = 2500): ElmReply = waitSearch().let { stopMonitor() }.let { lock.withLock {
        if (cmd.trim().startsWith("AT", true)) { curTx = -1; curRx = -1 }   // console may change them
        val c = cmd.trim().uppercase().replace(" ", "")
        if (c.length == 5 && c.startsWith("ATSP")) Protocols[c[4]]?.let { protocol = it; protocolFound = false }
        raw(cmd, timeoutMs)
    } }

    /** Raw log hook: (sent, CAN ID, bytes as on the bus incl. PCI), like the dash's can_if_inject_monitor. */
    @Volatile var tap: ((Boolean, Int, ByteArray) -> Unit)? = null

    private fun tapAnswer(lines: List<String>) {
        val t = tap ?: return
        if (protocol?.can11 == false) return
        for (l0 in lines) {
            val l = l0.replace(" ", "")
            if (l.length < 5 || l.length % 2 == 0 || !l.all { it.uppercaseChar() in "0123456789ABCDEF" }) continue
            t(false, l.substring(0, 3).toInt(16), ByteArray((l.length - 3) / 2) { l.substring(3 + 2 * it, 5 + 2 * it).toInt(16).toByte() })
        }
    }

    // CAN IDs the adapter uses now (-1 = unknown, rx 0 = automatic: any 7E8..7EF)
    private var curTx = -1
    private var curRx = -1

    /**
     * A request to [tx] with the answers taken from [rx] (0 = automatic, functional
     * requests): ATSH / ATCRA only when they change, like the dash's obd_elm.c.
     * Holds the adapter for the whole exchange, so OBD polling and Diag can share it.
     */
    suspend fun request(tx: Int, rx: Int, hex: String, timeoutMs: Long = 2500): ElmReply = waitSearch().let { stopMonitor() }.let { lock.withLock {
        val p = protocol
        if (p != null && !p.can11) {
            // K-line / J1850 / 29-bit CAN: only the adapter's default functional header (OBD services)
            if (tx != 0x7DF) throw IOException("ECU requests need a car with 11-bit CAN (now: ${p.name})")
            return@withLock raw(hex, timeoutMs)
        }
        if (tx != curTx) {
            val r = raw("ATSH%03X".format(tx), 2500)
            if (!r.ok) { curTx = -1; throw IOException("ATSH refused: ${r.text}") }
            curTx = tx
        }
        if (rx != curRx) {
            val r = raw(if (rx == 0) "ATCRA" else "ATCRA%03X".format(rx), 2500)
            if (!r.ok) { curRx = -1; throw IOException("ATCRA refused: ${r.text}") }
            curRx = rx
        }
        tap?.let { t ->
            val h = hex.replace(" ", "").let { if (it.length % 2 == 1) it.dropLast(1) else it }     // drop a response count digit
            if (h.isNotEmpty() && h.length <= 14) t(true, tx, byteArrayOf((h.length / 2).toByte()) +
                ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() })
        }
        raw(hex, timeoutMs).also { tapAnswer(it.lines) }
    } }

    private suspend fun raw(cmd: String, timeoutMs: Long): ElmReply {
        if (closed) throw IOException("adapter not connected")
        while (prompts.tryReceive().isSuccess) { /* drop answers nobody waited for */ }
        val t0 = System.currentTimeMillis()
        transport.write((cmd.trim() + "\r").toByteArray(Charsets.US_ASCII))
        val raw = try {
            withTimeout(timeoutMs) { prompts.receive() }
        } catch (e: TimeoutCancellationException) {
            transport.write("\r".toByteArray())      // abort a running search, like obd_elm.c
            throw IOException("$cmd: no prompt within $timeoutMs ms")
        } catch (e: kotlinx.coroutines.channels.ClosedReceiveChannelException) {
            throw IOException("adapter not connected")      // link dropped while waiting (crashed the app before)
        }
        return ElmReply(cmd.trim(), parseLines(raw, cmd), System.currentTimeMillis() - t0)
    }

    /** The dash's set-up (obd_elm.c): reset, no echo / linefeeds / spaces, headers on. Protocol: [useProtocol]. */
    suspend fun setup(log: (ElmReply) -> Unit = {}): String {
        val id = command("ATZ", 4000).also(log)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1")) {
            val r = command(c).also(log)
            if (!r.ok) throw IOException("$c refused: ${r.text}")
        }
        return id.lines.lastOrNull { it.startsWith("ELM") } ?: id.text
    }

    /** ATSP: fixed protocol (no automatic search by the adapter). */
    suspend fun useProtocol(p: Protocol, log: (ElmReply) -> Unit = {}) = stopMonitor().let { lock.withLock {
        val r = raw("ATSP${p.id}", 2500).also(log)
        if (!r.ok) throw IOException("ATSP${p.id} refused: ${r.text}")
        protocol = p; protocolFound = false
        curTx = 0x7DF; curRx = 0                    // ATSP defaults
    } }

    /**
     * Sets [p] and asks 01 00: true when an ECU answers. The first request on a protocol
     * also does the bus init (K-line: 5 baud / fast init), so it gets [Protocol.searchMs].
     */
    suspend fun probe(p: Protocol, log: (ElmReply) -> Unit = {}): Boolean {
        useProtocol(p, log)
        val r = try { request(0x7DF, 0, "0100", p.searchMs) } catch (e: IOException) {
            if (closed) throw e
            log(ElmReply("0100", listOf(e.message ?: "no answer"), p.searchMs)); return false
        }
        log(r)
        val ok = io.obddash.tablet.obd.CanText.messages(r.lines, p).values.any { it.size >= 2 && it[0] == 0x41 && it[1] == 0x00 }
        protocolFound = ok
        return ok
    }

    companion object {
        /** Monitor line "0A01A2B3C4D5E6F708" (11-bit ID + up to 8 bytes) -> (id, data), null if not a frame. */
        fun parseMonitorLine(l: String): Pair<Int, ByteArray>? {
            val n = l.length
            if (n < 3 || (n - 3) % 2 != 0 || n > 3 + 16 || !l.all { it.uppercaseChar() in "0123456789ABCDEF" }) return null
            val id = l.substring(0, 3).toInt(16)
            return id to ByteArray((n - 3) / 2) { l.substring(3 + 2 * it, 5 + 2 * it).toInt(16).toByte() }
        }

        /** Raw text before a prompt -> lines without empty ones and without the echo of cmd. */
        fun parseLines(raw: String, cmd: String): List<String> {
            val c = cmd.trim().uppercase().replace(" ", "")
            return raw.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                .filterIndexed { i, l -> !(i == 0 && l.uppercase().replace(" ", "") == c) }
                .filter { it != "SEARCHING..." }
        }
    }
}

/** Collects text and hands out everything before each '>' prompt. */
class PromptSplitter(private val onPrompt: (String) -> Unit) {
    private val buf = StringBuilder()
    fun feed(s: String) {
        for (ch in s) {
            when (ch) {
                '>' -> { onPrompt(buf.toString()); buf.setLength(0) }
                '\u0000' -> {}                       // some clones send NULs
                else -> buf.append(ch)
            }
        }
    }
}
