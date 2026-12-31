package io.obddash.tablet.dpf

/**
 * Standard OBD-II (SAE J1979 / J1979-DA) Service 01 PIDs a diesel may answer about its
 * exhaust after-treatment. Byte layouts as in J1979-DA; each starts with a "supported" bit
 * byte, a value whose bit is 0 stays null. Not every diesel answers them: EU cars before
 * ~2014 often only 7A / 7C (or nothing), the rest needs manufacturer data (database fields).
 */
data class DpfReading(
    val dp: Float? = null,            // DPF bank 1 differential pressure, kPa (7A)
    val pIn: Float? = null,           // DPF inlet pressure, kPa absolute (7A)
    val pOut: Float? = null,          // DPF outlet pressure, kPa absolute (7A)
    val dp2: Float? = null,           // bank 2 differential pressure (7B)
    val tIn: Float? = null,           // DPF inlet temperature bank 1, °C (7C)
    val tOut: Float? = null,          // DPF outlet temperature bank 1, °C (7C)
    val egt: List<Float?> = emptyList(),  // exhaust gas temperature sensors 1-4 bank 1, °C (78)
    val regen: Boolean? = null,       // DPF regeneration running (8B)
    val regenActive: Boolean? = null, // regen type: true = active (fuel post-injection), false = passive (8B)
    val trigger: Float? = null,       // normalized trigger for DPF regen, % (8B): ~ soot load towards the next regen
    val avgMin: Int? = null,          // average time between regens, minutes (8B)
    val avgKm: Int? = null,           // average distance between regens, km (8B)
    val reagentLevel: Float? = null,  // NOx reagent (AdBlue) tank level, % (85)
    val reagentUse: Float? = null,    // average reagent consumption, l/h (85)
    val odometer: Double? = null,     // km (A6)
    val rpm: Float? = null,
    val speed: Float? = null,
    val coolant: Float? = null,
) {
    /** km to the next regen, estimated from the average distance and the trigger (no standard value). */
    val kmToRegen: Int? get() = if (avgKm != null && trigger != null && regen != true) (avgKm * (1 - trigger / 100f)).toInt().coerceAtLeast(0) else null
    val dpCalc: Float? get() = dp ?: if (pIn != null && pOut != null) pIn - pOut else null
}

object DpfPids {
    /** The PIDs the DPF page asks for (when the car says it supports them), in this order. */
    val PIDS = listOf(0x7A, 0x7B, 0x7C, 0x78, 0x8B, 0x85, 0xA6, 0x0C, 0x0D, 0x05)
    val DIESEL = setOf(0x78, 0x79, 0x7A, 0x7B, 0x7C, 0x8B, 0x85)

    private fun u16(d: IntArray, i: Int) = (d[i] shl 8) or d[i + 1]
    private fun s16(d: IntArray, i: Int) = u16(d, i).let { if (it >= 0x8000) it - 0x10000 else it }
    private fun bit(d: IntArray, b: Int) = d[0] and (1 shl b) != 0
    private fun temp(d: IntArray, i: Int) = u16(d, i) / 10f - 40f

    /** Data bytes of one PID (after 41 pid) into [r]; a short answer leaves [r] as it was. */
    fun decode(pid: Int, d: IntArray, r: DpfReading): DpfReading = try {
        when (pid) {
            0x7A -> r.copy(dp = if (bit(d, 0)) s16(d, 1) / 100f else null,
                pIn = if (bit(d, 1)) u16(d, 3) / 100f else null, pOut = if (bit(d, 2)) u16(d, 5) / 100f else null)
            0x7B -> r.copy(dp2 = if (bit(d, 0)) s16(d, 1) / 100f else null)
            0x7C -> r.copy(tIn = if (bit(d, 0)) temp(d, 1) else null, tOut = if (bit(d, 1)) temp(d, 3) else null)
            0x78 -> r.copy(egt = (0 until 4).map { k -> if (bit(d, k)) temp(d, 1 + 2 * k) else null })
            0x8B -> r.copy(
                regen = if (bit(d, 0)) d[1] and 0x01 != 0 else null,
                regenActive = if (bit(d, 1)) d[1] and 0x02 != 0 else null,
                trigger = if (bit(d, 4)) d[2] * 100f / 255f else null,
                avgMin = if (bit(d, 5)) u16(d, 3) else null,
                avgKm = if (bit(d, 6)) u16(d, 5) else null)
            0x85 -> r.copy(reagentUse = if (bit(d, 0)) u16(d, 1) * 0.005f else null,
                reagentLevel = if (bit(d, 2)) d[5] * 100f / 255f else null)
            0xA6 -> r.copy(odometer = ((d[0].toLong() shl 24) or (d[1].toLong() shl 16) or (d[2].toLong() shl 8) or d[3].toLong()) / 10.0)
            0x0C -> r.copy(rpm = u16(d, 0) / 4f)
            0x0D -> r.copy(speed = d[0].toFloat())
            0x05 -> r.copy(coolant = d[0] - 40f)
            else -> r
        }
    } catch (_: IndexOutOfBoundsException) { r }
}
