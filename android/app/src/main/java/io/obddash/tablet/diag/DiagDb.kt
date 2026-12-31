package io.obddash.tablet.diag

/**
 * The dash's diagnostic database (docs/diag_db.md, tools/diagdb.py): one text file per
 * make with [ecu] [did] [kwp_id] [field] [dtc] sections. Sim columns are ignored.
 */
enum class Proto { UDS, KWP, AUTO }

data class Ecu(val name: String, val tx: Int, val rx: Int, val protocol: Proto, val kwpDtcReq: ByteArray)

/** A [did] or [kwp_id] line: identifier, name and how to decode the data bytes. */
data class DataId(val ecu: String, val id: Int, val name: String, val type: String,
                  val scale: Double, val offset: Double, val unit: String) {
    fun decode(d: ByteArray): String {
        when (type) {
            "ascii" -> return String(d, Charsets.ISO_8859_1).trimEnd(' ', '\u0000', '\u00FF')
            "hex" -> return Hex.of(d)
        }
        val n = TYPES[type] ?: return Hex.of(d)
        if (d.size < n) return "(short: ${Hex.of(d)})"
        var raw = 0L
        for (i in 0 until n) raw = (raw shl 8) or (d[i].toLong() and 0xFF)
        if (type.startsWith("s") && raw shr (8 * n - 1) != 0L) raw -= 1L shl (8 * n)
        return "${fmt(raw * scale + offset)} $unit".trim()
    }

    companion object {
        val TYPES = mapOf("ascii" to 0, "hex" to 0, "u8" to 1, "u16" to 2, "u32" to 4, "s8" to 1, "s16" to 2, "s32" to 4)
    }
}

/** A [field] line: one value inside a 21 ll / 22 hh ll block, bit counted after the echoed ID. */
data class Field(val ecu: String, val request: List<Int>, val name: String, val bit: Int, val bits: Int,
                 val le: Boolean, val signed: Boolean, val unverified: Boolean,
                 val scale: Double, val offset: Double, val unit: String) {
    fun raw(d: ByteArray): Long? {
        if (bit + bits > 8 * d.size || bits > 63) return null
        var v = 0L
        for (i in bit until bit + bits) v = (v shl 1) or ((d[i / 8].toLong() shr (7 - i % 8)) and 1)
        if (le) {
            var r = 0L
            for (b in 0 until bits / 8) r = r or (((v shr (8 * b)) and 0xFF) shl (8 * (bits / 8 - 1 - b)))
            v = r
        }
        if (signed && (v shr (bits - 1)) and 1L == 1L) v -= 1L shl bits
        return v
    }

    fun value(d: ByteArray): Double? = raw(d)?.let { it * scale + offset }
    fun format(d: ByteArray): String = value(d)?.let { "${fmt(it)} $unit".trim() } ?: "(not in this answer)"
}

/** [dtc]: code = 3 bytes (2 SAE bytes + failure type), as in diagdb.py. */
data class DtcText(val ecu: String, val code: Int, val text: String)

class DbError(msg: String) : Exception(msg)

