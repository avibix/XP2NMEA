package com.nmea

import org.junit.Assert.*
import org.junit.Test

class NmeaInputTest {
    private var now = 0L
    private val session = Session(Endpoint("127.0.0.1", 10110), false, null, { true }, { now })
    private val reader = Nmea(session) { now }
    private fun send(body: String) = reader.feed(sentence(body).toByteArray())
    private fun decoded() = decodeInput(session.received()).associateBy { it.id }

    private val burst = listOf(
        "GLRMC,133045.12,A,5530.0000,S,03715.0000,W,100.0,080.0,261226,7.00,E",
        "PGRMV,50.66,8.93,5.08",
        "PGRME,4.5,M,6.0,M,7.5,M",
        "PTNL,GGK,133045.12,122626,5530.0000,S,03715.0000,W,1,10,1.5,EHT987.75,M",
        "GLGGA,133045.12,5530.0000,S,03715.0000,W,1,10,0.9,1000.00,M,-12.25,M,,",
        "GLGLL,5530.0000,S,03715.0000,W,133045.12,A",
        "GLVTG,080.0,T,073.0,M,100.0,N,185.2,K",
        "GPHDT,090.0,T",
        "GPHDM,083.0,M",
        "PGRMZ,3281,f,3",
        "GLGSA,A,3,65,66,67,68,69,70,71,72,73,74,,,1.5,0.9,1.2",
        "GLGSV,3,1,10,65,80,090,42,66,70,045,40,67,60,180,38,68,50,270,35",
        "GLGSV,3,2,10,69,40,315,30,70,30,000,25,71,20,135,20,72,10,225,15",
        "GLGSV,3,3,10,73,15,045,28,74,35,110,32"
    )

    @Test fun allPluginSentencesDecodedWithoutMockGps() {
        val current = burst.toMutableList().apply {
            add(4, "PXPNV,133045.12,-55.50000000,-37.25000000,51.4444,0.10,0.111")
            add(5, "PXPND,133045.12,185.200,3280.84,1000.00")
        }
        current.joinToString("") { sentence(it) }.chunked(17).forEach { reader.feed(it.toByteArray()) }
        val groups = decoded()
        assertEquals(14, groups.size)
        assertEquals("RMC  2026-12-26  13:30:45.12 UTC", session.received().rmcStamp())
        assertTrue(groups.values.all { it.received })
        fun rows(id: String) = groups.getValue(id).rows.toMap()
        assertEquals("51.4444 m/s", rows("PXPNV")["Speed"])
        assertEquals("1000.00 fpm", rows("PXPND")["Vertical speed"])
        assertEquals("13:30:45.12", rows("GLRMC")["UTC"])
        assertEquals("2026-12-26", rows("GLRMC")["Date (UTC)"])
        assertEquals("7.00° E", rows("GLRMC")["Magnetic variation"])
        assertEquals("55°30.0000′ S", rows("GLGLL")["Latitude"])
        assertEquals("037°15.0000′ W", rows("GLGGA")["Longitude"])
        assertEquals("-12.25 m", rows("GLGGA")["Geoid separation"])
        assertEquals("2026-12-26", rows("PTNL,GGK")["Date (UTC)"])
        assertEquals("987.75 m", rows("PTNL,GGK")["Ellipsoid height"])
        assertEquals("073.0°", rows("GLVTG")["Magnetic track"])
        assertEquals(listOf("100.0 kt", "185.2 km/h"), groups.getValue("GLVTG").rows.takeLast(2).map { it.second })
        assertEquals("090.0°", rows("GPHDT")["Heading"])
        assertEquals("083.0°", rows("GPHDM")["Heading"])
        assertEquals("3281 ft", rows("PGRMZ")["Altitude"])
        assertEquals(listOf("50.66 m/s", "8.93 m/s", "5.08 m/s"), rows("PGRMV").values.toList())
        assertEquals("7.5 m", rows("PGRME")["Total"])
        assertEquals("65 66 67 68 69 70 71 72 73 74", rows("GLGSA")["Satellite IDs"])
        assertEquals("1.2", rows("GLGSA")["VDOP"])
        assertEquals(10, rows("GLGSV").keys.count { it.startsWith("ID ") })
        assertEquals("35° · 110° · 32", rows("GLGSV")["ID 74"])
        assertEquals(1L, session.status.fixes)
        assertEquals(0L, session.status.publications)
    }

    @Test fun incompleteBurstNeverBorrowsMissingPagesOrOptionalFields() {
        burst.forEach(::send)
        now += 100
        send("GLRMC,020000.50,A,5530.0000,S,03715.0000,W,0.0,,261226,7.00,E")
        // During a fragmented read, keep the last burst intact.
        assertEquals("133045.12", session.received().getValue("RMC")[1])
        reader.feed(sentence(burst[2]).replace("4.5", "4.6").toByteArray())
        send(burst[11])
        send(burst[13])
        val groups = decoded()
        assertFalse(groups.getValue("PTNL,GGK").received)
        assertFalse(groups.getValue("PGRME").received)
        assertFalse(groups.getValue("GGA").received)
        assertEquals(1L, session.status.errors)
        assertEquals("0.0 kt", groups.getValue("GLRMC").rows.toMap()["Ground speed"])
        assertNull(groups.getValue("GLRMC").rows.toMap()["True track"])
        val sky = groups.getValue("GLGSV").rows.toMap()
        assertEquals("Missing", sky["Page 2 / 3"])
        assertFalse("ID 69" in sky)
        assertTrue("ID 74" in sky)
        assertEquals(1L, session.status.fixes)
    }

    @Test fun reversedPairAndPartialNextBurstWithoutFinalGsv() {
        send(burst[4])
        send(burst[0])
        assertEquals(setOf("GGA", "RMC"), session.received().keys)
        now += 100
        send("GLRMC,010000.00,A,5530.0000,S,03715.0000,W,0.0,,271226,,")
        send(burst[11])
        now += 200
        assertEquals("RMC  2026-12-27  01:00:00.00 UTC", session.received().rmcStamp())
        assertFalse(decoded().getValue("GGA").received)
        assertEquals("Missing", decoded().getValue("GLGSV").rows.toMap()["Page 3 / 3"])
    }

    @Test fun standaloneFieldsRemainVisibleWithoutValidFixAndExpire() {
        send("GNRMC,010203.00,V,,,,,,,010126,,")
        send("GPGLL,4730.0000,N,03915.0000,E,010204.00,A")
        send("PGRMV,-1.00,0.00,")
        send("GPHDM,088.8,T")
        send("GLGSV,0,999,10")
        val groups = decoded()
        assertEquals("V · Void", groups.getValue("GNRMC").rows.toMap()["Status"])
        assertEquals("01:02:04.00", groups.getValue("GPGLL").rows.toMap()["UTC"])
        assertEquals("-1.00 m/s", groups.getValue("PGRMV").rows.toMap()["East"])
        assertNull(groups.getValue("PGRMV").rows.toMap()["Up"])
        assertEquals("Invalid", groups.getValue("GPHDM").rows.toMap()["Heading"])
        assertFalse(groups.getValue("GSV").received)
        assertNull(session.status.last)
        now += 2000
        assertTrue(session.received().isEmpty())
        send("GPHDT,000.0,T")
        assertEquals(setOf("HDT"), session.received().keys)
        session.stop()
        assertTrue(session.received().isEmpty())
    }
}
