package com.nmea

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.concurrent.thread

fun Context.hasNetworkPermission() = android.os.Build.VERSION.SDK_INT < 37 || granted(ACCESS_LOCAL_NETWORK)

fun Context.granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
val Context.preferences get() = getSharedPreferences("xp2nmea", Context.MODE_PRIVATE)

class StreamService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var owned: Session? = null
    private var lastText = ""
    private val notifications by lazy { getSystemService(NotificationManager::class.java)!! }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Simulator connection", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP || intent == null) {
            finishSession()
            return START_NOT_STICKY
        }
        if (owned != null) return START_NOT_STICKY
        val prefs = preferences
        val endpoint = Endpoint.parse(prefs.getString("ip", "").orEmpty(), prefs.getString("port", "10110").orEmpty())
        if (endpoint == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val app = applicationContext
        val session = Session(endpoint, prefs.getBoolean("retry", true),
            if (prefs.getBoolean("mock", true)) Gps(app, prefs.getBoolean("extended", true)) else null,
            { app.hasNetworkPermission() }, SystemClock::elapsedRealtime,
            relayPort = if (prefs.getBoolean("relay", false)) RELAY_PORT else null)
        owned = session
        current = session
        try {
            startForeground(ID, notification(session.status), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (_: SecurityException) {
            session.startFailed("Cannot start service. Try again with XP2NMEA open.")
            finishSession()
            return START_NOT_STICKY
        }
        handler.postDelayed(refresh, 500)
        thread(name = "XP2NMEA TCP") {
            try {
                session.run()
            } finally {
                handler.post { if (owned === session) finishSession() }
            }
        }
        return START_NOT_STICKY
    }

    private val refresh = object : Runnable {
        override fun run() {
            val state = owned?.status ?: return
            if (description(state) != lastText) notifications.notify(ID, notification(state))
            handler.postDelayed(this, 500)
        }
    }

    private fun description(state: Status): String {
        val relay = owned?.relayStatus
        val mode = when {
            relay != null -> "NMEA ${relay.summary} · GPS ${state.mock}"
            state.receiveOnly -> "Receive only · ${state.mock}"
            else -> "GPS ${state.mock.lowercase()}"
        }
        return "${state.phase.label}  ·  $mode"
    }

    private fun notification(state: Status): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, StreamService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        lastText = description(state)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.plane)
            .setContentTitle("XP2NMEA   ${state.endpoint}")
            .setContentText(lastText)
            .setStyle(Notification.BigTextStyle().bigText(lastText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun finishSession() {
        cleanup()
        stopSelf()
    }

    private fun cleanup() {
        handler.removeCallbacks(refresh)
        owned?.stop()
        owned = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "connection"
        private const val ID = 10110
        const val STOP = "com.nmea.STOP"
        // The Activity observes snapshots only. Keeping the last session preserves diagnostics.
        @Volatile var current: Session? = null
            private set
    }
}