class DiagDb(val ecus: List<Ecu>, val dids: List<DataId>, val kwpIds: List<DataId>,
             val fields: List<Field>, val dtcs: List<DtcText>, val sources: List<String>) {

    private fun applies(e: String, ecu: Ecu) = e == "*" || e.equals(ecu.name, true)

    /** Identification: DIDs F180..F1FF of the ECU (own line wins over `*`), file order. */
    fun identDids(ecu: Ecu): List<DataId> = dids.filter { it.id in 0xF180..0xF1FF && applies(it.ecu, ecu) }
        .groupBy { it.id }.map { (_, l) -> l.firstOrNull { it.ecu != "*" } ?: l.first() }

    fun didsFor(ecu: Ecu): List<DataId> = dids.filter { applies(it.ecu, ecu) }
        .groupBy { it.id }.map { (_, l) -> l.firstOrNull { it.ecu != "*" } ?: l.first() }

    fun kwpIdsFor(ecu: Ecu): List<DataId> = kwpIds.filter { applies(it.ecu, ecu) }
        .groupBy { it.id }.map { (_, l) -> l.firstOrNull { it.ecu != "*" } ?: l.first() }

    fun fieldsFor(ecu: Ecu, request: List<Int>): List<Field> =
        fields.filter { it.request == request && applies(it.ecu, ecu) }

    /** Blocks with fields for this ECU (21 ll / 22 hh ll), in file order. */
    fun blocksFor(ecu: Ecu): List<List<Int>> = fields.filter { applies(it.ecu, ecu) }.map { it.request }.distinct()

    /** ECU line first, then `*`, then the same SAE code with failure type 00. */
    fun dtcText(ecu: Ecu, code: Int): String? {
        dtcs.firstOrNull { it.code == code && it.ecu.equals(ecu.name, true) }?.let { return it.text }
        dtcs.firstOrNull { it.code == code && it.ecu == "*" }?.let { return it.text }
        return dtcs.firstOrNull { it.code shr 8 == code shr 8 && it.code and 0xFF == 0 && applies(it.ecu, ecu) }?.text
    }

    val isEmpty get() = ecus.isEmpty() && dids.isEmpty() && kwpIds.isEmpty() && fields.isEmpty() && dtcs.isEmpty()

    /** This database as file text, same format as parse() reads (sim columns empty). */
    fun dump(header: String = ""): String {
        fun n(v: Double, d: Double) = if (v == d) "" else fmt(v)
        val b = StringBuilder()
        if (header.isNotEmpty()) header.lines().forEach { b.append("# ").append(it).append('\n') }
        for (s in sources) b.append("# source: ").append(s).append('\n')
        if (ecus.isNotEmpty()) {
            b.append("\n[ecu]\n# name | tx | rx | protocol | services (sim) | KWP DTC request\n")
            for (e in ecus) b.append("${e.name} | %03X | %03X | ${e.protocol.name.lowercase()} | | ${Hex.of(e.kwpDtcReq)}\n".format(e.tx, e.rx))
        }
        fun ids(title: String, l: List<DataId>, w: Int) {
            if (l.isEmpty()) return
            b.append("\n[$title]\n# ecu | id | name | type | scale | offset | unit\n")
            for (d in l) b.append("${d.ecu} | %0${w}X | ${d.name} | ${d.type} | ${n(d.scale, 1.0)} | ${n(d.offset, 0.0)} | ${d.unit}\n".format(d.id))
        }
        ids("did", dids, 4); ids("kwp_id", kwpIds, 2)
        if (fields.isNotEmpty()) {
            b.append("\n[field]\n# ecu | request | name | bit | bits | flags | scale | offset | unit\n")
            for (f in fields) {
                val flags = listOfNotNull(if (f.le) "le" else null, if (f.signed) "s" else null, if (f.unverified) "unverified" else null).joinToString(" ")
                b.append("${f.ecu} | ${Hex.of(f.request)} | ${f.name} | ${f.bit} | ${f.bits} | $flags | ${n(f.scale, 1.0)} | ${n(f.offset, 0.0)} | ${f.unit}\n")
            }
        }
        if (dtcs.isNotEmpty()) {
            b.append("\n[dtc]\n# ecu | code | text\n")
            for (d in dtcs) b.append("${d.ecu} | ${DtcFormat.format(d.code)} | ${d.text}\n")
        }
        return b.toString()
    }

    companion object {
        val EMPTY = DiagDb(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        /**
         * [learned] over [base]: an entry of [learned] replaces the base entry with the same key
         * (ECU name; ecu + id; ecu + request + field name; ecu + code) and comes first, new ones are added.
         */
        fun merge(base: DiagDb, learned: DiagDb): DiagDb {
            if (learned.isEmpty) return base
            fun k(s: String) = s.lowercase()
            val le = learned.ecus.associateBy { k(it.name) }
            val ecus = base.ecus.map { le[k(it.name)] ?: it } + learned.ecus.filter { l -> base.ecus.none { k(it.name) == k(l.name) } }
            fun ids(b: List<DataId>, l: List<DataId>) = l + b.filter { x -> l.none { k(it.ecu) == k(x.ecu) && it.id == x.id } }
            val fields = learned.fields + base.fields.filter { x -> learned.fields.none { k(it.ecu) == k(x.ecu) && it.request == x.request && k(it.name) == k(x.name) } }
            val dtcs = learned.dtcs + base.dtcs.filter { x -> learned.dtcs.none { k(it.ecu) == k(x.ecu) && it.code == x.code } }
            return DiagDb(ecus, ids(base.dids, learned.dids), ids(base.kwpIds, learned.kwpIds), fields, dtcs, base.sources)
        }

        fun parse(text: String): DiagDb {
            val ecus = ArrayList<Ecu>(); val dids = ArrayList<DataId>(); val kwp = ArrayList<DataId>()
            val fields = ArrayList<Field>(); val dtcs = ArrayList<DtcText>(); val sources = ArrayList<String>()
            var section: String? = null
            for ((i, raw) in text.lines().withIndex()) {
                val ln = i + 1
                if (raw.trimStart().lowercase().startsWith("# source:")) {
                    sources += raw.trimStart().substring(9).trim(); continue
                }
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length - 1).trim().lowercase()
                    if (section !in setOf("ecu", "did", "kwp_id", "dtc", "field")) throw DbError("line $ln: unknown section [$section]")
                    continue
                }
                val c = line.split('|').map { it.trim() }.toMutableList()
                fun col(n: Int) = c.getOrElse(n) { "" }
                fun hex(s: String, what: String, max: Int) = s.toIntOrNull(16)?.takeIf { it in 0..max }
                    ?: throw DbError("line $ln: $what '$s' is not hex (max ${"%X".format(max)})")
                fun num(s: String, d: Double, what: String) = if (s.isEmpty()) d else s.toDoubleOrNull()
                    ?: throw DbError("line $ln: $what '$s' is not a number")
                when (section) {
                    "ecu" -> {
                        if (col(0).isEmpty()) throw DbError("line $ln: ECU without a name")
                        val p = when (col(3).lowercase()) { "", "uds" -> Proto.UDS; "kwp" -> Proto.KWP; "auto" -> Proto.AUTO
                            else -> throw DbError("line $ln: protocol must be uds, kwp or auto") }
                        val req = Hex.parse(col(5).ifEmpty { "18 00 FF 00" })
                            ?.takeIf { it.size in 2..7 && it[0] == 0x18.toByte() }
                            ?: throw DbError("line $ln: KWP DTC request must be 2..7 bytes starting with 18")
                        ecus += Ecu(col(0), hex(col(1), "tx", 0x7FF), hex(col(2), "rx", 0x7FF), p, req)
                    }
                    "did", "kwp_id" -> {
                        val t = col(3).lowercase()
                        if (t !in DataId.TYPES) throw DbError("line $ln: unknown type '${col(3)}'")
                        val d = DataId(col(0).ifEmpty { "*" }, hex(col(1), if (section == "did") "did" else "local ID",
                            if (section == "did") 0xFFFF else 0xFF), col(2), t, num(col(4), 1.0, "scale"),
                            num(col(5), 0.0, "offset"), col(6))
                        if (section == "did") dids += d else kwp += d
                    }
                    "field" -> {
                        val req = Hex.parse(col(1))?.map { it.toInt() and 0xFF }
                        if (req == null || !((req.size == 2 && req[0] == 0x21) || (req.size == 3 && req[0] == 0x22)))
                            throw DbError("line $ln: field request must be 21 ll or 22 hh ll")
                        val flags = col(5).lowercase().split(' ').filter { it.isNotEmpty() }
                        val bit = col(3).toIntOrNull(); val bits = col(4).toIntOrNull()
                        if (bit == null || bits == null || bits !in 1..64) throw DbError("line $ln: bit / bits")
                        fields += Field(col(0).ifEmpty { "*" }, req, col(2), bit, bits, "le" in flags, "s" in flags,
                            "unverified" in flags, num(col(6), 1.0, "scale"), num(col(7), 0.0, "offset"), col(8))
                    }
                    "dtc" -> dtcs += DtcText(col(0).ifEmpty { "*" },
                        DtcFormat.parse(col(1)) ?: throw DbError("line $ln: bad DTC code '${col(1)}'"), col(2))
                    else -> throw DbError("line $ln: entry before the first [section]")
                }
            }
            val names = ecus.map { it.name.lowercase() }
            if (names.size != names.toSet().size) throw DbError("an ECU name is used twice")
            return DiagDb(ecus, dids, kwp, fields, dtcs, sources)
        }
    }
}

