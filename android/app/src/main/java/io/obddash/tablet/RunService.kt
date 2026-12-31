package io.obddash.tablet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps OBD polling / the Dash monitor and the log files running while the screen is off
 * or another app is in front: a foreground service (notification "OBD Dash: running")
 * plus a partial wake lock (CPU on, screen may sleep). Started while OBD or the Dash
 * monitor runs, stopped with them. The work itself stays in the app's objects
 * (Link / Obd / Dash / Logger); this only keeps the process alive and awake.
 */
class RunService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "running"
        val n = notification(text)
        try {
            // type location while GPS logs, so positions keep coming with the screen off
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (intent?.getBooleanExtra(EXTRA_LOCATION, false) == true) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, type)
            else startForeground(ID, n)
        } catch (e: Exception) {
            (application as ObdDashApp).link.say("background running refused by Android: ${e.message}")
            stopSelf(); return START_NOT_STICKY
        }
        if (wake == null) {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "obddash:run").apply { setReferenceCounted(false); acquire() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Running in the background", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("OBD Dash")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val ID = 1
        private const val CHANNEL = "run"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_LOCATION = "location"

        /** text = what runs ("OBD polling, logging"); null = stop the service. */
        fun update(context: Context, text: String?, location: Boolean = false) {
            val i = Intent(context, RunService::class.java)
            if (text == null) { context.stopService(i); return }
            i.putExtra(EXTRA_TEXT, text).putExtra(EXTRA_LOCATION, location)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            } catch (e: Exception) {
                (context.applicationContext as ObdDashApp).link.say("background running not possible: ${e.message}")
            }
        }
    }
}
