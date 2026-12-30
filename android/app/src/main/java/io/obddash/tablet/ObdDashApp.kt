package io.obddash.tablet

import android.app.Application

class ObdDashApp : Application() {
    lateinit var link: Link
        private set

    override fun onCreate() {
        super.onCreate()
        link = Link(this)
    }
}
