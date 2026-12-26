package com.nmea

import android.os.SystemClock
import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.concurrent.thread

data class Simulator(val endpoint: Endpoint, val simulator: String, val version: String)

fun beacon(ip: String, message: String): Simulator? {
    if (message.length > 1024) return null
    try {
        JsonReader(StringReader(message)).use { json ->
            val values = mutableMapOf<String, String>()
            json.beginObject()
            while (json.hasNext()) {
                val key = json.nextName()
                if (key in values) return null
                when (key) {
                    "service", "version", "simulator" -> {
                        if (json.peek() != JsonToken.STRING) return null
                        val value = json.nextString()
                        if (value.isBlank() || value.length > 64 || value.any(Char::isISOControl)) return null
                        values[key] = value
                    }
                    "port" -> {
                        if (json.peek() != JsonToken.NUMBER) return null
                        values[key] = json.nextString()
                    }
                    else -> json.skipValue()
                }
            }
            json.endObject()
            if (json.peek() != JsonToken.END_DOCUMENT || values["service"] != "XP2NMEA") return null
            return Simulator(Endpoint.parse(ip, values["port"] ?: return null) ?: return null,
                values["simulator"] ?: return null, values["version"] ?: return null)
        }
    } catch (_: IOException) {
        return null
    } catch (_: IllegalStateException) {
        return null
    }
}

class Directory {
    private val seen = linkedMapOf<Endpoint, Pair<Simulator, Long>>()
    @Synchronized fun add(server: Simulator, now: Long) {
        seen[server.endpoint] = server to now
        if (seen.size > 64) seen.remove(seen.keys.first())
    }
    @Synchronized fun list(now: Long): List<Simulator> {
        seen.entries.removeIf { now - it.value.second >= 10_000 }
        return seen.values.map { it.first }
    }
}

class Discovery : AutoCloseable {
    private val directory = Directory()
    @Volatile var failed = false
        private set
    @Volatile private var channel: DatagramChannel? = null
    private val listener = thread(name = "XP2NMEA discovery") {
        try {
            DatagramChannel.open().use { socket ->
                channel = socket
                if (Thread.currentThread().isInterrupted) return@use
                socket.configureBlocking(false)
                socket.socket().reuseAddress = true
                socket.bind(InetSocketAddress(10111))
                val bytes = ByteBuffer.allocate(1025)
                val decoder = Charsets.UTF_8.newDecoder()
                while (!Thread.currentThread().isInterrupted) {
                    bytes.clear()
                    val from = socket.receive(bytes) as? InetSocketAddress
                    if (from == null) {
                        Thread.sleep(150)
                        continue
                    }
                    if (from.address !is Inet4Address || bytes.position() > 1024) continue
                    bytes.flip()
                    val text = try { decoder.decode(bytes).toString() } catch (_: IOException) { continue }
                    val server = beacon(from.address.hostAddress ?: continue, text) ?: continue
                    directory.add(server, SystemClock.elapsedRealtime())
                }
            }
        } catch (_: InterruptedException) {
            // Settings was closed.
        } catch (_: IOException) {
            failed = true
        } catch (_: SecurityException) {
            failed = true
        }
    }
    fun servers() = directory.list(SystemClock.elapsedRealtime())
    override fun close() {
        listener.interrupt()
        try { channel?.close() } catch (_: IOException) {}
    }
}
