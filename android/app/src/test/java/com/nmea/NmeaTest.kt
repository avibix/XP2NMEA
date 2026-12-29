package com.nmea

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

internal fun sentence(body: String): String {
    val xor = body.fold(0) { result, c -> result xor c.code }
    return "$" + body + "*" + "%02X".format(xor) + "\r\n"
}

internal fun rmc(time: String = "113000.1", speed: String = "10", track: String = "087.5",
                 date: String = "010126") =
    sentence("GNRMC,$time,A,4730.0000,S,03915.0000,W,$speed,$track,$date,,,A")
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
    override fun line(raw: String, fields: List<String>?) { if (fields == null) bad++ }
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

    @Test fun pluginPacketKeepsUtcAndHundredths() {
        send("\$GLRMC,133045.12,A,5530.0000,S,03715.0000,W,100.0,080.0,261226,7.00,E*76\r\n" +
             "\$PGRMV,50.66,8.93,5.08*56\r\n" +
             "\$PGRME,4.5,M,6.0,M,7.5,M*2B\r\n" +
             "\$PTNL,GGK,133045.12,122626,5530.0000,S,03715.0000,W,1,10,1.5,EHT987.75,M*40\r\n" +
             "\$GLGGA,133045.12,5530.0000,S,03715.0000,W,1,10,0.9,1000.00,M,-12.25,M,,*6F\r\n")
        val fix = fixes.single()
        assertEquals(Instant.parse("2026-12-26T13:30:45.120Z").toEpochMilli(), fix.utcMillis)
        assertEquals(5.08, fix.climb)
        assertEquals(4.5, fix.accuracy)
        assertEquals(6.0, fix.verticalAccuracy)
        assertEquals(987.75, fix.ellipsoid)
        assertEquals(-12.25, fix.separation)
        assertEquals(0, bad)
    }

    @Test fun simulatorValuesKeepPrecisionAndStayInTheirOwnFix() {
        val native = "PXPNV,113000.1,-47.50000035,-39.25000017,5.1512,0.10,1.112"
        val display = "PXPND,113000.1,18.544,789.04,71.25"
        send(rmc() + sentence(native) + sentence(display) + gga())
        val fix = fixes.single()
        assertEquals(-47.50000035, fix.latitude, 0.0)
        assertEquals(-39.25000017, fix.longitude, 0.0)
        assertEquals(5.1512, fix.speedMps, 0.0)
        assertEquals(1.112, fix.nativeMotion?.bearingAccuracy)
        assertEquals(71.25, fix.display?.fpm)
        assertEquals(1.0, fix.hdop)
        assertEquals(1, fix.quality)
        send(rmc("113001") + sentence(native) + sentence(display) + gga("113001"))
        assertNull(fixes.last().nativeMotion)
        assertNull(fixes.last().display)
        assertEquals(-47.5, fixes.last().latitude, 0.0)
    }

    @Test fun invalidNativeValuesCannotOverrideRmc() {
        for ((i, fields) in listOf("-48,-39.25,5.14,0.1,1", "-47.5,-39.25,123,0.1,1",
            "-47.5,-39.25,5.14,-1,1", "-47.5,-39.25,5.14,0.1,NaN").withIndex()) {
            val utc = "11300$i"
            send(rmc(utc) + sentence("PXPNV,$utc,$fields") + gga(utc))
            assertNull(fixes.last().nativeMotion)
        }
        send(rmc(speed = "0", track = "") + sentence("PXPNV,113000.1,-47.5,-39.25,0,0.1,") + gga())
        assertEquals(0.1, fixes.last().nativeMotion?.speedAccuracy)
        assertNull(fixes.last().nativeMotion?.bearingAccuracy)
    }

    @Test fun midnightAndSameTimeOnDifferentDates() {
        send(rmc("235959.99", date = "311225") + gga("235959.99"))
        send(gga("000000.00") + rmc("000000.00"))
        send(rmc("000000.00") + gga("000000.00"))
        send(rmc("000000.00", date = "020126") + gga("000000.00"))
        assertEquals(3, fixes.size)
        assertEquals(10L, fixes[1].utcMillis!! - fixes[0].utcMillis!!)
        assertEquals(86400000L, fixes[2].utcMillis!! - fixes[1].utcMillis!!)
    }

    @Test fun invalidDatesRejectedAndLegacyTimePreserved() {
        for (date in listOf("290226", "310426", "0101", "abcdef")) {
            send(rmc(date = date) + gga())
        }
        assertTrue(fixes.isEmpty())
        send(rmc("060708.1", date = "") + gga("060708.1"))
        assertEquals("060708.1", fixes.single().utc)
        assertNull(fixes.single().utcMillis)
        send(rmc("060709", date = "290224") + gga("060709"))
        assertEquals(Instant.parse("2024-02-29T06:07:09Z").toEpochMilli(), fixes.last().utcMillis)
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
        assertEquals(-21.5, fixes.single().separation)
        assertNull(fixes.single().ellipsoid)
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

    @Test fun extensionsNeverLeakBetweenFixes() {
        val velocity = sentence("PGRMV,0.0,0.0,-1.25")
        val error = sentence("PGRME,1.7,M,2.3,M,2.9,M")
        send(rmc() + velocity + error + gga())
        assertEquals(-1.25, fixes.single().climb)
        assertEquals(1.7, fixes.single().accuracy)
        send(rmc("113001") + sentence("PTNL,GGK,113000,010126,4730.0000,S,03915.0000,W,1,10,1.5,EHT99,M") +
            gga("113001"))
        assertNull(fixes.last().ellipsoid)
        assertNull(fixes.last().climb)
        assertNull(fixes.last().accuracy)
        send(rmc("113002") + velocity + error)
        reader.resetConnection()
        send(velocity + error + rmc("113003") + gga("113003"))
        assertNull(fixes.last().climb)
        assertNull(fixes.last().accuracy)
        send(rmc("113004") + sentence("PGRMV,1,2,NaN") + sentence("PGRME,9,F,10,M,12,M") + gga("113004"))
        assertNull(fixes.last().climb)
        assertNull(fixes.last().accuracy)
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
