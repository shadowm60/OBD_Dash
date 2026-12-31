package io.obddash.tablet.obd

/**
 * Every value read since the app started or the last Clear, over several Start / Stop sessions
 * (each Start adds a session start time), kept after Stop so it can be exported.
 * Primitive ring buffer: 16 bytes per value, at most MAX values (~8 h at 50 values/s),
 * the oldest are dropped when it is full.
 */
class Recording {
    private var t = LongArray(4096)
    private var v = FloatArray(4096)
    private var p = ShortArray(4096)
    private var start = 0
    var size = 0
        private set
    /** Values dropped because the buffer was full. */
    var dropped = 0L
        private set

    private val sessions = ArrayList<Long>()
    val sessionCount: Int @Synchronized get() = sessions.size

    @Synchronized fun clear() { start = 0; size = 0; dropped = 0; sessions.clear() }

    /** A new OBD session (Start) begins at [timeMs]. */
    @Synchronized fun newSession(timeMs: Long) { sessions.add(timeMs) }

    @Synchronized fun add(pid: Int, timeMs: Long, value: Float) {
        if (size == t.size && t.size < MAX) grow()
        val i: Int
        if (size == t.size) { i = start; start = (start + 1) % t.size; dropped++ }
        else { i = (start + size) % t.size; size++ }
        t[i] = timeMs; v[i] = value; p[i] = pid.toShort()
    }

    private fun grow() {
        val n = minOf(t.size * 2, MAX)
        val nt = LongArray(n); val nv = FloatArray(n); val np = ShortArray(n)
        for (k in 0 until size) { val i = (start + k) % t.size; nt[k] = t[i]; nv[k] = v[i]; np[k] = p[i] }
        t = nt; v = nv; p = np; start = 0
    }

    /** Copy in time order (the caller writes the file without holding the lock). */
    @Synchronized fun snapshot(): Snapshot {
        val st = LongArray(size); val sv = FloatArray(size); val sp = ShortArray(size)
        for (k in 0 until size) { val i = (start + k) % t.size; st[k] = t[i]; sv[k] = v[i]; sp[k] = p[i] }
        return Snapshot(st, sv, sp, dropped, sessions.toLongArray())
    }

    class Snapshot(val time: LongArray, val value: FloatArray, val pid: ShortArray, val dropped: Long,
                   val sessionStarts: LongArray = LongArray(0)) {
        val size get() = time.size
        /** Session number (1 = first Start) of a value read at [t]. */
        fun session(t: Long): Int { var n = 0; for (s in sessionStarts) if (s <= t) n++; return maxOf(n, 1) }
        val pids: List<Int> get() = pid.map { it.toInt() }.distinct()
    }

    companion object { const val MAX = 1 shl 21 }       // 2 M values, 32 MB when full
}
