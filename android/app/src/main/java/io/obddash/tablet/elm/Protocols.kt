package io.obddash.tablet.elm

/** One ELM327 protocol (ATSP digit). */
data class Protocol(val id: Char, val name: String, val can: Boolean, val ext29: Boolean = false,
                    val searchMs: Long = 2500) {
    val label get() = "$id  $name"
    /** Answers carry 11-bit CAN headers ("7E8..."): raw CAN log, Dash monitor, Diag with ATSH xxx. */
    val can11 get() = can && !ext29
}

object Protocols {
    val all = listOf(
        Protocol('6', "CAN 11 bit, 500 kbit/s (ISO 15765-4)", can = true),
        Protocol('7', "CAN 29 bit, 500 kbit/s (ISO 15765-4)", can = true, ext29 = true),
        Protocol('8', "CAN 11 bit, 250 kbit/s (ISO 15765-4)", can = true),
        Protocol('9', "CAN 29 bit, 250 kbit/s (ISO 15765-4)", can = true, ext29 = true),
        Protocol('5', "K-line KWP2000 fast init (ISO 14230-4)", can = false, searchMs = 8000),
        Protocol('4', "K-line KWP2000 5 baud init (ISO 14230-4)", can = false, searchMs = 12000),
        Protocol('3', "K-line ISO 9141-2 (5 baud init)", can = false, searchMs = 12000),
        Protocol('2', "J1850 VPW (GM)", can = false, searchMs = 4000),
        Protocol('1', "J1850 PWM (Ford)", can = false, searchMs = 4000),
    )

    operator fun get(id: Char) = all.firstOrNull { it.id == id }

    /**
     * Search order: CAN at 500 kbit/s first (every car since ~2008), then K-line and J1850
     * (own pins, they can't disturb a CAN bus), CAN at 250 kbit/s last: a request at the
     * wrong bit rate puts error frames on a running 500 kbit/s bus. The protocol that
     * worked last time is tried before all others.
     */
    fun searchOrder(last: Char?): List<Protocol> {
        val order = "6754321" + "89"
        val list = order.mapNotNull { get(it) }
        val first = last?.let { get(it) } ?: return list
        return listOf(first) + list.filter { it != first }
    }
}
