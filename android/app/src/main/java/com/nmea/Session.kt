package com.nmea

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class Endpoint(val ip: String, val port: Int) {
    override fun toString() = "$ip:$port"
    fun address(): InetSocketAddress {
        val bytes = ip.split('.').map { it.toInt().toByte() }.toByteArray()
        return InetSocketAddress(InetAddress.getByAddress(bytes), port)
    }
    companion object {
        fun parse(ip: String, port: String): Endpoint? {
            val parts = ip.split('.')
            if (parts.size != 4 || parts.any {
                    it.length !in 1..3 || it.any { c -> c !in '0'..'9' } ||
                        it.toInt() > 255 || (it.length > 1 && it.startsWith('0'))
                }) return null
            if (parts.first().toInt() !in 1..223 || parts.first() == "127") return null
            if (port.any { it !in '0'..'9' }) return null
            return Endpoint(ip, port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null)
        }
    }
}

interface GpsOutput {
    fun authorized(): Boolean
    fun publish(value: Fix): Fix
    fun remove()
}

enum class Phase(val label: String) {
    STOPPED("Stopped"), CONNECTING("Connecting"), WAITING("Awaiting fix"),
    STREAMING("Streaming"), STALE("Stale fix"), LOST("No fix"), RETRY("Retrying")
}

data class Event(val wallTime: Long, val text: String, val times: Int = 1)

data class Status(
    val endpoint: Endpoint? = null,
    val phase: Phase = Phase.STOPPED,
    val connectedAt: Long? = null,
    val retryAt: Long? = null,
    val lastAt: Long? = null,
    val last: Fix? = null,
    val heading: Double? = null,
    val dimension: Int? = null,
    val climb: Double? = null,
    val rate: Double? = null,
    val fixes: Long = 0,
    val errors: Long = 0,
    val publications: Long = 0,
    val publishedFix: Fix? = null,
    val maxGap: Long? = null,
    val mock: String = "Off",
    val problem: String? = null
) {
    val active get() = phase != Phase.STOPPED
    val fresh get() = phase == Phase.STREAMING
    val receiveOnly get() = mock != "Publishing" && mock != "Ready"
}

data class Diagnostics(val lines: List<String>, val events: List<Event>)

