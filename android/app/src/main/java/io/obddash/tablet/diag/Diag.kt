package io.obddash.tablet.diag

import android.content.Context
import android.net.Uri
import io.obddash.tablet.Link
import io.obddash.tablet.obd.CanText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** Answer to one diagnostic request: positive data (incl. SID), a negative code, or nothing. */
data class Answer(val data: ByteArray?, val nrc: Int?, val error: String?) {
    val positive get() = data != null
    val present get() = data != null || nrc != null
    fun describe(): String = when {
        data != null -> Hex.of(data)
        nrc != null -> "${nrcText(nrc)} (NRC %02X)".format(nrc)
        else -> error ?: "no answer"
    }
}

fun nrcText(n: Int) = when (n) {
    0x10 -> "general reject"; 0x11 -> "service not supported"; 0x12 -> "sub-function not supported"
    0x13 -> "wrong length"; 0x22 -> "conditions not correct"; 0x31 -> "not supported"
    0x33 -> "security access denied"; 0x78 -> "response pending"; 0x7E -> "not in this session"
    0x7F -> "service not in this session"; else -> "negative answer"
}

enum class Seen { UNKNOWN, ASKING, YES, NO, ERROR }

data class EcuScan(val seen: Seen = Seen.UNKNOWN, val proto: Proto? = null, val nrc: Int? = null,
                   val dtcs: List<EcuDtc>? = null, val dtcError: String? = null)

data class EcuDtc(val code: String, val text: String, val status: Int, val statusText: List<String>)

data class ReadResult(val request: String, val answer: Answer, val header: Int, val bytes: ByteArray,
                      val changedNow: Set<Int>, val changedBefore: Set<Int>, val count: Int, val timeMs: Long)

/** One step of a sequence run: what was sent, the answer, decoded lines (fields / identifier / text). */
data class SeqResult(val request: String, val label: String, val ok: Boolean, val answer: String, val lines: List<String>)

data class SeqRun(val name: String, val ecu: String, val results: List<SeqResult>, val running: Boolean, val round: Int, val timeMs: Long)

data class DiagState(
    val files: List<String> = emptyList(),
    val file: String = "",
    val db: DiagDb? = null,
    val dbError: String = "",
    val scan: Map<String, EcuScan> = emptyMap(),
    val ecu: String? = null,                         // ECU page open
    val ident: List<Pair<String, String>> = emptyList(),
    val dtcs: List<EcuDtc>? = null,
    val dtcMsg: String = "",
    val read: ReadResult? = null,
    val live: Boolean = false,
    val busy: String = "",
    val message: String = "",
    val session: String = "",                       // "" = default session
    val learnedInfo: String = "",                   // what this car's learned file holds
    val sequences: List<Sequence> = emptyList(),    // this car's read sequences (all ECUs)
    val seqRun: SeqRun? = null,
)

/**
 * Manufacturer diagnostics over the adapter (the dash's Diag page, view_diag.c):
 * database files, ECU scan (UDS 3E 00, then KWP 10 81), identification, DTCs
 * (19 02 FF / KWP 18 ..), clear (14), read data (22 / 21 / 1A / whole requests)
 * with the [field] values of a block. Read-only list as on the dash.
 */
