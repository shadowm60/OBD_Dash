package io.obddash.tablet.bt

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/** A byte pipe to an ELM327 adapter: Bluetooth Classic SPP, BLE serial or simulated. */
interface Transport {
    /** Shown in the status line, e.g. "BLE IOS-Vlink". */
    val title: String

    /** Opens the connection; throws java.io.IOException with a readable message. */
    suspend fun open()

    /** Sends bytes (BLE: split into MTU-sized writes). */
    suspend fun write(data: ByteArray)

    /** Received chunks in arrival order; closed when the connection is lost. */
    val rx: ReceiveChannel<ByteArray>

    fun close()
}

/** Shared helper for implementations. */
abstract class BaseTransport : Transport {
    protected val rxChannel = Channel<ByteArray>(Channel.UNLIMITED)
    override val rx: ReceiveChannel<ByteArray> get() = rxChannel
}
