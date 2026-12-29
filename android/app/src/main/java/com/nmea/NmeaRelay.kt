package com.nmea

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

internal const val RELAY_PORT = 10110
internal const val RELAY_ADDRESS = "127.0.0.1:$RELAY_PORT"

internal data class RelayStatus(val state: String, val port: Int? = null, val clients: Int = 0, val bytes: Long = 0) {
    val summary get() = if (state == "Listening") "$clients connected" else state
}

// Driven by the upstream TCP worker. A stalled navigator must never block mock GPS.
internal class NmeaRelay(private val port: Int) : Closeable {
    private var server: ServerSocketChannel? = null
    private val peers = mutableMapOf<SocketChannel, ByteBuffer>()
    private val discard = ByteBuffer.allocate(256)
    @Volatile var status = RelayStatus("Starting")
        private set

    fun start() {
        try {
            val listener = ServerSocketChannel.open()
            server = listener
            listener.configureBlocking(false)
            listener.socket().reuseAddress = true
            listener.socket().bind(InetSocketAddress("127.0.0.1", port), 4)
            status = RelayStatus("Listening", listener.socket().localPort)
        } catch (_: IOException) {
            close()
            status = RelayStatus("Bind failed")
        } catch (_: SecurityException) {
            close()
            status = RelayStatus("Denied")
        }
    }

    // Only complete checksum-valid sentences enter here, including unknown vendor types.
    fun enqueue(raw: String) {
        if (peers.isEmpty()) return
        val bytes = (raw + "\r\n").toByteArray(Charsets.US_ASCII)
        peers.entries.removeAll { (channel, queue) ->
            if (queue.remaining() >= bytes.size) {
                queue.put(bytes)
                false
            } else {
                runCatching { channel.close() }
                true
            }
        }
    }

    fun poll() {
        val listener = server ?: return
        // Bound work per upstream read, even if a local app keeps connecting.
        for (i in 0 until MAX_CLIENTS) {
            val peer = try { listener.accept() } catch (_: IOException) { break } ?: break
            try {
                if (peers.size >= MAX_CLIENTS) peer.close() else {
                    peer.configureBlocking(false)
                    peer.socket().tcpNoDelay = true
                    peers[peer] = ByteBuffer.allocate(8192)
                }
            } catch (_: IOException) {
                runCatching { peer.close() }
            }
        }
        var sent = 0
        peers.entries.removeAll { (channel, queue) ->
            try {
                discard.clear()
                if (channel.read(discard) < 0) {
                    channel.close()
                    true
                } else {
                    if (queue.position() > 0) {
                        queue.flip()
                        sent += channel.write(queue)
                        queue.compact()
                    }
                    false
                }
            } catch (_: IOException) {
                runCatching { channel.close() }
                true
            }
        }
        if (sent > 0 || peers.size != status.clients)
            status = status.copy(clients = peers.size, bytes = status.bytes + sent)
    }

    override fun close() {
        runCatching { server?.close() }
        server = null
        peers.keys.forEach { runCatching { it.close() } }
        peers.clear()
        status = RelayStatus("Off")
    }

    private companion object {
        const val MAX_CLIENTS = 4
    }
}
