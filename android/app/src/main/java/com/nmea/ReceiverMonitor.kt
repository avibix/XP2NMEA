package com.nmea

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.SystemClock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

// Activity only. Each column comes from its own callback, never from the submitted Fix.
internal class ReceiverMonitor(private val context: Context) {
    private val manager = context.getSystemService(LocationManager::class.java)!!
    private val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER)
    private val subscriptions = mutableMapOf<String, LocationListener>()
    private val positions = mutableMapOf<String, Location>()
    private val states = mutableMapOf<String, String>()
    val active get() = subscriptions.isNotEmpty()

    fun start() {
        if (active) return
        if (!context.granted(ACCESS_FINE_LOCATION)) return stop("Denied")
        for (provider in providers) {
            if (!manager.hasProvider(provider)) {
                states[provider] = "Unavailable"
                continue
            }
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    if (subscriptions[provider] === this) positions[provider] = location
                }

                override fun onProviderDisabled(name: String) {
                    if (subscriptions[provider] !== this) return
                    positions.remove(provider)
                    states[provider] = "Disabled"
                }

                override fun onProviderEnabled(name: String) {
                    if (subscriptions[provider] === this) states[provider] = "Waiting"
                }
            }
            try {
                states[provider] = if (manager.isProviderEnabled(provider)) "Waiting" else "Disabled"
                manager.requestLocationUpdates(provider, 250L, 0f, context.mainExecutor, listener)
                subscriptions[provider] = listener
            } catch (_: SecurityException) {
                states[provider] = "Denied"
            } catch (_: IllegalArgumentException) {
                states[provider] = "Unavailable"
            }
        }
    }

    fun stop(reason: String = "Off") {
        subscriptions.values.forEach { runCatching { manager.removeUpdates(it) } }
        subscriptions.clear()
        positions.clear()
        providers.forEach { states[it] = reason }
    }

    fun checkPermission() {
        if (active && !context.granted(ACCESS_FINE_LOCATION)) stop("Denied")
    }

    fun columns(status: Status): List<OutputColumn> {
        val now = SystemClock.elapsedRealtime()
        val source = status.last.takeIf { status.fresh }
        return listOf(OutputColumn(
            status.phase.label, status.lastAt?.let { now - it },
            source?.utcMillis, source?.latitude, source?.longitude, source?.msl, source?.ellipsoid,
            source?.speedMps, source?.track, source?.satellites, source?.hdop, source?.climb,
            source?.quality, source?.separation, source?.accuracy, source?.verticalAccuracy,
            source?.nativeMotion?.speedAccuracy, source?.nativeMotion?.bearingAccuracy
        )) + providers.map { provider ->
            positions[provider]?.let { outputColumn(it, now) } ?: OutputColumn(states[provider] ?: "Off")
        }
    }
}

internal fun outputColumn(location: Location, now: Long): OutputColumn = with(location) {
    val elapsed = (now - elapsedRealtimeNanos / 1_000_000L).coerceAtLeast(0)
    if (elapsed >= 5000) return@with OutputColumn("Stale", elapsed)
    val details = extras
    fun extra(key: String) = details?.takeIf { it.containsKey(key) }?.getDouble(key)
    fun integer(key: String) = details?.takeIf { it.containsKey(key) }?.getInt(key)
    OutputColumn(
        if (isMock) "Mock" else "Not mock", elapsed, time, latitude, longitude,
        if (hasMslAltitude()) mslAltitudeMeters else null,
        if (hasAltitude()) altitude else null,
        if (hasSpeed()) speed.toDouble() else null,
        if (hasBearing()) bearing.toDouble() else null,
        integer("satellites"), extra("hdop"), extra("verticalSpeedMps"),
        integer("fixQuality"), extra("geoidSeparationMeters"),
        if (hasAccuracy()) accuracy.toDouble() else null,
        if (hasVerticalAccuracy()) verticalAccuracyMeters.toDouble() else null,
        if (hasSpeedAccuracy()) speedAccuracyMetersPerSecond.toDouble() else null,
        if (hasBearingAccuracy()) bearingAccuracyDegrees.toDouble() else null,
        if (hasMslAltitudeAccuracy()) mslAltitudeAccuracyMeters.toDouble() else null
    )
}

internal data class OutputColumn(
    val state: String, val ageMs: Long? = null, val utcMs: Long? = null,
    val latitude: Double? = null, val longitude: Double? = null,
    val msl: Double? = null, val ellipsoid: Double? = null,
    val speed: Double? = null, val track: Double? = null,
    val satellites: Int? = null, val hdop: Double? = null, val climb: Double? = null,
    val quality: Int? = null, val separation: Double? = null,
    val horizontalError: Double? = null, val verticalError: Double? = null,
    val speedError: Double? = null, val trackError: Double? = null, val mslError: Double? = null
) {
    fun rows(): List<Pair<String, String?>> {
        val stamp = utcMs?.let { Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC) }
        fun number(value: Double?) = value?.let { format("%.2f", it) }
        return listOf(
            "Source" to state, "Fix age" to age(ageMs),
            "Date · UTC" to stamp?.toLocalDate()?.toString(), "Time · UTC" to stamp?.format(timeFormat),
            "Latitude · °" to latitude?.let { format("%.6f", it) },
            "Longitude · °" to longitude?.let { format("%.6f", it) },
            "Altitude MSL · m" to number(msl), "Altitude WGS84 · m" to number(ellipsoid),
            "Ground speed · m/s" to number(speed), "Track · °" to number(track),
            "Satellites" to satellites?.toString(), "HDOP" to number(hdop),
            "Vertical speed · m/s" to number(climb), "Fix quality" to quality?.toString(),
            "Geoid separation · m" to number(separation),
            "Horizontal accuracy · m" to number(horizontalError),
            "Vertical accuracy · m" to number(verticalError),
            "Speed accuracy · m/s" to number(speedError), "Track accuracy · °" to number(trackError),
            "MSL accuracy · m" to number(mslError)
        )
    }

    companion object {
        private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)
    }
}
