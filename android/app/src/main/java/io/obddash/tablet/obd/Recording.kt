package io.obddash.tablet.obd

/**
 * Every value read since the last OBD Start, kept after Stop so it can be exported.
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

    @Synchronized fun clear() { start = 0; size = 0; dropped = 0 }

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
        return Snapshot(st, sv, sp, dropped)
    }

    class Snapshot(val time: LongArray, val value: FloatArray, val pid: ShortArray, val dropped: Long) {
        val size get() = time.size
        val pids: List<Int> get() = pid.map { it.toInt() }.distinct()
    }

    companion object { const val MAX = 1 shl 21 }       // 2 M values, 32 MB when full
}