class Session(
    private val endpoint: Endpoint,
    private val reconnect: Boolean,
    private val output: GpsOutput?,
    private val lanAllowed: () -> Boolean,
    private val clock: () -> Long,
    relayPort: Int? = null,
    private val socketFactory: () -> Socket = { Socket() }
) : Sentences {
    private val relay = relayPort?.let { NmeaRelay(it) }
    internal val relayStatus get() = relay?.status
    @Volatile var status = Status(endpoint, Phase.CONNECTING, mock = if (output == null) "Off" else "Checking")
        private set
    private val cancelled = CountDownLatch(1)
    private val stopped get() = cancelled.count == 0L
    @Volatile private var socket: Socket? = null
    private val events = ArrayDeque<Event>()
    private val lines = ArrayDeque<String>()
    private val input = NmeaInput()
    private val parser = Nmea(this, clock)
    private val arrivals = ArrayDeque<Long>()
    private var lastPublication: Long? = null
    private var lastAuthCheck = Long.MIN_VALUE
    private var deadlineBase = 0L
    private var lastSentence = 0L
    private var failures = 0
    private var lastHeading = 0L
    private var lastDimension = 0L

    @Synchronized fun diagnostics() = Diagnostics(lines.toList(), events.toList())
    @Synchronized internal fun received() = input.snapshot(clock())

    @Synchronized fun startFailed(message: String) {
        event(message)
        status = status.copy(problem = message)
        stop()
    }

    private fun event(message: String) {
        val previous = events.lastOrNull()
        val repeated = previous?.text == message
        if (repeated) events.removeLast()
        else if (events.size == 30) events.removeFirst()
        events.addLast(Event(System.currentTimeMillis(), message, if (repeated) previous!!.times + 1 else 1))
    }

    // Only the worker accesses a live socket. Stop may close it during connect or read.
    fun run() {
        try {
            synchronized(this) {
                if (stopped) return
                event("Connecting to $endpoint")
                relay?.start()
                relayStatus?.let { event("External GPS: ${it.state} · 127.0.0.1:${it.port ?: RELAY_PORT}") }
                checkMock()
            }
            while (!stopped) {
                try {
                    if (!lanAllowed()) throw SecurityException()
                    socketFactory().use { client ->
                        socket = client
                        if (stopped) return
                        client.connect(endpoint.address(), 5000)
                        read(client)
                    }
                } catch (_: SecurityException) {
                    fail("Local network denied. Allow Nearby devices in app settings.", false)
                    return
                } catch (e: IOException) {
                    if (stopped) return
                    val allowed = lanAllowed()
                    val reason = when {
                        !allowed -> "Local network denied. Allow Nearby devices."
                        e is NoRouteToHostException -> "PC unreachable. Check Wi-Fi and the PC address."
                        e is ConnectException -> "Cannot connect. Check the simulator, TCP port and firewall."
                        e is EOFException -> "Server closed the connection. Check the simulator."
                        e is SocketTimeoutException && status.connectedAt != null && relayStatus?.port != null ->
                            "No valid NMEA for 5 s. Check the simulator."
                        e is SocketTimeoutException && status.connectedAt != null ->
                            "No valid fix for 5 s. Check the NMEA stream."
                        e is SocketTimeoutException -> "Connection timed out. Check Wi-Fi and the PC address."
                        else -> "TCP interrupted. Check Wi-Fi and the simulator."
                    }
                    val delay = fail(reason, reconnect && allowed) ?: return
                    if (cancelled.await(delay, TimeUnit.MILLISECONDS)) return
                    synchronized(this) {
                        if (stopped) return
                        status = status.copy(phase = Phase.CONNECTING, retryAt = null)
                    }
                } finally {
                    socket = null
                }
            }
        } finally {
            stop()
        }
    }

    private fun read(client: Socket) {
        val input = client.getInputStream()
        parser.resetConnection()
        val bytes = ByteArray(1024)
        synchronized(this) {
            if (stopped) return
            deadlineBase = clock()
            lastSentence = deadlineBase
            status = status.copy(phase = Phase.WAITING, connectedAt = deadlineBase, problem = null)
            event("TCP connected to $endpoint")
            relay?.poll()
        }
        var timeout = 0
        while (!stopped) {
            val nextDeadline = if (status.phase == Phase.STALE) streamDeadline() else deadlineBase + 2000
            val remaining = (nextDeadline - clock()).coerceIn(1, 200).toInt()
            if (timeout != remaining) {
                timeout = remaining
                client.soTimeout = timeout
            }
            val n = try { input.read(bytes) } catch (_: SocketTimeoutException) { 0 }
            if (stopped) return
            checkDeadline()
            if (n < 0) throw EOFException("Server closed the connection")
            if (n > 0) parser.feed(bytes, n)
            if (relay != null) synchronized(this) { relay.poll() }
        }
    }

    // A navigator can still use valid NMEA without an RMC/GGA pair, e.g. on pause.
    private fun streamDeadline() = (if (relayStatus?.port != null) lastSentence else deadlineBase) + 5000L

    @Synchronized private fun checkDeadline() {
        if (stopped) return
        val now = clock()
        val elapsed = now - deadlineBase
        if (elapsed >= 2000 && status.phase != Phase.STALE) {
            clearFix()
            status = status.copy(phase = Phase.STALE)
            event("No fresh fix for 2 s. GPS output paused.")
        }
        if (now >= streamDeadline()) throw SocketTimeoutException("No usable data for 5 s")
        if (now - lastHeading >= 2000 && status.heading != null) status = status.copy(heading = null)
        if (now - lastDimension >= 2000 && status.dimension != null) status = status.copy(dimension = null)
        if (now - lastAuthCheck >= 500) {
            if (!lanAllowed()) throw SecurityException()
            checkMock()
        }
    }

    private fun checkMock() {
        lastAuthCheck = clock()
        if (output == null) return
        if (!output.authorized()) {
            if (status.mock != "Unauthorized") {
                removeProvider()
                event("$mockFallback Select XP2NMEA as the mock location app.")
                status = status.copy(mock = "Unauthorized")
            }
        } else if (status.mock != "Publishing" && status.mock != "Incomplete") {
            status = status.copy(mock = "Ready")
        }
    }

    private fun removeProvider() {
        try {
            output?.remove()
        } catch (_: RuntimeException) {
            event("Could not remove GPS provider. Check Developer Options.")
        }
        if (status.mock == "Publishing") status = status.copy(mock = "Ready", publishedFix = null)
    }

    private val mockFallback get() = if (relayStatus?.port != null) "Mock GPS off." else "Receive only."

    private fun clearFix() {
        removeProvider()
        arrivals.clear()
        status = status.copy(rate = null, climb = null, dimension = null, heading = null)
    }

    @Synchronized private fun fail(reason: String, retry: Boolean): Long? {
        if (stopped) return null
        input.clear()
        clearFix()
        event(reason)
        val delay = if (retry) retryDelay(failures++) else null
        status = status.copy(phase = if (retry) Phase.RETRY else Phase.STOPPED,
            connectedAt = null, problem = reason, retryAt = delay?.let { clock() + it })
        return delay
    }

    @Synchronized fun stop() {
        if (stopped) return
        cancelled.countDown()
        relay?.close()
        input.clear()
        try { socket?.close() } catch (_: IOException) {}
        clearFix()
        event("Session stopped")
        status = status.copy(phase = Phase.STOPPED, connectedAt = null, retryAt = null, mock = "Off")
    }

    @Synchronized override fun line(raw: String, fields: List<String>?) {
        if (stopped) return
        if (lines.size == 20) lines.removeFirst()
        lines.addLast(if (fields != null) raw else "! $raw")
        if (fields == null) status = status.copy(errors = status.errors + 1)
        else {
            lastSentence = clock()
            relay?.enqueue(raw)
            input.accept(fields, lastSentence)
        }
    }

    @Synchronized override fun lost() {
        if (stopped || status.phase == Phase.LOST || status.phase == Phase.STALE) return
        clearFix()
        event("Simulator reports no fix. GPS output paused.")
        status = status.copy(phase = Phase.LOST)
    }

    @Synchronized override fun heading(value: Double?) {
        if (stopped) return
        lastHeading = clock()
        status = status.copy(heading = value)
    }

    @Synchronized override fun dimension(value: Int?) {
        if (stopped) return
        lastDimension = clock()
        status = status.copy(dimension = value)
    }

    @Synchronized override fun fix(value: Fix) {
        if (stopped) return
        checkDeadline()
        val now = clock()
        deadlineBase = now
        failures = 0
        if (!status.fresh) event("Receiving fresh fixes")
        arrivals.addLast(now)
        while (now - arrivals.first() > 2000) arrivals.removeFirst()
        val span = now - arrivals.first()
        status = status.copy(phase = Phase.STREAMING, last = value, lastAt = now,
            fixes = status.fixes + 1, climb = value.climb,
            rate = if (span > 0) (arrivals.size - 1) * 1000.0 / span else null)
        if (output == null || status.mock == "Unauthorized") return
        if (value.utcMillis == null || value.accuracy == null) {
            if (status.mock != "Incomplete") {
                removeProvider()
                event("$mockFallback Missing RMC date or PGRME accuracy. Use XP2NMEA plugin 2.1.0 or later.")
                status = status.copy(mock = "Incomplete", publishedFix = null)
            }
            return
        }
        try {
            val published = output.publish(value)
            val sent = clock()
            val gap = lastPublication?.let { maxOf(status.maxGap ?: 0, sent - it) }
            lastPublication = sent
            status = status.copy(publications = status.publications + 1, publishedFix = published,
                maxGap = gap, mock = "Publishing")
        } catch (e: RuntimeException) {
            removeProvider()
            val denied = e is SecurityException
            status = status.copy(mock = if (denied) "Unauthorized" else "Failed")
            event(if (denied) "$mockFallback Select XP2NMEA as the mock location app."
                else "GPS output failed. Check Android location settings. ${e.message.orEmpty()}")
        }
    }

    companion object {
        fun retryDelay(failures: Int) = minOf(10_000L, 1000L shl failures.coerceIn(0, 4))
    }
}
