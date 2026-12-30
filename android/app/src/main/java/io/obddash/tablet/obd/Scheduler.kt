package io.obddash.tablet.obd

/**
 * Picks the PIDs for the next Service 01 request, like the dash's obd_pid_next_batch:
 * due MEDIUM / SLOW PIDs first (at most half the slots while FAST ones exist), the rest
 * filled round-robin with FAST PIDs. [maxBytes] = room in the answer: 6 keeps it in one
 * CAN frame (7 bytes minus the 0x41), which is what the adapter handles fastest.
 */
class Scheduler {
    private val next = HashMap<Int, Long>()
    private var ring = 0

    fun batch(pids: List<Pid>, now: Long, maxPids: Int, maxBytes: Int = 6): List<Pid> {
        val fast = pids.filter { it.rate == Rate.FAST }
        val due = pids.filter { it.rate != Rate.FAST && now >= (next[it.pid] ?: 0L) }
            .sortedBy { next[it.pid] ?: 0L }
        val out = ArrayList<Pid>()
        var bytes = 0
        fun fits(p: Pid) = out.size < maxPids && bytes + 1 + p.len <= maxBytes
        val timedSlots = if (fast.isEmpty()) maxPids else maxOf(1, maxPids / 2)
        for (p in due) {
            if (out.size >= timedSlots || !fits(p)) continue
            out += p; bytes += 1 + p.len
            next[p.pid] = now + p.rate.periodMs
        }
        for (i in fast.indices) {
            val p = fast[(ring + i) % fast.size]
            if (!fits(p)) continue
            out += p; bytes += 1 + p.len
        }
        if (fast.isNotEmpty()) ring = (ring + 1) % fast.size
        return out
    }
}
