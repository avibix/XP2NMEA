package com.nmea

import android.app.AppOpsManager
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.location.LocationManager.GPS_PROVIDER
import android.location.provider.ProviderProperties
import android.os.Bundle
import android.os.Process
import android.os.SystemClock

fun Context.mockAllowed(): Boolean = try {
    getSystemService(AppOpsManager::class.java)!!.checkOpNoThrow(
        AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), packageName
    ) == AppOpsManager.MODE_ALLOWED
} catch (_: SecurityException) {
    false
}

fun Fix.location(extended: Boolean = true) = Location(GPS_PROVIDER).also { result ->
    result.time = requireNotNull(utcMillis)
    result.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    result.latitude = latitude
    result.longitude = longitude
    result.accuracy = requireNotNull(accuracy).toFloat()
    result.speed = speedMps.toFloat()
    track?.let { result.bearing = it.toFloat() }
    // Older GPS clients read the GGA satellites-in-use count from Location extras.
    val extras = Bundle()
    satellites?.let { extras.putInt("satellites", it) }
    if (extended) {
        nativeMotion?.let {
            result.speedAccuracyMetersPerSecond = it.speedAccuracy.toFloat()
            if (track != null) it.bearingAccuracy?.let { error -> result.bearingAccuracyDegrees = error.toFloat() }
        }
        // Optional hints for clients that understand these keys, not GNSS injection.
        hdop?.let { extras.putDouble("hdop", it) }
        quality?.let { extras.putInt("fixQuality", it) }
        separation?.let { extras.putDouble("geoidSeparationMeters", it) }
        climb?.let { extras.putDouble("verticalSpeedMps", it) }
    }
    if (!extras.isEmpty) result.extras = extras
    msl?.let {
        result.mslAltitudeMeters = it
        if (extended) verticalAccuracy?.let { error -> result.mslAltitudeAccuracyMeters = error.toFloat() }
    }
    ellipsoid?.let {
        result.altitude = it
        verticalAccuracy?.let { error -> result.verticalAccuracyMeters = error.toFloat() }
    }
}

class Gps(private val context: Context, private val extended: Boolean = true) : GpsOutput {
    private val manager = context.getSystemService(LocationManager::class.java)!!
    private val properties = ProviderProperties.Builder()
        .setHasSatelliteRequirement(true)
        .setHasAltitudeSupport(true)
        .setHasSpeedSupport(true)
        .setHasBearingSupport(true)
        .setAccuracy(ProviderProperties.ACCURACY_FINE)
        .setPowerUsage(if (extended) ProviderProperties.POWER_USAGE_HIGH else ProviderProperties.POWER_USAGE_LOW)
        .build()
    private var installed = false

    override fun authorized() = context.mockAllowed()

    override fun publish(value: Fix): Fix {
        if (!authorized()) throw SecurityException()
        if (!installed) {
            manager.addTestProvider(GPS_PROVIDER, properties)
            installed = true
            manager.setTestProviderEnabled(GPS_PROVIDER, true)
        }
        manager.setTestProviderLocation(GPS_PROVIDER, value.location(extended))
        return value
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
