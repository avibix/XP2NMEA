package com.nmea

import android.location.LocationManager
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlatformTest {
    @Test fun installedAppDeclaresMockPickerPermission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue("android.permission.ACCESS_MOCK_LOCATION" in info.requestedPermissions.orEmpty())
    }

    @Test fun dashboardUsesSignedDecimalDegrees() {
        assertEquals("47.489177°", coordinate(47 + 29.3506 / 60))
        assertEquals("-39.923030°", coordinate(-(39 + 55.3818 / 60)))
        assertEquals("-180.000000°", coordinate(-180.0))
        assertEquals("0.000000°", coordinate(-0.0000001))
    }

    private val sample = """{"service":"XP2NMEA","version":"2.0.0","port":13579,"simulator":"X-Plane 12"}"""

    @Test fun beaconUsesSourceAndAdvertisedPort() {
        val simulator = beacon("10.0.0.24", sample)!!
        assertEquals(Endpoint("10.0.0.24", 13579), simulator.endpoint)
        assertEquals("X-Plane 12", simulator.simulator)
        assertEquals("2.0.0", simulator.version)
    }

    @Test fun discoverLocalUdpBeaconsWithinSixSeconds() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.hasNetworkPermission())
        val ip = NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }
        assumeTrue(ip != null)
        val source = ip!!.hostAddress!!
        Discovery().use { listener ->
            DatagramSocket(0, ip).use { sender ->
                val until = SystemClock.elapsedRealtime() + 6000
                do {
                    for (body in listOf(sample, sample, sample.replace("13579", "13580"))) {
                        val payload = body.toByteArray()
                        sender.send(DatagramPacket(payload, payload.size, ip, 10111))
                    }
                    Thread.sleep(250)
                    val ports = listener.servers().filter { it.endpoint.ip == source }.map { it.endpoint.port }
                    if (ports.size == 2 && ports.toSet() == setOf(13579, 13580)) return
                } while (SystemClock.elapsedRealtime() < until)
                fail("No matching UDP entries for $source")
            }
        }
    }

    @Test fun rejectMalformedAndUnrelatedBeacons() {
        for (invalid in listOf("", "null", "[]", "{", sample.dropLast(1), sample + "[]",
            sample.replace("XP2NMEA", "OTHER"), sample.replace("13579", "\"13579\""),
            sample.replace("13579", "65536"), sample.replace("13579", "-1"),
            sample.replace("13579", "0"), sample.replace("13579", "10.1"),
            sample.replace("13579", "1,\"port\":2"), sample.replace("2.0.0", ""))) {
            assertNull(invalid, beacon("10.0.0.1", invalid))
        }
        assertNull(beacon("::1", sample))
    }

    @Test fun androidOutputShowsOnlyObservedFieldsAndExpiresOldFixes() {
        val location = Fix("020304", 47.5, 39.9, 0.0, 0.0, 0, 0.0, -12.0,
            LocalDate.of(2026, 12, 26), ellipsoid = -12.0, climb = 0.0, accuracy = 4.5,
            verticalAccuracy = 5.0, hdop = 1.0, quality = 1).location()
        location.elapsedRealtimeNanos = 1_000_000_000L
        location.isMock = true
        val gps = outputColumn(location, 1100)
        assertEquals("Mock", gps.state)
        assertEquals(0, gps.satellites)
        assertEquals(0.0, gps.climb)
        assertEquals(0.0, gps.msl)
        assertEquals(-12.0, gps.ellipsoid)
        assertEquals(5.0, gps.mslError)
        assertEquals(0.0, gps.track)
        assertEquals(0.0, gps.speed)
        location.extras = null
        location.removeSpeed()
        location.removeBearing()
        location.isMock = false
        val fused = outputColumn(location, 1200)
        assertEquals("Not mock", fused.state)
        assertNull(fused.satellites)
        assertNull(fused.hdop)
        assertNull(fused.climb)
        assertNull(fused.speed)
        assertNull(fused.track)
        assertEquals(OutputColumn("Stale", 5000L), outputColumn(location, 6000))
    }

    @Test fun gpsExtrasUseOnlyTheCurrentFixSatelliteCount() {
        val fix = Fix("020304", 47.5, 39.9, 125.0, 87.0, 10, 100.0, -12.0,
            LocalDate.of(2026, 12, 26), accuracy = 4.5)
        val first = fix.location()
        val next = fix.copy(utc = "020305", satellites = 6).location()
        assertEquals(10, first.extras?.getInt("satellites", -1))
        assertEquals(6, next.extras?.getInt("satellites", -1))
        assertEquals(0, fix.copy(satellites = 0).location().extras?.getInt("satellites", -1))
        assertFalse(fix.copy(satellites = null).location().extras?.containsKey("satellites") == true)
    }

    @Test fun extendedOutputUsesOnlySimulatorFields() {
        val fix = Fix("020304", 47.5, 39.9, 10.0, 87.0, 8, 100.0, -12.0,
            LocalDate.of(2026, 12, 26), climb = -1.2, accuracy = 4.5, verticalAccuracy = 6.0,
            nativeMotion = NativeMotion(5.1512, 0.1, 1.112), hdop = 0.9, quality = 1)
        val extended = fix.location()
        assertEquals(5.1512f, extended.speed, 0f)
        assertEquals(0.1f, extended.speedAccuracyMetersPerSecond, 0f)
        assertEquals(1.112f, extended.bearingAccuracyDegrees, 0f)
        assertEquals(6f, extended.mslAltitudeAccuracyMeters, 0f)
        assertFalse(extended.hasAltitude())
        assertEquals(-1.2, extended.extras?.getDouble("verticalSpeedMps"))
        assertEquals(0.9, extended.extras?.getDouble("hdop"))
        assertFalse(fix.copy(track = null).location().hasBearingAccuracy())
        val basic = fix.location(extended = false)
        assertFalse(basic.hasSpeedAccuracy())
        assertFalse(basic.hasBearingAccuracy())
        assertFalse(basic.hasMslAltitudeAccuracy())
        assertEquals(setOf("satellites"), basic.extras?.keySet())
    }

    @Test fun androidLocationUsesSiAndOmitsUnknownAltitudeAndTrack() {
        val before = SystemClock.elapsedRealtimeNanos()
        val f = Fix("020304.56", -30.0, -40.0, 0.0, null, 8, 25.0, null,
            LocalDate.of(2026, 12, 26), accuracy = 2.7, verticalAccuracy = 3.6)
        val a = f.location()
        assertTrue(a.elapsedRealtimeNanos >= before)
        assertEquals(Instant.parse("2026-12-26T02:03:04.560Z").toEpochMilli(), a.time)
        val earlier = f.copy(utc = "010000").location()
        assertTrue(earlier.time < a.time)
        assertTrue(earlier.elapsedRealtimeNanos >= a.elapsedRealtimeNanos)
        assertEquals(LocationManager.GPS_PROVIDER, a.provider)
        assertEquals(2.7f, a.accuracy, 0f)
        assertFalse(a.hasVerticalAccuracy())
        assertEquals(-30.0, a.latitude, 0.0)
        assertEquals(-40.0, a.longitude, 0.0)
        assertTrue(a.hasSpeed())
        assertFalse(a.hasBearing())
        assertFalse(a.hasAltitude())
        assertTrue(a.hasMslAltitude())
        assertEquals(25.0, a.mslAltitudeMeters, 0.0)
        val b = f.copy(knots = 100.0, track = 123.0, ellipsoid = 15.0).location()
        assertEquals(3.6f, b.verticalAccuracyMeters, 0f)
        assertEquals(15.0, b.altitude, 0.0)
        assertEquals(123f, b.bearing, 0f)
        assertEquals(51.4444f, b.speed, 0.0001f)
    }
}
