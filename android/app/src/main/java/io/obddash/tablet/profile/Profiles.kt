package io.obddash.tablet.profile

import android.content.Context
import android.content.SharedPreferences
import io.obddash.tablet.Link
import io.obddash.tablet.LinkState
import io.obddash.tablet.elm.Elm327
import io.obddash.tablet.obd.CanText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class Profile(
    val id: Int,
    val name: String,
    val make: String = "",
    val model: String = "",
    val year: String = "",
    val engine: String = "",
    val vin: String = "",
    val notes: String = "",
) {
    /** For file names: letters, digits, '-' only. */
    val slug get() = name.trim().replace(Regex("[^A-Za-z0-9-]+"), "-").trim('-').take(24).ifEmpty { "car$id" }
}

/** A VIN read at connect that needs an answer from the user. */
data class VinPrompt(val vin: String, val make: String?, val year: Int?, val currentHasOther: Boolean)

data class ProfilesState(val list: List<Profile> = emptyList(), val current: Int = 0, val message: String = "",
                         val autoVin: Boolean = true, val lastVin: String = "", val vinStatus: String = "",
                         val prompt: VinPrompt? = null) {
    val active get() = list.firstOrNull { it.id == current }
}

/**
 * Car profiles: each car keeps its own settings, swapped in as a whole when the profile changes.
 * The components keep reading their usual SharedPreferences files (the live settings = the
 * current profile); a switch saves those files into the old profile's copy ("p<id>_<group>")
 * and loads the new profile's copy into them, then the components re-read them ([reload]).
 * Per car: link (protocol setting, last protocol found), obd (selected PIDs, Tile / Dial / Graph),
 * diag (database file), dash (DBC, base IDs, tile layouts), dpf (field choices, last regen).
 * Global: adapter, logging switches, GPS, imported files.
 *
 * Recognition: once the protocol is found on a new adapter connection, the VIN (09 02) is read
 * once. A car with that VIN is switched to (when nothing runs); an unknown VIN raises a prompt:
 * save it to the current car, or a new profile for this car (make / year from the VIN).
 */
class Profiles(private val context: Context, private val link: Link) {
    private val prefs = context.getSharedPreferences("profiles", Context.MODE_PRIVATE)
    private val _st = MutableStateFlow(ProfilesState())
    val state: StateFlow<ProfilesState> = _st.asStateFlow()

    /** Set by the app: re-read the live settings after a switch (stops running jobs first). */
    var reload: () -> Unit = {}
    /** Set by the app: a new profile from a VIN (make known) picks its database. */
    var onNewCar: (make: String) -> Unit = {}
    /** Set by the app: OBD / Dash / DPF running (no automatic switch then). */
    var busy: () -> Boolean = { false }

    private val scope = MainScope()
    private var askedOn: Elm327? = null

    init {
        var ids = ids()
        if (ids.isEmpty()) {                       // first start: today's settings become profile 1
            ids = listOf(1)
            prefs.edit().putString("ids", "1").putInt("current", 1).putInt("next", 2).putString("name:1", "My car").apply()
        }
        _st.value = ProfilesState(ids.map { load(it) }, prefs.getInt("current", ids.first()), autoVin = prefs.getBoolean("autoVin", true))
        // VIN once per adapter connection, after the protocol is found
        scope.launch {
            combine(link.state, link.protocol) { s, _ -> s }.collect { s ->
                val e = link.elm
                if (s is LinkState.Ready && e != null && e.protocolFound && e !== askedOn && _st.value.autoVin) {
                    askedOn = e
                    recognise(e)
                }
                if (s !is LinkState.Ready) _st.update { it.copy(prompt = null) }
            }
        }
    }

    private fun ids() = prefs.getString("ids", "")!!.split(',').mapNotNull { it.toIntOrNull() }

    private fun load(id: Int) = Profile(id, prefs.getString("name:$id", "Car $id")!!, prefs.getString("make:$id", "")!!,
        prefs.getString("model:$id", "")!!, prefs.getString("year:$id", "")!!, prefs.getString("engine:$id", "")!!,
        prefs.getString("vin:$id", "")!!, prefs.getString("notes:$id", "")!!)

