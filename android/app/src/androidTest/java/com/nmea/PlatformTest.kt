package com.nmea

import android.location.LocationManager
import android.location.altitude.AltitudeConverter
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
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
        assumeTrue(context.granted(android.Manifest.permission.ACCESS_LOCAL_NETWORK))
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

    @Test fun offlineGeoidRestoresEllipsoidAltitudeAndRoundTripsToOriginalMsl() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val altitude = GpsAltitude(context)
        val converter = AltitudeConverter()
        val fix = Fix("020304", 47.489177, 39.923030, 0.0, null, 8, 1524.0, null)
        for (sample in listOf(fix, fix.copy(latitude = 40.7, longitude = -74.0, msl = -15.0),
            fix.copy(latitude = 51.5, longitude = -0.1, msl = 0.0))) {
            val location = altitude.resolve(sample).location()
            assertTrue(location.hasAltitude())
            assertTrue(location.hasMslAltitude())
            assertEquals(sample.msl!!, location.mslAltitudeMeters, 0.0)
            assertNotEquals(location.mslAltitudeMeters, location.altitude, 1.0)
            location.removeMslAltitude()
            converter.addMslAltitudeToLocation(context, location)
            assertEquals(sample.msl!!, location.mslAltitudeMeters, 0.001)
        }
    }

    @Test fun suppliedGeoidTakesPriorityAndAbsentMslStaysAbsent() {
        val altitude = GpsAltitude(InstrumentationRegistry.getInstrumentation().targetContext)
        val fix = Fix("020304", 47.5, 39.9, 0.0, null, 8, 100.0, -12.0)
        assertEquals(88.0, altitude.resolve(fix).location().altitude, 0.0)
        assertEquals(100.0, altitude.resolve(fix.copy(separation = 0.0)).location().altitude, 0.0)
        val missing = altitude.resolve(fix.copy(msl = null, separation = null)).location()
        assertFalse(missing.hasAltitude())
        assertFalse(missing.hasMslAltitude())
    }

    @Test fun gpsExtrasUseOnlyTheCurrentFixSatelliteCount() {
        val fix = Fix("020304", 47.5, 39.9, 125.0, 87.0, 10, 100.0, -12.0)
        val first = fix.location()
        val next = fix.copy(utc = "020305", satellites = 6).location()
        assertEquals(10, first.extras?.getInt("satellites", -1))
        assertEquals(6, next.extras?.getInt("satellites", -1))
        assertEquals(0, fix.copy(satellites = 0).location().extras?.getInt("satellites", -1))
        assertFalse(fix.copy(satellites = null).location().extras?.containsKey("satellites") == true)
    }

    @Test fun androidLocationUsesSiAndOmitsUnknownAltitudeAndTrack() {
        val before = SystemClock.elapsedRealtimeNanos()
        val f = Fix("020304", -30.0, -40.0, 0.0, null, 8, 25.0, null)
        val a = f.location()
        assertTrue(a.elapsedRealtimeNanos >= before)
        assertTrue(a.time > 0)
        assertEquals(LocationManager.GPS_PROVIDER, a.provider)
        assertEquals(5f, a.accuracy, 0f)
        assertEquals(-30.0, a.latitude, 0.0)
        assertEquals(-40.0, a.longitude, 0.0)
        assertTrue(a.hasSpeed())
        assertFalse(a.hasBearing())
        assertFalse(a.hasAltitude())
        assertTrue(a.hasMslAltitude())
        assertEquals(25.0, a.mslAltitudeMeters, 0.0)
        val b = f.copy(knots = 100.0, track = 123.0, separation = -10.0).location()
        assertEquals(15.0, b.altitude, 0.0)
        assertEquals(123f, b.bearing, 0f)
        assertEquals(51.4444f, b.speed, 0.0001f)
    }
}