class Diag(private val context: Context, private val link: Link) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("diag", Context.MODE_PRIVATE)
    private val userDir = File(context.filesDir, "diag").apply { mkdirs() }
    private val _st = MutableStateFlow(DiagState())
    val state: StateFlow<DiagState> = _st.asStateFlow()
    private var liveJob: Job? = null
    private var keepJob: Job? = null
    @Volatile private var lastAsk = 0L                // last request of the user / a job
    private var busyJob: Job? = null


    // ------------------------------------------------------------------ database files

    /** Files from the app (sd/db/diag of the repo, bundled) and imported ones (win on the same name). */
    fun refreshFiles() {
        val bundled = context.assets.list("db/diag")?.filter { it.endsWith(".txt") } ?: emptyList()
        val user = userDir.listFiles()?.filter { it.name.endsWith(".txt") }?.map { it.name } ?: emptyList()
        _st.update { it.copy(files = (bundled + user).distinct().sorted()) }
    }

    private fun readFile(name: String): String {
        val f = File(userDir, name)
        return if (f.exists()) f.readText() else context.assets.open("db/diag/$name").bufferedReader().readText()
    }

    /** Car profile switched: its database file. */
    fun reloadProfile() { select(prefs.getString("file", null)?.takeIf { it in _st.value.files } ?: "generic.txt") }

    fun select(name: String) {
        stopLive()
        val (db, err) = try { DiagDb.parse(readFile(name)) to "" } catch (e: DbError) { null to (e.message ?: "error") }
            catch (e: IOException) { null to "cannot read $name" }
        base = db
        learned = loadLearned()
        prefs.edit().putString("file", name).apply()
        val merged = db?.let { DiagDb.merge(it, learned) }
        _st.update { DiagState(files = it.files, file = name, db = merged, dbError = err, learnedInfo = learnedInfo(), sequences = loadSequences(),
            message = if (db != null) "${db.ecus.size} ECUs, ${db.dids.size} DIDs, ${db.fields.size} fields, ${db.dtcs.size} DTC texts" +
                (if (!learned.isEmpty) " + learned on this car" else "") else err) }
    }

    // ------------------------------------------------------------------ learned on this car

    /**
     * Per car profile (set by the app): a database file in the same format with what was learned
     * on this car (protocol an ECU really answers, saved identifiers, fields, confirmed fields,
     * own DTC texts). It overlays the chosen database file; the bundled / imported files stay as they are.
     */
    var learnedFile: () -> File? = { null }
    private var base: DiagDb? = null
    private var learned: DiagDb = DiagDb.EMPTY
    /** Set by the app: this car's sequences file. */
    var sequencesFile: () -> File? = { null }
    private var seqJob: Job? = null

    // after every property above (select() uses them)
    init { refreshFiles(); select(prefs.getString("file", null) ?: "generic.txt") }

    private fun loadLearned(): DiagDb {
        val f = learnedFile() ?: return DiagDb.EMPTY
        if (!f.exists()) return DiagDb.EMPTY
        return try { DiagDb.parse(f.readText()) } catch (e: Exception) {
            link.say("Diag: learned file ${f.name} not readable (${e.message}), ignored"); DiagDb.EMPTY
        }
    }

    private fun learnedInfo() = if (learned.isEmpty) "nothing learned yet" else listOfNotNull(
        learned.ecus.size.takeIf { it > 0 }?.let { "$it ECU protocols" }, (learned.dids.size + learned.kwpIds.size).takeIf { it > 0 }?.let { "$it identifiers" },
        learned.fields.size.takeIf { it > 0 }?.let { "$it fields" }, learned.dtcs.size.takeIf { it > 0 }?.let { "$it DTC texts" }).joinToString(", ")

    /** Changes the learned database, saves it and rebuilds the merged one (DTC texts shown update too). */
    private fun learn(what: String, change: (DiagDb) -> DiagDb) {
        val f = learnedFile() ?: return _st.update { it.copy(message = "no car profile") }
        learned = change(learned)
        f.parentFile?.mkdirs()
        f.writeText(learned.dump("Learned on this car by OBD Dash (tablet); overlays the chosen database file.\nSame format as docs/diag_db.md."))
        val merged = base?.let { DiagDb.merge(it, learned) }
        _st.update { s ->
            val ecuOf = { n: String -> merged?.ecus?.firstOrNull { it.name == n } }
            fun retext(l: List<EcuDtc>?, ecu: Ecu?) = if (ecu == null || merged == null) l else
                l?.map { d -> DtcFormat.parse(d.code)?.let { c -> d.copy(text = merged.dtcText(ecu, c) ?: d.text) } ?: d }
            s.copy(db = merged, learnedInfo = learnedInfo(), message = "learned: $what",
                dtcs = retext(s.dtcs, s.ecu?.let(ecuOf)),
                scan = s.scan.mapValues { (n, v) -> v.copy(dtcs = retext(v.dtcs, ecuOf(n))) })
        }
        link.say("Diag: learned on this car: $what")
    }

    private fun clean(s: String) = s.replace('|', '/').replace('#', ' ').trim()

    /** Read data: save the open request (22 hh ll -> [did], 1A ll -> [kwp_id]) with a name and how to decode it. */
    fun learnId(name: String, type: String, scale: Double, offset: Double, unit: String) {
        val ecu = _st.value.ecu ?: return
        val r = _st.value.read?.let { Hex.parse(it.request) } ?: return
        val sid = r[0].toInt() and 0xFF
        val d = when {
            sid == 0x22 && r.size == 3 -> DataId(ecu, ((r[1].toInt() and 0xFF) shl 8) or (r[2].toInt() and 0xFF), clean(name), type, scale, offset, clean(unit))
            sid == 0x1A && r.size == 2 -> DataId(ecu, r[1].toInt() and 0xFF, clean(name), type, scale, offset, clean(unit))
            else -> return
        }
        learn("${Hex.of(r)} = ${d.name}") { l ->
            if (sid == 0x22) DiagDb(l.ecus, listOf(d) + l.dids.filterNot { it.ecu == ecu && it.id == d.id }, l.kwpIds, l.fields, l.dtcs, l.sources)
            else DiagDb(l.ecus, l.dids, listOf(d) + l.kwpIds.filterNot { it.ecu == ecu && it.id == d.id }, l.fields, l.dtcs, l.sources)
        }
    }

    /** Read data: a value inside the open block (21 ll / 22 hh ll): [byte] offset after the echo, [bytes] long. */
    fun learnField(name: String, byte: Int, bytes: Int, signed: Boolean, le: Boolean, scale: Double, offset: Double, unit: String) {
        val ecu = _st.value.ecu ?: return
        val r = _st.value.read?.let { Hex.parse(it.request) }?.map { it.toInt() and 0xFF } ?: return
        if (!((r.size == 2 && r[0] == 0x21) || (r.size == 3 && r[0] == 0x22))) return
        val f = Field(ecu, r, clean(name), byte * 8, bytes * 8, le, signed, false, scale, offset, clean(unit))
        putField(f, "field ${f.name} in ${Hex.of(r)}")
    }

    /** An unverified field checked on this car: kept without the unverified mark. */
    fun confirmField(f: Field) = putField(f.copy(unverified = false), "${f.name} confirmed")

    private fun putField(f: Field, what: String) = learn(what) { l ->
        DiagDb(l.ecus, l.dids, l.kwpIds, listOf(f) + l.fields.filterNot { it.ecu.equals(f.ecu, true) && it.request == f.request && it.name.equals(f.name, true) },
            l.dtcs, l.sources)
    }

    /** Own text for a trouble code: [ecu] = ECU name, or "*" (OBD page codes). */
    fun learnDtcText(ecu: String, code: String, text: String) {
        val c = DtcFormat.parse(code) ?: return
        val t = DtcText(ecu, c, clean(text))
        learn("$code = ${t.text}") { l -> DiagDb(l.ecus, l.dids, l.kwpIds, l.fields,
            listOf(t) + l.dtcs.filterNot { it.ecu.equals(ecu, true) && it.code == c }, l.sources) }
    }

    /** Text for an OBD page code from the learned / chosen database (`*` entries). */
    fun obdDtcText(code: String): String? {
        val c = DtcFormat.parse(code) ?: return null
        return _st.value.db?.dtcs?.firstOrNull { it.ecu == "*" && it.code == c }?.text
    }

    /** Scan: an ECU answered over another protocol than the file says (e.g. a KWP-only engine ECU marked uds). */
    private fun learnProtocol(ecu: Ecu, p: Proto) {
        if (ecu.protocol == Proto.AUTO || ecu.protocol == p) return
        learn("${ecu.name} answers ${p.name}") { l ->
            DiagDb(listOf(ecu.copy(protocol = p)) + l.ecus.filterNot { it.name.equals(ecu.name, true) }, l.dids, l.kwpIds, l.fields, l.dtcs, l.sources)
        }
    }

    /** Car page: copy of the learned file into the logs folder (to share / open in the PC tool). */
    fun exportLearned(dir: File, name: String): String? {
        val f = learnedFile() ?: return null
        val s = sequencesFile()
        if (!f.exists() && s?.exists() != true) return null
        if (f.exists()) f.copyTo(File(dir, name), overwrite = true)
        if (s?.exists() == true) s.copyTo(File(dir, name.removeSuffix(".txt") + "_sequences.txt"), overwrite = true)
        return name
    }

    fun forgetLearned() {
        learnedFile()?.delete()
        sequencesFile()?.delete()
        select(_st.value.file)
        link.say("Diag: learned data of this car deleted")
    }

    /** Copies a picked file into the app (Import button). */
    fun import(uri: Uri) {
        val name = (uri.lastPathSegment ?: "import.txt").substringAfterLast('/').substringAfterLast(':')
            .let { if (it.endsWith(".txt")) it else "$it.txt" }
        try {
            val text = context.contentResolver.openInputStream(uri)!!.bufferedReader().readText()
            DiagDb.parse(text)                                   // refuse broken files
            File(userDir, name).writeText(text)
            refreshFiles(); select(name)
            link.say("Diag: imported $name")
        } catch (e: Exception) {
            _st.update { it.copy(message = "import failed: ${e.message}") }
        }
    }

    // ------------------------------------------------------------------ requests

    private fun ecuByName(n: String?) = _st.value.db?.ecus?.firstOrNull { it.name == n }

    /** One request to an ECU; waits out "response pending" (7F xx 78) by asking again. */
    private suspend fun ask(ecu: Ecu, req: ByteArray, timeoutMs: Long = 3000): Answer {
        val e = link.elm ?: return Answer(null, null, "adapter not connected")
        lastAsk = System.currentTimeMillis()
        repeat(12) {
            val r = try { e.request(ecu.tx, ecu.rx, Hex.of(req).replace(" ", ""), timeoutMs) }
                catch (ex: IOException) { return Answer(null, null, ex.message) }
            if (r.lines.any { it == "?" }) return Answer(null, null, "adapter refused the request")
            val p = CanText.messages(r.lines)["%03X".format(ecu.rx)] ?: return Answer(null, null, "no answer")
            val sid = req[0].toInt() and 0xFF
            if (p.size >= 3 && p[0] == 0x7F && p[1] == sid) {
                if (p[2] != 0x78) return Answer(null, p[2], null)
                delay(300); return@repeat
            }
            if (p.isNotEmpty() && p[0] == sid + 0x40) return Answer(ByteArray(p.size) { p[it].toByte() }, null, null)
            return Answer(null, null, "unexpected answer ${Hex.of(p.toList())}")
        }
        return Answer(null, 0x78, "still pending after ~4 s")
    }

    private fun job(name: String, block: suspend () -> Unit) {
        if (_st.value.busy.isNotEmpty()) return
        if (link.elm == null) { _st.update { it.copy(message = "connect the adapter first (Adapter page)") }; return }
        if (_st.value.db == null) { _st.update { it.copy(message = "no database: ${_st.value.dbError}") }; return }
        _st.update { it.copy(busy = name, message = "") }
        busyJob = scope.launch {
            try { block() } finally { _st.update { it.copy(busy = "") } }
        }
    }

    fun cancel() { busyJob?.cancel(); stopLive() }

    private fun usesKwp(ecu: Ecu): Boolean =
        _st.value.scan[ecu.name]?.proto?.let { it == Proto.KWP } ?: (ecu.protocol == Proto.KWP)

    // ------------------------------------------------------------------ scan

    /** 3E 00 (UDS) then 10 81 (KWP) to every ECU of the file; with [dtcs] also reads each answering ECU's DTCs. */
    fun scan(dtcs: Boolean) = job(if (dtcs) "scan + DTCs" else "scanning") {
        val db = _st.value.db!!
        _st.update { it.copy(scan = db.ecus.associate { e -> e.name to EcuScan() }) }
        for ((i, ecu) in db.ecus.withIndex()) {
            setScan(ecu.name) { it.copy(seen = Seen.ASKING) }
            _st.update { it.copy(busy = "scanning ${i + 1}/${db.ecus.size}: ${ecu.name}") }
            var seen = Seen.NO; var proto: Proto? = null; var nrc: Int? = null
            if (ecu.protocol != Proto.KWP) {
                val a = ask(ecu, byteArrayOf(0x3E, 0x00), 1500)
                if (a.present) { seen = Seen.YES; proto = Proto.UDS; nrc = a.nrc }
                else if (a.error != null && a.error != "no answer") seen = Seen.ERROR
            }
            val k = ask(ecu, byteArrayOf(0x10, 0x81.toByte()), 1500)
            val kwpSession = k.positive && k.data!!.size >= 2 && (k.data[1].toInt() and 0xFF) == 0x81
            if (kwpSession || (seen != Seen.YES && ecu.protocol == Proto.KWP && k.present)) {
                seen = Seen.YES; proto = Proto.KWP; nrc = k.nrc
            } else if (seen != Seen.YES && k.present) {
                seen = Seen.YES; proto = if (k.positive) Proto.UDS else null; nrc = k.nrc
            }
            setScan(ecu.name) { it.copy(seen = seen, proto = proto, nrc = nrc) }
            if (seen == Seen.YES && proto != null) learnProtocol(ecu, proto)
            if (dtcs && seen == Seen.YES) {
                val (l, err) = readDtcs(ecu)
                setScan(ecu.name) { it.copy(dtcs = l, dtcError = err) }
            }
        }
        val n = _st.value.scan.values.count { it.seen == Seen.YES }
        _st.update { it.copy(message = "$n of ${db.ecus.size} ECUs answered") }
        link.say("Diag: scan ${_st.value.file}: $n of ${db.ecus.size} ECUs answered")
    }

    private fun setScan(name: String, f: (EcuScan) -> EcuScan) =
        _st.update { s -> s.copy(scan = s.scan + (name to f(s.scan[name] ?: EcuScan()))) }

    // ------------------------------------------------------------------ ECU page

    fun openEcu(name: String?) {
        stopLive()
        if (name != _st.value.ecu) stopSession()
        _st.update { it.copy(ecu = name, ident = emptyList(), dtcs = null, dtcMsg = "", read = null, message = "") }
    }

    fun identify() = job("identification") {
        val ecu = ecuByName(_st.value.ecu) ?: return@job
        val db = _st.value.db!!
        val out = ArrayList<Pair<String, String>>()
        val ids = if (usesKwp(ecu)) db.kwpIdsFor(ecu) else db.identDids(ecu)
        if (ids.isEmpty()) {
            _st.update { it.copy(message = if (usesKwp(ecu)) "no [kwp_id] entries for this ECU in ${it.file}" else "no F1xx DIDs in ${it.file}") }
            return@job
        }
        for (d in ids) {
            val req = if (usesKwp(ecu)) byteArrayOf(0x1A, d.id.toByte()) else byteArrayOf(0x22, (d.id shr 8).toByte(), d.id.toByte())
            val a = ask(ecu, req)
            out += d.name to (if (a.positive) d.decode(a.data!!.copyOfRange(req.size, a.data.size)) else a.describe())
            _st.update { it.copy(ident = out.toList()) }
        }
    }

    fun readDtcsJob() = job("reading DTCs") {
        val ecu = ecuByName(_st.value.ecu) ?: return@job
        val (l, err) = readDtcs(ecu)
        _st.update { it.copy(dtcs = l, dtcMsg = err ?: if (l!!.isEmpty()) "no trouble codes" else "${l.size} code(s)") }
        setScan(ecu.name) { it.copy(dtcs = l, dtcError = err) }
    }

    /** 19 02 FF (UDS) or the ECU's KWP request (default 18 00 FF 00). */
    private suspend fun readDtcs(ecu: Ecu): Pair<List<EcuDtc>?, String?> {
        val db = _st.value.db!!
        if (usesKwp(ecu)) {
            val a = ask(ecu, ecu.kwpDtcReq)
            val d = a.data ?: return null to "KWP DTC request: ${a.describe()}"
            val p = d.map { it.toInt() and 0xFF }
            val n = p.getOrElse(1) { -1 }
            if (n < 0 || p.size != 2 + 3 * n) return null to "malformed KWP DTC answer (${p.size} bytes)"
            return (0 until n).map { i ->
                val b = 2 + 3 * i
                val code = (p[b] shl 16) or (p[b + 1] shl 8)
                EcuDtc(DtcFormat.format(code), db.dtcText(ecu, code) ?: "", p[b + 2], kwpStatus(p[b + 2]))
            } to null
        }
        val a = ask(ecu, byteArrayOf(0x19, 0x02, 0xFF.toByte()))
        val d = a.data ?: return null to a.describe()
        val p = d.map { it.toInt() and 0xFF }
        return (0 until (p.size - 3) / 4).map { i ->
            val b = 3 + 4 * i
            val code = (p[b] shl 16) or (p[b + 1] shl 8) or p[b + 2]
            EcuDtc(DtcFormat.format(code), db.dtcText(ecu, code) ?: "", p[b + 3], udsStatus(p[b + 3]))
        } to null
    }

    fun clearDtcs() = job("clearing DTCs") {
        val ecu = ecuByName(_st.value.ecu) ?: return@job
        val req = if (usesKwp(ecu)) byteArrayOf(0x14, 0xFF.toByte(), 0x00) else byteArrayOf(0x14, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val a = ask(ecu, req, 8000)
        link.say("Diag: clear ${ecu.name}: ${a.describe()}")
        val (l, err) = readDtcs(ecu)
        _st.update { it.copy(dtcs = l, dtcMsg = (if (a.positive) "cleared" else "clear: ${a.describe()}") +
            ", read again: " + (err ?: if (l!!.isEmpty()) "no trouble codes" else "${l.size} code(s)")) }
    }

    // ------------------------------------------------------------------ read data

    /**
     * What the Read data field means, as on the dash: 4 hex digits = 22 DID, 2 hex digits =
     * 21 local ID (KWP), with spaces = the whole request. null = not allowed / not hex.
     */
    fun requestFor(input: String): ByteArray? {
        val t = input.trim()
        val r = when {
            t.contains(' ') -> Hex.parse(t)
            t.length == 4 -> Hex.parse("22$t")
            t.length == 2 -> Hex.parse("21$t")
            else -> Hex.parse(t)
        } ?: return null
        return r.takeIf { it.size <= 7 && readRequestOk(it) }
    }

    fun read(req: ByteArray) {
        stopLive()
        job("reading") { readOnce(req) }
    }

    fun live(req: ByteArray) {
        stopLive()
        if (link.elm == null) { _st.update { it.copy(message = "connect the adapter first (Adapter page)") }; return }
        _st.update { it.copy(live = true) }
        liveJob = scope.launch {
            while (isActive) {
                val t = System.currentTimeMillis()
                readOnce(req)
                delay(maxOf(50L, 500 - (System.currentTimeMillis() - t)))
            }
        }
    }

    fun stopLive() {
        liveJob?.cancel(); liveJob = null
        seqJob?.cancel(); seqJob = null
        _st.update { it.copy(live = false, seqRun = it.seqRun?.copy(running = false)) }
    }

    // ------------------------------------------------------------------ read sequences (per car)


    private fun loadSequences(): List<Sequence> {
        val f = sequencesFile() ?: return emptyList()
        if (!f.exists()) return emptyList()
        return try { Sequences.parse(f.readText()) } catch (e: Exception) {
            link.say("Diag: sequences file ${f.name} not readable (${e.message}), ignored"); emptyList()
        }
    }

    private fun storeSequences(l: List<Sequence>) {
        val f = sequencesFile() ?: return _st.update { it.copy(message = "no car profile") }
        f.parentFile?.mkdirs(); f.writeText(Sequences.dump(l))
        _st.update { it.copy(sequences = l) }
    }

    /**
     * Saves [s] (replaces the one of the same ECU named [replace] or [s].name). [lines]: one
     * request per line ("22 F1 90 | label"; the Read data shortcuts F190 / 01 work too).
     * Returns an error text, or null when saved.
     */
    fun saveSequence(name: String, ecu: String, repeatS: Int, lines: String, replace: String? = null): String? {
        if (name.isBlank()) return "a name is needed"
        val steps = ArrayList<SeqStep>()
        for ((i, l) in lines.lines().withIndex()) {
            val t = l.substringBefore('#').trim(); if (t.isEmpty()) continue
            val req = t.substringBefore('|').trim(); val label = t.substringAfter('|', "").trim()
            val r = requestFor(req.uppercase()) ?: return "line ${i + 1}: '$req' is not a read request"
            steps += SeqStep(r, Sequences.clean(label))
        }
        if (steps.isEmpty()) return "no requests"
        val s = Sequence(Sequences.clean(name), ecu, repeatS.coerceIn(0, 3600), steps)
        val old = _st.value.sequences.filterNot { it.ecu == ecu && (it.name.equals(replace ?: s.name, true) || it.name.equals(s.name, true)) }
        storeSequences(old + s)
        link.say("Diag: sequence '${s.name}' saved for $ecu (${steps.size} requests)")
        return null
    }

    fun deleteSequence(s: Sequence) {
        storeSequences(_st.value.sequences.filterNot { it.ecu == s.ecu && it.name == s.name })
        if (_st.value.seqRun?.name == s.name) _st.update { it.copy(seqRun = null) }
    }

    /** Runs the steps in order on the open ECU; repeats every [Sequence.repeatS] s until stopped (session steps only in round 1). */
    fun runSequence(s: Sequence) {
        stopLive()
        val ecu = ecuByName(s.ecu) ?: return _st.update { it.copy(message = "ECU ${s.ecu} is not in this database") }
        if (link.elm == null) return _st.update { it.copy(message = "connect the adapter first (Adapter page)") }
        link.say("Diag: sequence '${s.name}' on ${s.ecu}" + if (s.repeatS > 0) " (every ${s.repeatS} s)" else "")
        seqJob = scope.launch {
            var round = 0
            try {
                do {
                    val t0 = System.currentTimeMillis(); round++
                    // the previous round stays on screen, each step is replaced when its answer comes
                    val res = ArrayList(_st.value.seqRun?.takeIf { round > 1 && it.name == s.name && it.results.size == s.steps.size }?.results
                        ?: emptyList())
                    for ((i, st) in s.steps.withIndex()) {
                        if (round > 1 && st.request[0] == 0x10.toByte()) continue            // session already open
                        val a = askTracked(ecu, st.request)
                        val x = SeqResult(Hex.of(st.request), st.label, a.positive, a.describe(), decode(ecu, st.request, a))
                        if (i < res.size) res[i] = x else res += x
                        _st.update { it.copy(seqRun = SeqRun(s.name, s.ecu, res.toList(), true, round, System.currentTimeMillis())) }
                    }
                    if (round == 1) link.say("Diag: sequence '${s.name}': ${res.count { it.ok }} of ${res.size} answered")
                    if (s.repeatS > 0) delay(maxOf(100L, s.repeatS * 1000L - (System.currentTimeMillis() - t0)))
                } while (s.repeatS > 0 && isActive)
            } finally {
                _st.update { it.copy(seqRun = it.seqRun?.copy(running = false)) }
            }
        }
    }

    /** Readable lines for an answer: fields of the block, the identifier from the database, or text. */
    private fun decode(ecu: Ecu, req: ByteArray, a: Answer): List<String> {
        val d = a.data ?: return emptyList()
        val sid = req[0].toInt() and 0xFF
        val head = when (sid) { 0x22 -> 3; 0x21, 0x1A, 0x09, 0x01 -> 2; 0x19 -> 2; else -> 1 }.coerceAtMost(req.size)
        val bytes = if (d.size >= head) d.copyOfRange(head, d.size) else ByteArray(0)
        val db = _st.value.db ?: return emptyList()
        val out = ArrayList<String>()
        val r = req.map { it.toInt() and 0xFF }
        for (f in db.fieldsFor(ecu, r)) out += "${if (f.unverified) "? " else ""}${f.name} = ${f.format(bytes)}"
        if (sid == 0x22 && req.size == 3) db.didsFor(ecu).firstOrNull { it.id == (r[1] shl 8 or r[2]) }?.let { out += "${it.name} = ${it.decode(bytes)}" }
        if (sid == 0x1A && req.size == 2) db.kwpIdsFor(ecu).firstOrNull { it.id == r[1] }?.let { out += "${it.name} = ${it.decode(bytes)}" }
        if (out.isEmpty() && bytes.isNotEmpty() && bytes.all { (it.toInt() and 0xFF) in 0x20..0x7E || it == 0.toByte() })
            out += "text: " + String(bytes, Charsets.ISO_8859_1).trimEnd(' ', '\u0000')
        return out
    }

    /** Text of the last run, for a saved report. */
    fun sequenceReport(adapter: String): String {
        val r = _st.value.seqRun ?: return ""
        val b = header("sequence ${r.name} (${r.ecu})", adapter)
        b.append("Round ${r.round}, ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(r.timeMs))}\n\n")
        for (x in r.results) {
            b.append("${x.request}${if (x.label.isNotEmpty()) "  (${x.label})" else ""}\n  -> ${x.answer}\n")
            for (l in x.lines) b.append("     $l\n")
        }
        return b.toString()
    }

    /** ask() + session tracking (10 03 starts the keepalive, 10 01 / 10 81 ends it). */
    private suspend fun askTracked(ecu: Ecu, req: ByteArray): Answer {
        val a = ask(ecu, req)
        if (req.size == 2 && req[0] == 0x10.toByte() && a.positive) {
            if (req[1] == 0x01.toByte() || req[1] == 0x81.toByte()) stopSession() else startSession(ecu, req[1].toInt() and 0xFF)
        }
        return a
    }

    private suspend fun readOnce(req: ByteArray) {
        val ecu = ecuByName(_st.value.ecu) ?: return
        val a = askTracked(ecu, req)
        val head = when (req[0].toInt() and 0xFF) { 0x22 -> 3; 0x21, 0x1A, 0x09, 0x01 -> 2; 0x19 -> 2; else -> 1 }
            .coerceAtMost(req.size)
        val bytes = a.data?.let { if (it.size >= head) it.copyOfRange(head, it.size) else ByteArray(0) } ?: ByteArray(0)
        val prev = _st.value.read?.takeIf { it.request == Hex.of(req) }
        val now = HashSet<Int>(); val before = HashSet(prev?.changedBefore ?: emptySet()) + (prev?.changedNow ?: emptySet())
        if (prev != null && a.positive && prev.answer.positive) {
            for (i in bytes.indices) if (i >= prev.bytes.size || bytes[i] != prev.bytes[i]) now += i
        }
        _st.update { it.copy(read = ReadResult(Hex.of(req), a, head, bytes, now, before - now,
            (prev?.count ?: 0) + 1, System.currentTimeMillis())) }
    }

    /**
     * A non-default session (10 03) falls back after ~5 s without a request (S3): send
     * 3E 80 (no answer wanted) every 2 s while nothing else goes out, as the dash's comsm.
     * Ends on 10 01, another ECU, a lost adapter, or 10 min without a request.
     */
    private fun startSession(ecu: Ecu, type: Int) {
        stopSession()
        _st.update { it.copy(session = "session %02X open on ${ecu.name} (tester present every 2 s)".format(type)) }
        link.say("Diag: session %02X on ${ecu.name}, keepalive on".format(type))
        keepJob = scope.launch {
            val since = System.currentTimeMillis()
            while (isActive) {
                delay(500)
                val e = link.elm ?: break
                val now = System.currentTimeMillis()
                if (now - maxOf(lastAsk, since) > 10 * 60_000L) { link.say("Diag: session keepalive ended (10 min idle)"); break }
                if (now - lastAsk >= 2000 && _st.value.busy.isEmpty() && !_st.value.live) {
                    try { e.request(ecu.tx, ecu.rx, "3E80", 600) } catch (_: IOException) { if (e.closed) break }
                    lastAsk = System.currentTimeMillis()
                }
            }
            _st.update { it.copy(session = "") }
        }
    }

    private fun stopSession() {
        keepJob?.cancel(); keepJob = null
        _st.update { it.copy(session = "") }
    }

    private fun dtcLines(b: StringBuilder, l: List<EcuDtc>?, err: String?) {
        when {
            err != null -> b.append("  DTCs: $err\n")
            l == null -> b.append("  DTCs: not read\n")
            l.isEmpty() -> b.append("  no trouble codes\n")
            else -> for (d in l) b.append("  %-10s status %02X: %-34s %s\n".format(d.code, d.status, d.statusText.joinToString(", "),
                d.text.ifEmpty { "(no text in the database)" }))
        }
    }

    private fun header(title: String, adapter: String) = StringBuilder("OBD Dash tablet - $title\n" +
        "Date: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())}\n" +
        "Database: ${_st.value.file}\nAdapter: $adapter\n\n")

    /** dtc_scan_<date>.txt: every ECU of the last scan, state + DTCs (the dash's Save report). */
    fun scanReport(adapter: String): String {
        val b = header("ECU scan", adapter)
        for (e in _st.value.db?.ecus ?: emptyList()) {
            val s = _st.value.scan[e.name] ?: EcuScan()
            b.append("%s (%03X / %03X): %s\n".format(e.name, e.tx, e.rx, when (s.seen) {
                Seen.YES -> "answers" + (s.proto?.let { " ($it)" } ?: "") + (s.nrc?.let { " NRC %02X".format(it) } ?: "")
                Seen.NO -> "no answer"; Seen.ERROR -> "error"; else -> "not scanned" }))
            if (s.seen == Seen.YES) dtcLines(b, s.dtcs, s.dtcError)
        }
        return b.toString()
    }

    /** dtc_<ECU>_<date>.txt: identification + DTCs of the open ECU. */
    fun ecuReport(adapter: String): String {
        val st = _st.value
        val e = ecuByName(st.ecu) ?: return ""
        val b = header("${e.name} (%03X / %03X)".format(e.tx, e.rx), adapter)
        if (st.ident.isNotEmpty()) { b.append("Identification:\n"); for ((n, v) in st.ident) b.append("  %-28s %s\n".format(n, v)); b.append("\n") }
        b.append("Trouble codes:\n"); dtcLines(b, st.dtcs, if (st.dtcs == null && st.dtcMsg.isNotEmpty()) st.dtcMsg else null)
        return b.toString()
    }

    /** One block of fields (DPF page): data after the echoed request, or an error text. */
    suspend fun readBlock(ecuName: String, request: List<Int>): Pair<ByteArray?, String?> {
        val ecu = ecuByName(ecuName) ?: return null to "ECU $ecuName not in ${_st.value.file}"
        val a = ask(ecu, ByteArray(request.size) { request[it].toByte() }, 1500)
        val d = a.data ?: return null to (a.error ?: a.nrc?.let { "NRC %02X".format(it) } ?: "no answer")
        return d.copyOfRange(minOf(request.size, d.size), d.size) to null
    }

    fun fieldsOf(req: ByteArray): List<Field> {
        val ecu = ecuByName(_st.value.ecu) ?: return emptyList()
        return _st.value.db?.fieldsFor(ecu, req.map { it.toInt() and 0xFF }) ?: emptyList()
    }

    companion object {
        /** ISO 14229 status bits that matter to a reader, as on the dash. */
        fun udsStatus(st: Int): List<String> {
            val l = ArrayList<String>()
            if (st and 0x01 != 0) l += "failed now"
            if (st and 0x08 != 0) l += "confirmed"
            if (st and 0x04 != 0) l += "pending"
            if (st and 0x80 != 0) l += "MIL on"
            if (l.isEmpty()) l += "stored"
            return l
        }

        /** ISO 14230 (KWP 18) status: bit 7 MIL, bits 6-5 storage state. */
        fun kwpStatus(st: Int): List<String> {
            val l = ArrayList<String>()
            when ((st shr 5) and 3) {
                3 -> l += "present"; 2 -> l += "maturing"; 1 -> l += "stored"; else -> {}
            }
            if (st and 0x80 != 0) l += "MIL on"
            if (l.isEmpty()) l += "stored"
            return l
        }
    }
}