    private fun save(p: Profile) {
        prefs.edit().putString("name:${p.id}", p.name).putString("make:${p.id}", p.make).putString("model:${p.id}", p.model)
            .putString("year:${p.id}", p.year).putString("engine:${p.id}", p.engine).putString("vin:${p.id}", p.vin)
            .putString("notes:${p.id}", p.notes).apply()
    }

    private fun publish(message: String = "") {
        val ids = ids()
        _st.update { it.copy(list = ids.map { id -> load(id) }, current = prefs.getInt("current", ids.first()), message = message) }
    }

    // ------------------------------------------------------------------ VIN

    fun setAutoVin(on: Boolean) { prefs.edit().putBoolean("autoVin", on).apply(); _st.update { it.copy(autoVin = on) } }

    /** 09 02 -> VIN, null if the car does not answer it (older cars, ignition off). */
    suspend fun readVin(e: Elm327): String? {
        val r = e.request(0x7DF, 0, "0902", 5000)
        for ((_, p) in CanText.messages(r.lines, e.protocol)) Vin.fromPayload(p)?.let { return it }
        return null
    }

    /** Car page "Read VIN": into the current car's VIN field (and the same checks as at connect). */
    fun readVinNow() {
        val e = link.elm ?: return _st.update { it.copy(vinStatus = "connect the adapter first") }
        scope.launch { recognise(e) }
    }

    private suspend fun recognise(e: Elm327) {
        _st.update { it.copy(vinStatus = "reading VIN (09 02)...") }
        val vin = try { readVin(e) } catch (ex: Exception) {
            if (ex is CancellationException) throw ex
            _st.update { it.copy(vinStatus = "VIN: ${ex.message}") }; return
        }
        if (vin == null) {
            _st.update { it.copy(vinStatus = "the car gives no VIN (09 02 not answered): choose the car by hand") }
            link.say("VIN: not answered (09 02), car profile stays ${_st.value.active?.name}")
            return
        }
        val make = Vin.make(vin); val year = Vin.year(vin)
        link.say("VIN: $vin" + (make?.let { ", $it" } ?: "") + (year?.let { ", model year $it?" } ?: ""))
        _st.update { it.copy(lastVin = vin) }
        val cur = _st.value.active
        val match = _st.value.list.firstOrNull { it.vin.equals(vin, true) }
        when {
            match != null && match.id == cur?.id -> _st.update { it.copy(vinStatus = "VIN $vin = ${match.name}", prompt = null) }
            match != null && !busy() -> {
                switchTo(match.id)
                _st.update { it.copy(vinStatus = "car recognised by VIN: ${match.name}", prompt = null) }
            }
            match != null -> _st.update { it.copy(vinStatus = "VIN belongs to ${match.name}: stop OBD / Dash / DPF and switch on the Car page") }
            else -> _st.update { it.copy(vinStatus = "unknown VIN $vin", prompt = VinPrompt(vin, make, year, cur?.vin?.isNotEmpty() == true)) }
        }
    }

    /** Prompt answer: this VIN belongs to the current car. */
    fun vinToCurrent() {
        val pr = _st.value.prompt ?: return
        val cur = _st.value.active ?: return
        update(cur.copy(vin = pr.vin, make = cur.make.ifBlank { pr.make ?: "" }, year = cur.year.ifBlank { pr.year?.toString() ?: "" }))
        _st.update { it.copy(prompt = null, vinStatus = "VIN saved to ${cur.name}") }
        link.say("VIN ${pr.vin} saved to profile ${cur.name}")
    }

    /** Prompt answer: a new profile for this car (copy of the current settings, make / year from the VIN). */
    fun vinToNew(copyCurrent: Boolean = true) {
        val pr = _st.value.prompt ?: return
        if (busy()) return _st.update { it.copy(vinStatus = "stop OBD / Dash / DPF first") }
        val name = listOfNotNull(pr.make, pr.year?.toString()).joinToString(" ").ifEmpty { "Car ${pr.vin.takeLast(6)}" }
        val id = create(name, copyCurrent)
        update(load(id).copy(vin = pr.vin, make = pr.make ?: "", year = pr.year?.toString() ?: ""))
        pr.make?.let { onNewCar(it) }
        _st.update { it.copy(prompt = null, vinStatus = "new profile $name for VIN ${pr.vin}") }
    }

