package io.obddash.tablet

import android.app.Application
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val MAKE_DB = mapOf("Volkswagen" to "vw", "Mercedes-Benz" to "mercedes", "Skoda" to "vw", "Seat" to "vw", "Audi" to "vw")

class ObdDashApp : Application() {
    lateinit var link: Link
        private set
    lateinit var obd: io.obddash.tablet.obd.Obd
        private set
    lateinit var dtcs: io.obddash.tablet.obd.Dtcs
        private set
    lateinit var diag: io.obddash.tablet.diag.Diag
        private set
    lateinit var dash: io.obddash.tablet.dash.Dash
        private set
    lateinit var logger: io.obddash.tablet.logs.Logger
        private set
    lateinit var dpf: io.obddash.tablet.dpf.Dpf
        private set
    lateinit var gps: io.obddash.tablet.logs.Gps
        private set
    lateinit var profiles: io.obddash.tablet.profile.Profiles
        private set

    override fun onCreate() {
        super.onCreate()
        link = Link(this)
        profiles = io.obddash.tablet.profile.Profiles(this, link)       // before the components read their settings
        obd = io.obddash.tablet.obd.Obd(this, link)
        dtcs = io.obddash.tablet.obd.Dtcs(this, link)
        diag = io.obddash.tablet.diag.Diag(this, link)
        dash = io.obddash.tablet.dash.Dash(this, link)
        gps = io.obddash.tablet.logs.Gps(this, link)
        logger = io.obddash.tablet.logs.Logger(this, link, obd, gps)
        dpf = io.obddash.tablet.dpf.Dpf(this, link, obd, diag)
        logger.tag = { profiles.state.value.active?.slug?.let { "_$it" } ?: "" }
        profiles.onNewCar = { make ->                                  // e.g. Hyundai -> hyundai.txt, Volkswagen -> vw.txt
            val names = listOf(make, make.substringBefore(' '), make.substringBefore('-'), MAKE_DB[make] ?: "").filter { it.isNotEmpty() }
                .map { it.lowercase() + ".txt" }
            names.firstOrNull { it in diag.state.value.files }?.let { diag.select(it); link.say("Diag database for $make: $it") }
        }
        diag.learnedFile = { profiles.learnedFile() }
        diag.sequencesFile = { profiles.sequencesFile() }
        diag.reloadProfile()                                            // with this car's learned data
        dtcs.extraText = { diag.obdDtcText(it) }
        profiles.busy = { obd.running.value || dash.state.value.running || dpf.state.value.running }
        profiles.reload = {
            obd.stop(); dash.stop(); dpf.stop(); diag.stopLive()
            link.reloadProfile(); obd.reloadProfile(); diag.reloadProfile(); dash.reloadProfile(); dpf.reloadProfile()
        }
        // background running (RunService) while OBD polls or the Dash monitors
        val scope = kotlinx.coroutines.MainScope()
        scope.launch { obd.running.collect { if (it) dpf.stop() } }          // one poller on the adapter at a time
        // GPS receiver only while OBD polls and "GPS in logs" is on (battery); OBD Clear drops the positions too
        scope.launch { combine(obd.running, gps.state.map { it.enabled }.distinctUntilChanged()) { o, g -> o && g }
            .distinctUntilChanged().collect { gps.setActive(it) } }
        scope.launch { obd.recorded.collect { if (it == 0 && !obd.running.value) gps.clear() } }
        scope.launch {
            combine(obd.running, dash.state.map { it.running }.distinctUntilChanged(), logger.state.map { it.parFile.isNotEmpty() || it.canFile.isNotEmpty() }.distinctUntilChanged(),
                    dpf.state.map { it.running }.distinctUntilChanged(), gps.state.map { it.active }.distinctUntilChanged()) { o, d, l, f, g ->
                if (!o && !d && !f) null else listOfNotNull(if (o) "OBD polling" else null, if (d) "Dash monitor" else null, if (f) "DPF monitor" else null,
                    if (l) "logging to files" else null, if (g) "GPS" else null).joinToString(", ") + " (tap to open)"
            }.distinctUntilChanged().drop(1).collect { text ->              // drop(1): nothing runs at start
                RunService.update(this@ObdDashApp, text, location = gps.state.value.active)
                link.say(if (text == null) "background running: off" else "background running: on ($text)")
            }
        }
    }
}
