package io.obddash.tablet.logs

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import io.obddash.tablet.Link
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One position, time = the tablet's clock when it arrived (same base as the OBD values). */
data class Fix(val timeMs: Long, val lat: Double, val lon: Double, val altM: Double?, val speedKmh: Float?,
               val heading: Float?, val accM: Float?)

data class GpsState(
    val enabled: Boolean = false,       // setting "GPS in logs"
    val intervalS: Int = 1,             // setting: seconds between positions
    val active: Boolean = false,        // receiver on now (enabled + OBD running)
    val last: Fix? = null,
    val satsUsed: Int = 0,
    val satsSeen: Int = 0,
    val problem: String? = null,        // permission missing / location off
)

/**
 * GPS positions for the logs (par_ columns, OBD export), from Android's own LocationManager
 * (GPS provider, no Google services). The receiver only runs while it is enabled AND OBD polls
 * (start / stop by [setActive]), so it costs no battery otherwise; the interval setting trades
 * track detail against battery. Fixes since the last OBD Clear are kept for the export.
 */
class Gps(private val context: Context, private val link: Link) {
    private val prefs = context.getSharedPreferences("gps", Context.MODE_PRIVATE)
    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val _st = MutableStateFlow(GpsState(enabled = prefs.getBoolean("on", false), intervalS = prefs.getInt("interval", 1)))
    val state: StateFlow<GpsState> = _st.asStateFlow()

    private val fixes = ArrayList<Fix>()
    private var lost = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val f = Fix(System.currentTimeMillis(), l.latitude, l.longitude,
                if (l.hasAltitude()) l.altitude else null,
                if (l.hasSpeed()) l.speed * 3.6f else null,
                if (l.hasBearing()) l.bearing else null,
                if (l.hasAccuracy()) l.accuracy else null)
            val first = _st.value.last == null
            synchronized(fixes) { fixes.add(f); if (fixes.size > MAX) fixes.subList(0, fixes.size - MAX).clear() }
            _st.update { it.copy(last = f) }
            if (first || lost) link.say("GPS: ${if (lost) "fix back" else "first fix"}, accuracy ${f.accM?.let { "%.0f m".format(it) } ?: "?"}, ${_st.value.satsUsed} satellites")
            lost = false
        }
        override fun onProviderEnabled(provider: String) { _st.update { it.copy(problem = null) }; link.say("GPS: location switched on") }
        override fun onProviderDisabled(provider: String) { _st.update { it.copy(problem = "location is off") }; link.say("GPS: location switched off") }
        @Deprecated("API 29") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(s: GnssStatus) {
            var used = 0
            for (i in 0 until s.satelliteCount) if (s.usedInFix(i)) used++
            _st.update { it.copy(satsUsed = used, satsSeen = s.satelliteCount) }
        }
    }

    fun hasPermission() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean("on", on).apply()
        _st.update { it.copy(enabled = on) }
        link.say("GPS in logs: ${if (on) "on" else "off"}")
    }

    fun setInterval(s: Int) {
        prefs.edit().putInt("interval", s).apply()
        _st.update { it.copy(intervalS = s) }
        if (_st.value.active) { stop(); start() }
    }

    /** Receiver on / off; called with (enabled && OBD running). */
    fun setActive(on: Boolean) { if (on) start() else stop() }

    @SuppressLint("MissingPermission")
    private fun start() {
        if (_st.value.active) return
        if (!hasPermission()) { _st.update { it.copy(problem = "location permission missing") }; link.say("GPS: no location permission, positions not logged"); return }
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            _st.update { it.copy(problem = "location is off") }; link.say("GPS: location is off, positions not logged until it is switched on")
        } else _st.update { it.copy(problem = null) }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, _st.value.intervalS * 1000L, 0f, listener, Looper.getMainLooper())
            lm.registerGnssStatusCallback(gnss, android.os.Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            _st.update { it.copy(problem = "GPS not available: ${e.message}") }; link.say("GPS: not available (${e.message})"); return
        }
        _st.update { it.copy(active = true, last = null, satsUsed = 0, satsSeen = 0) }
        link.say("GPS: on, a position every ${_st.value.intervalS} s")
    }

    private fun stop() {
        if (!_st.value.active) return
        lm.removeUpdates(listener)
        try { lm.unregisterGnssStatusCallback(gnss) } catch (_: Exception) {}
        _st.update { it.copy(active = false) }
        link.say("GPS: off (${synchronized(fixes) { fixes.size }} positions recorded)")
    }

    /** Latest fix not older than [maxAgeMs] at [t]; logs a lost fix once. */
    fun current(t: Long = System.currentTimeMillis(), maxAgeMs: Long = maxAge()): Fix? {
        val f = _st.value.last ?: return null
        if (t - f.timeMs > maxAgeMs) {
            if (!lost && _st.value.active) { lost = true; link.say("GPS: fix lost (no position for ${(t - f.timeMs) / 1000} s)") }
            return null
        }
        return f
    }

    fun maxAge() = maxOf(5_000L, _st.value.intervalS * 3_000L)

    fun snapshot(): List<Fix> = synchronized(fixes) { ArrayList(fixes) }
    fun clear() = synchronized(fixes) { fixes.clear() }

    companion object {
        const val MAX = 200_000                        // > 2 days at 1 s
        const val HEADER = ",lat,lon,alt [m],gps speed [km/h],heading [deg],gps acc [m]"

        /** The CSV cells for HEADER (empty cells when there is no fix). */
        fun cells(f: Fix?): String {
            if (f == null) return ",,,,,,"
            fun n(v: Number?, fmt: String) = if (v == null) "" else String.format(java.util.Locale.ROOT, fmt, v)
            return ",${n(f.lat, "%.6f")},${n(f.lon, "%.6f")},${n(f.altM, "%.1f")},${n(f.speedKmh, "%.1f")},${n(f.heading, "%.0f")},${n(f.accM, "%.0f")}"
        }

        /** For each sorted time, the latest fix at or before it within maxAgeMs (fixes sorted by time). */
        fun match(times: LongArray, fixes: List<Fix>, maxAgeMs: Long): Array<Fix?> {
            val out = arrayOfNulls<Fix>(times.size)
            var j = -1
            for (i in times.indices) {
                val t = times[i]
                while (j + 1 < fixes.size && fixes[j + 1].timeMs <= t) j++
                if (j >= 0 && t - fixes[j].timeMs <= maxAgeMs) out[i] = fixes[j]
            }
            return out
        }
    }
}
