package com.nmea

import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class SessionTest {
    private fun streamRmc(utc: String = "113000.1") = rmc(utc) +
        sentence("PGRMV,1.00,2.50,-3.25") + sentence("PGRME,4.5,M,6.0,M,7.5,M")

    private class Output : GpsOutput {
        @Volatile var installed = false
        @Volatile var allowed = true
        @Volatile var broken = false
        override fun authorized() = allowed
        override fun publish(value: Fix): Fix {
            if (broken) throw SecurityException()
            installed = true
            return value
        }
        override fun remove() { installed = false }
    }

    private val gps = Output()
    private val now = AtomicLong(1000)
    private fun replay(retry: Boolean = true, test: (Session, ServerSocket) -> Unit) {
        ServerSocket(0).use { server ->
            server.soTimeout = 4000
            val session = Session(Endpoint("127.0.0.1", server.localPort), retry, gps, { true }, now::get)
            val client = thread { session.run() }
            try { test(session, server) } finally {
                session.stop()
                client.join(1500)
                assertFalse(client.isAlive)
                assertFalse(gps.installed)
            }
        }
    }

    private fun Socket.send(data: String) = getOutputStream().write(data.toByteArray())
    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!condition() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(condition())
    }

    @Test fun externalGpsForwardsCompleteSentencesWithoutMockOrFix() {
        ServerSocket(0).use { server ->
            server.soTimeout = 3000
            val s = Session(Endpoint("127.0.0.1", server.localPort), false, null,
                { true }, now::get, relayPort = 0)
            val worker = thread { s.run() }
            try {
                server.accept().use { upstream ->
                    val port = requireNotNull(s.relayStatus?.port)
                    Socket("127.0.0.1", port).use { first ->
                        Socket("127.0.0.1", port).use { second ->
                            waitFor { s.relayStatus?.clients == 2 }
                            val sky = sentence("GLGSV,1,1,01,65,56,128,40")
                            val rest = sentence("GPHDT,093.12,T") + sentence("PTEST,0,,42")
                            upstream.send("bad\r\n" + sky.take(8))
                            upstream.send(sky.drop(8) + "x".repeat(300) + "\r\n" + rest)
                            val expected = (sky + rest).toByteArray()
                            for (peer in listOf(first, second)) {
                                peer.soTimeout = 2000
                                val actual = ByteArray(expected.size)
                                java.io.DataInputStream(peer.getInputStream()).readFully(actual)
                                assertArrayEquals(expected, actual)
                            }
                            waitFor { s.relayStatus?.bytes == expected.size * 2L }
                            assertEquals(2L, s.status.errors)
                            assertEquals(0L, s.status.publications)
                            now.addAndGet(3000)
                            upstream.send(sky)
                            waitFor { s.relayStatus?.bytes == (expected.size + sky.length) * 2L }
                            now.addAndGet(3000)
                            upstream.send(rest)
                            for (peer in listOf(first, second)) {
                                val actual = ByteArray(expected.size)
                                java.io.DataInputStream(peer.getInputStream()).readFully(actual)
                                assertArrayEquals(expected, actual)
                            }
                            assertEquals(Phase.STALE, s.status.phase)
                            s.stop()
                            assertEquals(-1, first.getInputStream().read())
                            assertEquals(-1, second.getInputStream().read())
                        }
                    }
                }
            } finally {
                s.stop()
                worker.join(1500)
                assertFalse(worker.isAlive)
            }
        }
    }

    @Test fun occupiedRelayPortDoesNotStopMockPublication() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { occupied ->
            ServerSocket(0).use { server ->
                server.soTimeout = 3000
                val s = Session(Endpoint("127.0.0.1", server.localPort), false, gps,
                    { true }, now::get, relayPort = occupied.localPort)
                val worker = thread { s.run() }
                try {
                    server.accept().use { source ->
                        source.send(streamRmc() + gga())
                        waitFor { s.status.publications == 1L }
                        assertEquals("Bind failed", s.relayStatus?.state)
                    }
                } finally {
                    s.stop()
                    worker.join(1500)
                }
            }
        }
    }

    @Test fun replayStallReconnectAndStopRead() = replay { s, server ->
        server.accept().use { socket ->
            socket.send(streamRmc().take(6))
            socket.send(streamRmc().drop(6) + gga())
            waitFor { s.status.publications == 1L }
            assertTrue(gps.installed)
            assertNull(s.status.publishedFix?.ellipsoid)
            assertEquals(4.5, s.status.publishedFix?.accuracy)
            now.addAndGet(2000)
            waitFor { s.status.phase == Phase.STALE }
            assertNull(s.status.publishedFix)
            assertFalse(gps.installed)
            socket.send("junk".repeat(500))
            now.addAndGet(3000)
            waitFor { s.status.phase == Phase.RETRY }
            assertEquals(7000L, s.status.retryAt)
        }
        server.accept().use { socket ->
            socket.send(streamRmc() + gga() + streamRmc("113001") + gga("113001"))
            waitFor { s.status.publications == 2L }
            assertEquals(5000L, s.status.maxGap)
            s.stop()
            s.stop()
            socket.soTimeout = 1000
            assertEquals(-1, socket.getInputStream().read())
            assertFalse(gps.installed)
        }
    }

    @Test fun missingSourceDataStopsMockUntilCompleteFix() = replay { s, server ->
        server.accept().use { socket ->
            socket.send(streamRmc() + gga())
            waitFor { gps.installed }
            socket.send(rmc("113001") + gga("113001"))
            waitFor { s.status.mock == "Incomplete" }
            assertFalse(gps.installed)
            socket.send(rmc("113002", date = "") + sentence("PGRME,3.0,M,4.0,M,5.0,M") + gga("113002"))
            waitFor { s.status.fixes == 3L }
            assertEquals(1L, s.status.publications)
            socket.send(streamRmc("113003") + gga("113003"))
            waitFor { s.status.publications == 2L }
            assertTrue(gps.installed)
        }
    }

    @Test fun transmittedClimbWinsEvenWhenAltitudeIncreases() = replay { s, server ->
        server.accept().use { socket ->
            for (second in 0..2) {
                now.addAndGet(500)
                val utc = "11300$second"
                socket.send(streamRmc(utc) + gga(utc, (100 + 5 * second).toString()))
                waitFor { s.status.publications == second + 1L }
            }
            assertEquals(-3.25, s.status.climb)
            assertEquals(500L, s.status.maxGap)
            assertEquals(s.status.last?.utcMillis, s.status.publishedFix?.utcMillis)
        }
    }

    @Test fun stopInBackoffAndNoPartialCarryOver() = replay { s, server ->
        server.accept().use { it.send(streamRmc()) }
        waitFor { s.status.phase == Phase.RETRY }
        server.accept().use { it.send(gga()) }
        waitFor { s.status.retryAt == 3000L }
        assertEquals(0, s.status.publications)
        s.stop()
        assertEquals(Phase.STOPPED, s.status.phase)
    }

    @Test fun backoffIsCapped() {
        assertEquals(listOf(1,2,4,8,10,10,10), (0..6).map { (Session.retryDelay(it) / 1000).toInt() })
    }

    @Test fun repeatingOutputErrorsReplaceOnlyTheLastEvent() = replay { s, server ->
        gps.broken = true
        server.accept().use { socket ->
            for (second in 1..3) {
                now.addAndGet(600)
                val utc = "11300$second"
                socket.send(streamRmc(utc) + gga(utc))
                waitFor { s.status.fixes == second.toLong() && s.status.mock == "Unauthorized" }
            }
            val log = s.diagnostics().events
            assertTrue(log.first().text.startsWith("Connecting"))
            assertEquals(1, log.count { it.text.startsWith("Receive only") })
            assertEquals(3, log.last().times)
        }
    }

    @Test fun noRetryOnEofWhenDisabled() = replay(false) { s, server ->
        server.accept().close()
        waitFor { s.status.phase == Phase.STOPPED }
        assertNull(s.status.retryAt)
    }

    @Test fun lossRevocationAndFailedPublications() = replay { s, server ->
        server.accept().use { socket ->
            socket.send(streamRmc() + gga())
            waitFor { s.status.publications == 1L }
            socket.send(sentence("GPRMC,113001,V"))
            waitFor { s.status.phase == Phase.LOST }
            assertFalse(gps.installed)
            gps.allowed = false
            now.addAndGet(500)
            socket.send(streamRmc("113002") + gga("113002"))
            waitFor { s.status.fixes == 2L }
            assertEquals("Unauthorized", s.status.mock)
            gps.allowed = true
            gps.broken = true
            now.addAndGet(500)
            socket.send(streamRmc("113003") + gga("113003"))
            waitFor { s.status.fixes == 3L }
            assertEquals(1, s.status.publications)
        }
    }

    @Test fun deniedLanDoesNotRetry() {
        val s = Session(Endpoint("127.0.0.1", 1), true, null, { false }, now::get)
        s.run()
        assertEquals(Phase.STOPPED, s.status.phase)
        assertTrue(s.status.problem!!.contains("denied"))
    }

    @Test fun stopClosesConnectingSocket() {
        val connecting = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                connecting.countDown()
                closed.await(timeout.toLong(), TimeUnit.MILLISECONDS)
                throw java.io.IOException("Cancelled")
            }
            override fun close() { closed.countDown() }
        }
        val s = Session(Endpoint("127.0.0.1", 1), true, null, { true }, now::get) { socket }
        val worker = thread { s.run() }
        assertTrue(connecting.await(1, TimeUnit.SECONDS))
        s.stop()
        worker.join(1000)
        assertFalse(worker.isAlive)
        assertEquals(Phase.STOPPED, s.status.phase)
    }
}
