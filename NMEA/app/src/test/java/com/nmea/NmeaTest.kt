package com.nmea

import org.junit.Assert.*
import org.junit.Test

internal fun sentence(body: String): String {
    val xor = body.fold(0) { result, c -> result xor c.code }
    return "$" + body + "*" + "%02X".format(xor) + "\r\n"
}

internal fun rmc(time: String = "113000.1", speed: String = "10", track: String = "087.5") =
    sentence("GNRMC,$time,A,4730.0000,S,03915.0000,W,$speed,$track,010126,,,A")
internal fun gga(time: String = "113000.1", altitude: String = "240.5", geoid: String = "") =
    sentence("GLGGA,$time,4730.0000,S,03915.0000,W,1,10,1.0,$altitude,M,$geoid,M,,")

class NmeaTest : Sentences {
    private var clock = 0L
    private val reader = Nmea(this) { clock }
    private var bad = 0
    private val fixes = mutableListOf<Fix>()
    private var loss = 0
    private var degrees: Double? = null
    private var dimension: Int? = null
    override fun line(raw: String, validChecksum: Boolean) { if (!validChecksum) bad++ }
    override fun fix(value: Fix) { fixes.add(value) }
    override fun lost() { loss++ }
    override fun heading(value: Double?) { degrees = value }
    override fun dimension(value: Int?) { dimension = value }
    private fun send(s: String) = reader.feed(s.toByteArray())

    @Test fun splitMergedReverseDuplicateAndDisplayOnly() {
        (gga() + rmc()).forEach { send(it.toString()) }
        send(rmc() + gga() + sentence("GPHDT,92.0,T") + sentence("GPGSA,A,3,,,,"))
        val f = fixes.single()
        assertEquals(-47.5, f.latitude, 0.0001)
        assertEquals(-39.25, f.longitude, 0.0001)
        assertEquals(5.14444, f.speedMps, 0.0001)
        assertEquals(87.5, f.track)
        assertEquals(240.5, f.msl)
        assertNull(f.ellipsoid)
        assertEquals(10, f.satellites)
        assertEquals(92.0, degrees)
        assertEquals(3, dimension)
        assertEquals(0, bad)
    }

    @Test fun badXorHexAndOversizeDiscardUntilLf() {
        send(rmc().replace(",A,", ",B,") + rmc().dropLast(4) + "ZZ\r\n")
        send("x".repeat(300) + rmc() + gga())
        assertEquals(3, bad)
        assertTrue(fixes.isEmpty())
        send(rmc())
        assertEquals(1, fixes.size)
    }

    @Test fun timeMustMatchAndPairsExpire() {
        send(rmc() + gga("113000.2"))
        clock += 2100
        send(gga())
        assertTrue(fixes.isEmpty())
        send(rmc("113000.3") + gga("113000.3"))
        assertEquals("113000.3", fixes.single().utc)
    }

    @Test fun lossClearsPartialPair() {
        send(rmc() + sentence("GPRMC,113000.2,V,,,,") + gga())
        send(sentence("GPGGA,113000.3,,,,,0,00") + rmc())
        assertTrue(fixes.isEmpty())
        assertEquals(2, loss)
    }

    @Test fun reconnectDropsFragmentsAndRejectsReplayedFixes() {
        send(rmc() + gga() + rmc("113001") + gga("113001") + rmc("113002") + gga("113002").take(12))
        reader.resetConnection()
        send(gga("113002").drop(12) + gga("113002") + rmc() + gga())
        assertEquals(2, fixes.size)
        send(rmc("113003") + gga("113003"))
        assertEquals(3, fixes.size)
    }

    @Test fun pausedOptionalAndGeoid() {
        send(rmc(speed = "0", track = "") + gga(geoid = "-21.5"))
        assertEquals(0.0, fixes.single().speedMps, 0.0)
        assertNull(fixes.single().track)
        assertEquals(219.0, fixes.single().ellipsoid)
        send(rmc("113001") + gga("113001", ""))
        assertNull(fixes.last().msl)
    }

    @Test fun invalidFieldsNeverPublish() {
        send(gga())
        for (input in listOf("4760.0000", "9100.0000", "", "NaN", "9000.1234", "4700.00e1")) {
            send(sentence("GPRMC,113000.1,A,$input,N,03915.0000,E,1,10"))
        }
        send(sentence("GPRMC,113000.1,A,4730.0000,N,18001.0000,W,0,"))
        send(sentence("GPRMC,113000.1,A") + rmc(speed = "") + rmc(speed = "-1") +
            rmc(speed = "Infinity") + rmc(track = "360") + rmc(track = "NaN"))
        send(gga("123456", "NaN") + rmc("123456") + rmc("250000") + gga("250000"))
        assertTrue(fixes.isEmpty())
    }

    @Test fun climbOverTwoSecondsAndGapReset() {
        val climb = ClimbRate()
        assertNull(climb.sample(0, 100.0))
        assertNull(climb.sample(1000, 110.0))
        assertEquals(5.0, climb.sample(2000, 110.0))
        assertEquals(-5.0, climb.sample(3000, 100.0))
        assertNull(climb.sample(5100, 120.0))
        assertNull(climb.sample(5200, null))
    }

    @Test fun endpointAndDiscoveryExpiry() {
        for (ip in listOf("host", "", "1.1.1", "1.0.0.256", "0.0.0.0", "224.1.2.3", "1.2.03.4")) {
            assertNull(Endpoint.parse(ip, "1"))
        }
        for (port in listOf("", "0", "-1", "65536", "1.0")) assertNull(Endpoint.parse("10.0.0.2", port))
        val directory = Directory()
        val a = Simulator(Endpoint.parse("10.0.0.2", "65535")!!, "X-Plane", "2")
        val b = a.copy(endpoint = Endpoint.parse("10.0.0.3", "1")!!)
        directory.add(a, 0)
        directory.add(a, 3000)
        directory.add(b, 6000)
        assertEquals(listOf(a, b), directory.list(12000))
        assertEquals(listOf(b), directory.list(13000))
        assertTrue(directory.list(16000).isEmpty())
    }
}
