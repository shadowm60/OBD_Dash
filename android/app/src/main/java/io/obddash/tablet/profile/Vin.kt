package io.obddash.tablet.profile

/**
 * VIN from a 09 02 answer, plus what the VIN itself tells: make from the WMI (first 3 characters,
 * a short list of common makes), model year from character 10 (a 30-year cycle, the most recent
 * year not after next year; European makes do not always fill it, so it is only a hint).
 * The model is manufacturer specific and is typed in by hand.
 */
object Vin {
    private const val CHARS = "ABCDEFGHJKLMNPRSTUVWXYZ0123456789"
    private const val YEARS = "ABCDEFGHJKLMNPRSTVWXY123456789"           // 1980 + index, every 30 years

    /** VIN from the joined 09 02 payload (49 02 [count] chars..., K-line: one count byte per message). */
    fun fromPayload(p: IntArray): String? {
        if (p.size < 3 || p[0] != 0x49 || p[1] != 0x02) return null
        val s = buildString { for (b in p.drop(2)) { val c = b.toChar(); if (c in CHARS) append(c) } }
        return if (s.length >= 17) s.takeLast(17) else null
    }

    fun valid(v: String) = v.length == 17 && v.all { it in CHARS }

    fun year(v: String, now: Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)): Int? {
        if (!valid(v)) return null
        val i = YEARS.indexOf(v[9]); if (i < 0) return null
        var y = 1980 + i
        while (y + 30 <= now + 1) y += 30
        return y
    }

    fun make(v: String): String? {
        if (v.length < 3) return null
        return WMI[v.take(3)] ?: WMI[v.take(2)]
    }

    private val WMI = mapOf(
        "KMH" to "Hyundai", "TMA" to "Hyundai", "NLH" to "Hyundai", "MAL" to "Hyundai", "5NP" to "Hyundai",
        "KNA" to "Kia", "KNE" to "Kia", "U5Y" to "Kia", "U6Y" to "Kia",
        "WVW" to "Volkswagen", "WVG" to "Volkswagen", "WV1" to "Volkswagen", "WV2" to "Volkswagen", "3VW" to "Volkswagen",
        "WAU" to "Audi", "WUA" to "Audi", "TRU" to "Audi", "TMB" to "Skoda", "VSS" to "Seat", "WP0" to "Porsche",
        "WDB" to "Mercedes-Benz", "WDD" to "Mercedes-Benz", "WDC" to "Mercedes-Benz", "WDF" to "Mercedes-Benz",
        "W1K" to "Mercedes-Benz", "W1N" to "Mercedes-Benz", "W1V" to "Mercedes-Benz",
        "WBA" to "BMW", "WBS" to "BMW", "WBY" to "BMW", "WMW" to "Mini",
        "VF1" to "Renault", "UU1" to "Dacia", "VF3" to "Peugeot", "VF7" to "Citroen", "VR3" to "Peugeot",
        "ZFA" to "Fiat", "ZAR" to "Alfa Romeo", "W0L" to "Opel", "W0V" to "Opel", "WF0" to "Ford", "SAJ" to "Jaguar",
        "SAL" to "Land Rover", "YV1" to "Volvo", "SB1" to "Toyota", "VNK" to "Toyota", "JT" to "Toyota",
        "JHM" to "Honda", "SHH" to "Honda", "JN1" to "Nissan", "SJN" to "Nissan", "VSK" to "Nissan",
        "JMZ" to "Mazda", "JS" to "Suzuki", "TSM" to "Suzuki", "JF1" to "Subaru", "JMB" to "Mitsubishi",
        "KL" to "Chevrolet/Daewoo", "SCC" to "Lotus", "ZAM" to "Maserati", "ZFF" to "Ferrari",
    )
}