    fun dismissPrompt() = _st.update { it.copy(prompt = null) }

    fun note(text: String) = _st.update { it.copy(message = text) }

    /** The car's learned diagnostic data (overlays the chosen database file). */
    fun learnedFile(id: Int = prefs.getInt("current", _st.value.current)) = java.io.File(context.filesDir, "learned/car$id.txt")

    /** The car's saved read sequences. */
    fun sequencesFile(id: Int = prefs.getInt("current", _st.value.current)) = java.io.File(context.filesDir, "learned/car${id}_seq.txt")

    // ------------------------------------------------------------------ settings copies

    private fun live(group: String) = context.getSharedPreferences(group, Context.MODE_PRIVATE)
    private fun stored(id: Int, group: String) = context.getSharedPreferences("p${id}_$group", Context.MODE_PRIVATE)

    /** Copies the keys of [from] (only [keys] if given) into [to]; [to]'s matching keys are replaced. */
    private fun copy(from: SharedPreferences, to: SharedPreferences, keys: Set<String>? = null) {
        val e = to.edit()
        if (keys == null) e.clear() else keys.forEach { e.remove(it) }
        for ((k, v) in from.all) {
            if (keys != null && k !in keys) continue
            @Suppress("UNCHECKED_CAST")
            when (v) {
                is String -> e.putString(k, v)
                is Int -> e.putInt(k, v)
                is Long -> e.putLong(k, v)
                is Float -> e.putFloat(k, v)
                is Boolean -> e.putBoolean(k, v)
                is Set<*> -> e.putStringSet(k, v as Set<String>)
            }
        }
        e.commit()
    }

    private fun saveLive(id: Int) { for ((g, keys) in GROUPS) copy(live(g), stored(id, g), keys) }
    private fun loadLive(id: Int) { for ((g, keys) in GROUPS) copy(stored(id, g), live(g), keys) }

    // ------------------------------------------------------------------ actions

    fun switchTo(id: Int) {
        val cur = _st.value.current
        if (id == cur || id !in ids()) return
        saveLive(cur)
        loadLive(id)
        prefs.edit().putInt("current", id).commit()
        reload()
        publish("switched to ${load(id).name}")
        link.say("Profile: ${load(id).name}")
    }

    /** New profile: a copy of the current car's settings, or empty settings (defaults). Switches to it. */
    fun create(name: String, copyCurrent: Boolean): Int {
        val id = prefs.getInt("next", ids().max() + 1)
        val cur = _st.value.current
        saveLive(cur)
        for ((g, _) in GROUPS) {
            if (copyCurrent) copy(stored(cur, g), stored(id, g)) else stored(id, g).edit().clear().commit()
        }
        prefs.edit().putString("ids", (ids() + id).joinToString(",")).putInt("next", id + 1).commit()
        save(Profile(id, name.ifBlank { "Car $id" }))
        publish()
        switchTo(id)
        return id
    }

    fun update(p: Profile) { save(p); publish() }

    /** Deletes a profile that is not the current one. */
    fun delete(id: Int) {
        if (id == _st.value.current || id !in ids()) return
        val name = load(id).name
        prefs.edit().putString("ids", ids().filter { it != id }.joinToString(","))
            .remove("name:$id").remove("make:$id").remove("model:$id").remove("year:$id")
            .remove("engine:$id").remove("vin:$id").remove("notes:$id").commit()
        for ((g, _) in GROUPS) {
            stored(id, g).edit().clear().commit()
            context.deleteSharedPreferences("p${id}_$g")
        }
        learnedFile(id).delete()
        sequencesFile(id).delete()
        publish("deleted $name")
        link.say("Profile deleted: $name")
    }

    companion object {
        /** Settings files that belong to a car; null = the whole file, else only these keys. */
        val GROUPS: List<Pair<String, Set<String>?>> = listOf(
            "link" to setOf("proto", "lastProto"),
            "obd" to null,
            "diag" to setOf("file"),
            "dash" to null,
            "dpf" to null,
        )
    }
}
