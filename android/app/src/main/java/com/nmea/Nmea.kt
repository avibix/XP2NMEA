package com.nmea

import kotlin.math.abs

data class Fix(
    val utc: String, val latitude: Double, val longitude: Double,
    val knots: Double, val track: Double?, val satellites: Int?,
    val msl: Double?, val separation: Double?
) {
    val speedMps get() = knots * 1852 / 3600
    val ellipsoid get() = if (msl != null && separation != null) msl + separation else null
}

interface Sentences {
    fun line(raw: String, validChecksum: Boolean)
    fun fix(value: Fix)
    fun lost()
    fun heading(value: Double?)
    fun dimension(value: Int?)
}

// One reader per session. Only the duplicate filter survives a reconnect.
class Nmea(
    private val sink: Sentences,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private val buffer = ByteArray(256)
    private var length = 0

    fun feed(bytes: ByteArray, count: Int = bytes.size) {
        for (i in 0 until count) {
            val b = bytes[i]
            if (b == 10.toByte()) {
                if (length > buffer.size) sink.line("[Line exceeds 256 bytes]", false)
                else if (length > 0) parse(String(buffer, 0, length, Charsets.US_ASCII).removeSuffix("\r"))
                length = 0
            } else if (length < buffer.size) buffer[length++] = b
            else length = buffer.size + 1
        }
    }

    private data class Motion(val lat: Double, val lon: Double, val speed: Double, val track: Double?)
    private data class Height(val satellites: Int?, val msl: Double?, val geoid: Double?)
    private class Pairing(val started: Long, var motion: Motion? = null, var height: Height? = null)
    private val pending = linkedMapOf<String, Pairing>()
    private val recent = ArrayDeque<String>()

    fun resetConnection() {
        length = 0
        pending.clear()
    }

    private fun checksum(s: String): Boolean {
        val star = s.length - 3
        if (star < 2 || s[0] != '$' || s[star] != '*' || s.indexOf('*') != star) return false
        var xor = 0
        for (i in 1 until star) {
            if (s[i].code !in 32..126 || s[i] == '$') return false
            xor = xor xor s[i].code
        }
        val high = s[star + 1].digitToIntOrNull(16) ?: return false
        val low = s[star + 2].digitToIntOrNull(16) ?: return false
        return xor == high * 16 + low
    }

    private fun parse(s: String) {
        val ok = checksum(s)
        sink.line(s, ok)
        if (!ok) return
        val f = s.substring(1, s.length - 3).split(',')
        val id = f.first()
        if (id.length != 5 || id.take(2) !in talkers) return
        fun field(i: Int) = f.getOrNull(i).orEmpty()
        val kind = id.drop(2)
        when (kind) {
            "HDT" -> return sink.heading(if (field(2) == "T") angle(field(1)) else null)
            "GSA" -> return sink.dimension(field(2).toIntOrNull()?.takeIf { it in 1..3 })
            "RMC", "GGA" -> Unit
            else -> return
        }
        val quality = field(6).toIntOrNull()
        if ((kind == "RMC" && field(2) == "V") || (kind == "GGA" && quality == 0)) {
            pending.clear()
            sink.lost()
            return
        }
        val utc = field(1)
        if (!time.matches(utc) || utc in recent) return
        val t = now()
        while (pending.isNotEmpty() && t - pending.values.first().started >= 2000) {
            pending.remove(pending.keys.first())
        }
        val p = pending[utc] ?: Pairing(t)
        if (kind == "RMC") {
            if (field(2) != "A") return
            val speed = number(field(7))?.takeIf { it in 0.0..Float.MAX_VALUE.toDouble() } ?: return
            val track = if (field(8).isEmpty()) null else angle(field(8)) ?: return
            p.motion = Motion(
                coordinate(field(3), field(4), true) ?: return,
                coordinate(field(5), field(6), false) ?: return, speed, track
            )
        } else {
            if (quality == null || quality !in 1..9) return
            coordinate(field(2), field(3), true) ?: return
            coordinate(field(4), field(5), false) ?: return
            val satellites = if (field(7).isEmpty()) null
                else field(7).toIntOrNull()?.takeIf { it in 0..99 } ?: return
            fun metres(i: Int) = number(field(i))?.takeIf { field(i + 1) == "M" && abs(it) <= 1e6 }
            val altitude = if (field(9).isEmpty()) null else metres(9) ?: return
            val geoid = if (field(11).isEmpty()) null else metres(11) ?: return
            p.height = Height(satellites, altitude, geoid)
        }
        val m = p.motion
        val h = p.height
        if (m == null || h == null) {
            pending[utc] = p
            if (pending.size > 24) pending.remove(pending.keys.first())
            return
        }
        pending.remove(utc)
        recent.addLast(utc)
        if (recent.size > 64) recent.removeFirst()
        sink.fix(Fix(utc, m.lat, m.lon, m.speed, m.track, h.satellites, h.msl, h.geoid))
    }

    companion object {
        private val talkers = setOf("GP", "GN", "GL")
        private val time = Regex("""(?:[01]\d|2[0-3])[0-5]\d[0-5]\d(?:\.\d+)?""")
        private val decimal = Regex("""-?\d+(?:\.\d+)?""")
        private fun number(s: String) = if (decimal.matches(s)) s.toDoubleOrNull()?.takeIf { it.isFinite() } else null
        private fun angle(s: String) = number(s)?.takeIf { it >= 0 && it < 360 }

        private fun coordinate(s: String, hemi: String, lat: Boolean): Double? {
            val digits = if (lat) 2 else 3
            if (s.substringBefore('.').length != digits + 2 || !decimal.matches(s) || s.startsWith('-')) return null
            val degrees = s.take(digits).toInt()
            val minutes = number(s.drop(digits)) ?: return null
            if (minutes >= 60) return null
            val result = degrees + minutes / 60
            if (result > (if (lat) 90 else 180)) return null
            return when (hemi) {
                if (lat) "N" else "E" -> result
                if (lat) "S" else "W" -> -result
                else -> null
            }
        }
    }
}

class ClimbRate {
    private val samples = ArrayDeque<Pair<Long, Double>>()
    fun reset() = samples.clear()
    fun sample(ms: Long, altitude: Double?): Double? {
        if (altitude == null || samples.isNotEmpty() && ms - samples.last().first >= 2000) reset()
        if (altitude == null) return null
        samples.addLast(ms to altitude)
        while (samples.size > 2 && ms - samples[1].first >= 2000) samples.removeFirst()
        val (start, height) = samples.first()
        return if (ms - start >= 2000) (altitude - height) * 1000 / (ms - start) else null
    }
}