object DtcFormat {
    /** "P0301" -> 0x030100, "P0301-1C" -> 0x03011C, "030100" -> 0x030100. */
    fun parse(s0: String): Int? {
        val s = s0.trim().uppercase()
        if (s.length == 6 && s.all { it in "0123456789ABCDEF" }) return s.toInt(16)
        val code = s.substringBefore('-'); val ftb = if ('-' in s) s.substringAfter('-').toIntOrNull(16) ?: return null else 0
        if (code.length != 5 || code[0] !in "PCBU") return null
        val num = code.substring(1).toIntOrNull(16) ?: return null
        if (num > 0x3FFF || ftb > 0xFF) return null
        return ((("PCBU".indexOf(code[0]) shl 14) or num) shl 8) or ftb
    }

    fun format(code: Int): String {
        val hi = code shr 8
        val s = "PCBU"[hi shr 14] + "%04X".format(hi and 0x3FFF)
        return if (code and 0xFF == 0) s else "$s-%02X".format(code and 0xFF)
    }
}

object Hex {
    fun of(d: ByteArray) = d.joinToString(" ") { "%02X".format(it) }
    fun of(d: List<Int>) = d.joinToString(" ") { "%02X".format(it) }

    /** "22 F1 90" / "22F190" -> bytes, null if not hex bytes. */
    fun parse(s: String): ByteArray? {
        val t = s.replace(" ", "")
        if (t.isEmpty() || t.length % 2 != 0 || !t.all { it.uppercaseChar() in "0123456789ABCDEF" }) return null
        return ByteArray(t.length / 2) { t.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}

fun fmt(v: Double): String {
    val r = Math.round(v)
    return if (kotlin.math.abs(v - r) < 1e-9 && kotlin.math.abs(v) < 1e15) r.toString() else "%.6g".format(v).trimEnd('0').trimEnd('.')
}

/** Same read-only allow list as the dash (diagdb_read_request_ok): no writes, no security access. */
fun readRequestOk(r: ByteArray): Boolean {
    if (r.isEmpty()) return false
    val n = r.size; val b1 = if (n > 1) r[1].toInt() and 0xFF else -1
    return when (r[0].toInt() and 0xFF) {
        0x3E -> n == 2
        0x10 -> n == 2 && (b1 == 0x01 || b1 == 0x03 || b1 == 0x81)
        0x1A, 0x21, 0x09 -> n == 2
        0x22 -> n >= 3 && (n - 1) % 2 == 0
        0x19 -> n >= 2
        0x18, 0x01 -> n in 2..7
        else -> false
    }
}
