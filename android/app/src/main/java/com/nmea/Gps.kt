package com.nmea

import android.app.AppOpsManager
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.location.LocationManager.GPS_PROVIDER
import android.location.altitude.AltitudeConverter
import android.location.provider.ProviderProperties
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import java.io.IOException

fun Context.mockAllowed(): Boolean = try {
    getSystemService(AppOpsManager::class.java)!!.checkOpNoThrow(
        AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), packageName
    ) == AppOpsManager.MODE_ALLOWED
} catch (_: SecurityException) {
    false
}

fun Fix.location() = Location(GPS_PROVIDER).also { result ->
    result.time = System.currentTimeMillis()
    result.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    result.latitude = latitude
    result.longitude = longitude
    result.accuracy = 5f
    result.speed = speedMps.toFloat()
    track?.let { result.bearing = it.toFloat() }
    // Older GPS clients read the GGA satellites-in-use count from Location extras.
    satellites?.let { count ->
        result.extras = Bundle().apply { putInt("satellites", count) }
    }
    msl?.let { result.mslAltitudeMeters = it }
    ellipsoid?.let { result.altitude = it }
}

// Used only on the TCP worker. One converter caches Android's offline geoid tiles.
class GpsAltitude(private val context: Context) {
    private val converter = AltitudeConverter()

    fun resolve(fix: Fix): Fix {
        if (fix.msl == null || fix.separation != null) return fix

        // Android converts h to H = h - N. At the ellipsoid (h = 0), H is -N.
        // Use a separate probe so a failed lookup never publishes a zero altitude.
        val probe = Location(GPS_PROVIDER).apply {
            latitude = fix.latitude
            longitude = fix.longitude
            altitude = 0.0
        }
        try {
            converter.addMslAltitudeToLocation(context, probe)
        } catch (_: IOException) {
            return fix
        } catch (_: IllegalArgumentException) {
            return fix
        }
        if (!probe.hasMslAltitude() || !probe.mslAltitudeMeters.isFinite()) return fix
        return fix.copy(separation = -probe.mslAltitudeMeters)
    }
}

class Gps(private val context: Context) : GpsOutput {
    private val manager = context.getSystemService(LocationManager::class.java)!!
    private val altitude = GpsAltitude(context)
    private val properties = ProviderProperties.Builder()
        .setHasSatelliteRequirement(true)
        .setHasAltitudeSupport(true)
        .setHasSpeedSupport(true)
        .setHasBearingSupport(true)
        .setAccuracy(ProviderProperties.ACCURACY_FINE)
        .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
        .build()
    private var installed = false

    override fun authorized() = context.mockAllowed()

    override fun publish(value: Fix): Fix {
        if (!authorized()) throw SecurityException()
        val resolved = altitude.resolve(value)
        if (!installed) {
            manager.addTestProvider(GPS_PROVIDER, properties)
            installed = true
            manager.setTestProviderEnabled(GPS_PROVIDER, true)
        }
        manager.setTestProviderLocation(GPS_PROVIDER, resolved.location())
        return resolved
    }

    override fun remove() {
        if (!installed) return
        try {
            manager.removeTestProvider(GPS_PROVIDER)
        } finally {
            installed = false
        }
    }
}
