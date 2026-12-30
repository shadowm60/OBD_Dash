package io.obddash.tablet

import android.app.Application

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

    override fun onCreate() {
        super.onCreate()
        link = Link(this)
        obd = io.obddash.tablet.obd.Obd(this, link)
        dtcs = io.obddash.tablet.obd.Dtcs(this, link)
        diag = io.obddash.tablet.diag.Diag(this, link)
        dash = io.obddash.tablet.dash.Dash(this, link)
        logger = io.obddash.tablet.logs.Logger(this, link, obd)
    }
}
