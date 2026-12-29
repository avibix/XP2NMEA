package com.nmea

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.LocationListener
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.SystemClock

// Activity-owned, main-thread only. No path from receiver callbacks to Session or Gps.
internal class ReceiverMonitor(private val context: Context) {
    private val manager = context.getSystemService(LocationManager::class.java)!!
    private var listening: Listeners? = null
    private var message = "Off"
    private var statusTime: Long? = null
    private var nmeaTime: Long? = null
    private var locationTime: Long? = null
    private var source = MISSING
    private var satellites = MISSING
    private var sentence = MISSING
    private var count = 0L
    private var lastMock = ""
    private var lastSignals = ""
    private val history = ArrayDeque<String>()
    val active get() = listening != null

    private fun event(text: String) {
        if (history.size >= 8) history.removeFirst()
        val now = java.time.LocalTime.now()
        history.addLast(format("%02d:%02d:%02d  %s", now.hour, now.minute, now.second, text))
    }

    // A separate instance per start prevents queued events from a previous run.
    private inner class Listeners : GnssStatus.Callback() {
        override fun onStarted() {
            if (listening === this) event("GNSS started")
        }

        override fun onStopped() {
            if (listening !== this) return
            statusTime = null
            satellites = MISSING
            event("GNSS stopped")
        }

        override fun onSatelliteStatusChanged(status: GnssStatus) {
            if (listening !== this) return
            val used = (0 until status.satelliteCount).count { status.usedInFix(it) }
            satellites = "$used / ${status.satelliteCount}"
            statusTime = SystemClock.elapsedRealtime()
        }

        val nmea = OnNmeaMessageListener { line, _ ->
            if (listening === this) {
                // Keep only the sentence identifier, never hardware coordinates.
                sentence = line.take(16).substringBefore(',').substringBefore('*').trim()
                nmeaTime = SystemClock.elapsedRealtime()
                count++
            }
        }

        val location = LocationListener { value ->
            if (listening === this) {
                source = if (value.isMock) "Mock" else "Not mock"
                locationTime = SystemClock.elapsedRealtime()
            }
        }
    }

    fun start() {
        if (active) return
        if (context.checkSelfPermission(ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            message = "Precise location required"
            return
        }
        val callbacks = Listeners()
        listening = callbacks
        count = 0
        sentence = MISSING
        lastMock = ""
        lastSignals = ""
        history.clear()
        try {
            val executor = context.mainExecutor
            val gnss = manager.registerGnssStatusCallback(executor, callbacks)
            val nmea = manager.addNmeaListener(executor, callbacks.nmea)
            // A status listener alone does not request GPS fixes. Observe whether
            // Android actually delivers mock locations before and after Connect.
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, executor, callbacks.location)
            message = "Listening"
            if (!gnss) event("GNSS registration failed")
            if (!nmea) event("NMEA registration failed")
            if (!manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) event("GPS disabled in Android")
        } catch (_: SecurityException) {
            stop("Location denied")
        } catch (_: RuntimeException) {
            stop("GPS unavailable")
        }
    }

    fun stop(reason: String = "Off") {
        val callbacks = listening ?: return
        listening = null
        runCatching { manager.removeUpdates(callbacks.location) }
        runCatching { manager.removeNmeaListener(callbacks.nmea) }
        runCatching { manager.unregisterGnssStatusCallback(callbacks) }
        message = reason
        locationTime = null
        statusTime = null
        nmeaTime = null
        source = MISSING
        satellites = MISSING
        sentence = MISSING
    }

    fun observe(mock: String) {
        if (!active) return
        if (!context.granted(ACCESS_FINE_LOCATION)) return stop("Permission revoked")
        val now = SystemClock.elapsedRealtime()
        fun receiving(time: Long?) = if (time != null && now - time < 5000) "live" else "silent"
        val signals = "GNSS ${receiving(statusTime)} · NMEA ${receiving(nmeaTime)}"
        if (signals != lastSignals) {
            lastSignals = signals
            event(signals)
        }
        if (mock != lastMock) {
            lastMock = mock
            event("XP2NMEA: $mock · NMEA $count")
        }
    }

    fun rows(): List<String> {
        val now = SystemClock.elapsedRealtime()
        fun since(time: Long?) = age(time?.let { now - it })
        fun fresh(time: Long?, value: String) = if (time != null && now - time < 5000) value else MISSING
        return listOf(message, fresh(locationTime, source), since(locationTime),
            fresh(statusTime, satellites), since(statusTime), count.toString(),
            fresh(nmeaTime, sentence), since(nmeaTime))
    }

    fun events() = history.asReversed().joinToString("\n\n")
}
