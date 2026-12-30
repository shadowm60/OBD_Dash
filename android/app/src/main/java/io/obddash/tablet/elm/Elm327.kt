package io.obddash.tablet.elm

import io.obddash.tablet.bt.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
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

    init {
        scope.launch {
            try {
                for (chunk in transport.rx) splitter.feed(String(chunk, Charsets.ISO_8859_1))
            } catch (_: Exception) {
            }
            closed = true
            prompts.close()
        }
    }

    /** Sends one command (no CR needed) and waits for the prompt. */
    suspend fun command(cmd: String, timeoutMs: Long = 2500): ElmReply = lock.withLock {
        if (cmd.trim().startsWith("AT", true)) { curTx = -1; curRx = -1 }   // console may change them
        raw(cmd, timeoutMs)
    }

    // CAN IDs the adapter uses now (-1 = unknown, rx 0 = automatic: any 7E8..7EF)
    private var curTx = -1
    private var curRx = -1

    /**
     * A request to [tx] with the answers taken from [rx] (0 = automatic, functional
     * requests): ATSH / ATCRA only when they change, like the dash's obd_elm.c.
     * Holds the adapter for the whole exchange, so OBD polling and Diag can share it.
     */
    suspend fun request(tx: Int, rx: Int, hex: String, timeoutMs: Long = 2500): ElmReply = lock.withLock {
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
        raw(hex, timeoutMs)
    }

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
        }
        return ElmReply(cmd.trim(), parseLines(raw, cmd), System.currentTimeMillis() - t0)
    }

    /** The dash's set-up (obd_elm.c): reset, no echo / linefeeds / spaces, headers on, CAN 11/500. */
    suspend fun setup(protocol: String = "6", log: (ElmReply) -> Unit = {}): String {
        val id = command("ATZ", 4000).also(log)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1", "ATSP$protocol")) {
            val r = command(c).also(log)
            if (!r.ok) throw IOException("$c refused: ${r.text}")
        }
        curTx = 0x7DF; curRx = 0                    // ATSP / ATZ defaults
        return id.lines.lastOrNull { it.startsWith("ELM") } ?: id.text
    }

    companion object {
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
