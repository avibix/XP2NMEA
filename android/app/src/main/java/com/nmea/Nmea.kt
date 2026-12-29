package com.nmea

import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.math.abs

data class NativeMotion(val speedMps: Double, val speedAccuracy: Double, val bearingAccuracy: Double?)
data class DisplayUnits(val kmh: Double, val feet: Double, val fpm: Double)

data class Fix(
    val utc: String, val latitude: Double, val longitude: Double,
    val knots: Double, val track: Double?, val satellites: Int?,
    val msl: Double?, val separation: Double?,
    val utcDate: LocalDate?,
    val ellipsoid: Double? = null, val climb: Double? = null,
    val accuracy: Double? = null, val verticalAccuracy: Double? = null,
    val nativeMotion: NativeMotion? = null, val display: DisplayUnits? = null,
    val hdop: Double? = null, val quality: Int? = null
) {
    val utcMillis: Long? = utcDate?.atTime(
        utc.substring(0, 2).toInt(), utc.substring(2, 4).toInt(), utc.substring(4, 6).toInt(),
        utc.substringAfter('.', "").take(3).padEnd(3, '0').toInt() * 1_000_000
    )?.toInstant(ZoneOffset.UTC)?.toEpochMilli()
    // Older senders supply only knots. Never derive speed from position deltas.
    val speedMps get() = nativeMotion?.speedMps ?: (knots * 1852 / 3600)
}

interface Sentences {
    // Null fields indicate a bad checksum or an oversized line.
    fun line(raw: String, fields: List<String>?)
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
                if (length > buffer.size) {
                    activeUtc = null
                    sink.line("[Line exceeds 256 bytes]", null)
                } else if (length > 0) parse(String(buffer, 0, length, Charsets.US_ASCII).removeSuffix("\r"))
                length = 0
            } else if (length < buffer.size) buffer[length++] = b
            else length = buffer.size + 1
        }
    }

    private class Motion(val lat: Double, val lon: Double, val speed: Double, val track: Double?,
                         val date: LocalDate?) {
        var climb: Double? = null
        var accuracy: Double? = null
        var verticalAccuracy: Double? = null
        var ellipsoid: Double? = null
        var native: NativeMotion? = null
        var preciseLat: Double? = null
        var preciseLon: Double? = null
        var display: DisplayUnits? = null
    }
    private data class Height(val satellites: Int?, val msl: Double?, val geoid: Double?,
                              val hdop: Double?, val quality: Int)
    private class Pairing(val started: Long, var motion: Motion? = null, var height: Height? = null)
    private val pending = linkedMapOf<String, Pairing>()
    private val recent = ArrayDeque<Pair<LocalDate?, String>>()
    private var activeUtc: String? = null

    fun resetConnection() {
        length = 0
        activeUtc = null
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
        val previous = activeUtc
        activeUtc = null
        val f = if (checksum(s)) s.substring(1, s.length - 3).split(',') else null
        sink.line(s, f)
        if (f == null) return
        val id = f.first()
        fun field(i: Int) = f.getOrNull(i).orEmpty()
        // Garmin velocity and accuracy have no UTC. Only accept extensions
        // immediately following a valid RMC in this connection, before its GGA.
        if (id == "PGRMV" || id == "PGRME" || id == "PXPNV" || id == "PXPND" ||
            (id == "PTNL" && field(1) == "GGK")) {
            val utc = previous ?: return
            val pair = pending[utc] ?: return
            if (now() - pair.started >= 2000) return
            val motion = pair.motion ?: return
            activeUtc = utc
            when (id) {
                "PXPNV" -> {
                    if (field(1) != utc || f.size != 7) return
                    val lat = number(field(2))?.takeIf { abs(it) <= 90 } ?: return
                    val lon = number(field(3))?.takeIf { abs(it) <= 180 } ?: return
                    // RMC rounds minutes to four decimal places and knots to one.
                    if (abs(lat - motion.lat) > 0.00000085 || abs(lon - motion.lon) > 0.00000085) return
                    val speed = number(field(4))?.takeIf { it in 0.0..10000.0 } ?: return
                    if (abs(speed * 3600 / 1852 - motion.speed) > 0.051) return
                    val speedError = number(field(5))?.takeIf { it in 0.0..999.9 } ?: return
                    val angleError = if (motion.track == null || field(6).isEmpty()) null
                        else number(field(6))?.takeIf { it in 0.0..180.0 } ?: return
                    motion.native = NativeMotion(speed, speedError, angleError)
                    motion.preciseLat = lat
                    motion.preciseLon = lon
                }
                "PXPND" -> {
                    if (field(1) != utc || f.size != 5) return
                    motion.display = DisplayUnits(
                        number(field(2))?.takeIf { it in 0.0..36000.0 } ?: return,
                        number(field(3))?.takeIf { abs(it) <= 4e6 } ?: return,
                        number(field(4))?.takeIf { abs(it) <= 2e5 } ?: return
                    )
                }
                "PGRMV" -> if (f.size == 4 && number(field(1)) != null && number(field(2)) != null) {
                    motion.climb = number(field(3))?.takeIf { abs(it) <= 999.99 }
                }
                "PGRME" -> {
                    fun error(i: Int) = number(field(i))?.takeIf {
                        field(i + 1) == "M" && it in 0.0..999.9
                    }
                    motion.accuracy = error(1)
                    motion.verticalAccuracy = error(3)
                }
                "PTNL" -> {
                    val date = motion.date ?: return
                    if (field(2) != utc || field(3) != ggkDate.format(date) ||
                        coordinate(field(4), field(5), true) != motion.lat ||
                        coordinate(field(6), field(7), false) != motion.lon ||
                        (field(8).toIntOrNull() ?: 0) <= 0 ||
                        !field(11).startsWith("EHT") || field(12) != "M") return
                    motion.ellipsoid = number(field(11).drop(3))?.takeIf { abs(it) <= 1e6 }
                }
            }
            return
        }
        if (id.length != 5 || id.take(2) !in talkers) return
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
        if (!time.matches(utc)) return
        val t = now()
        while (pending.isNotEmpty() && t - pending.values.first().started >= 2000) {
            pending.remove(pending.keys.first())
        }
        val p = pending[utc] ?: Pairing(t)
        if (kind == "RMC") {
            if (field(2) != "A") return
            val speed = number(field(7))?.takeIf { it in 0.0..Float.MAX_VALUE.toDouble() } ?: return
            val track = if (field(8).isEmpty()) null else angle(field(8)) ?: return
            val date = if (field(9).isEmpty()) null else (parseDate(field(9)) ?: return)
            p.motion = Motion(
                coordinate(field(3), field(4), true) ?: return,
                coordinate(field(5), field(6), false) ?: return, speed, track, date
            )
            if (p.height == null) activeUtc = utc
        } else {
            if (quality == null || quality !in 1..9) return
            coordinate(field(2), field(3), true) ?: return
            coordinate(field(4), field(5), false) ?: return
            val satellites = if (field(7).isEmpty()) null
                else field(7).toIntOrNull()?.takeIf { it in 0..99 } ?: return
            fun metres(i: Int) = number(field(i))?.takeIf { field(i + 1) == "M" && abs(it) <= 1e6 }
            val altitude = if (field(9).isEmpty()) null else metres(9) ?: return
            val geoid = if (field(11).isEmpty()) null else metres(11) ?: return
            p.height = Height(satellites, altitude, geoid, number(field(8))?.takeIf { it in 0.0..999.9 }, quality)
        }
        val m = p.motion
        val h = p.height
        if (m == null || h == null) {
            pending[utc] = p
            if (pending.size > 24) pending.remove(pending.keys.first())
            return
        }
        pending.remove(utc)
        val key = m.date to utc
        if (key in recent) return
        recent.addLast(key)
        if (recent.size > 64) recent.removeFirst()
        sink.fix(Fix(utc, m.preciseLat ?: m.lat, m.preciseLon ?: m.lon, m.speed, m.track,
            h.satellites, h.msl, h.geoid, m.date, m.ellipsoid, m.climb, m.accuracy,
            m.verticalAccuracy, m.native, m.display, h.hdop, h.quality))
    }

    companion object {
        internal val talkers = setOf("GP", "GN", "GL")
        private val dateFormat = DateTimeFormatter.ofPattern("ddMMuu", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
        private val ggkDate = DateTimeFormatter.ofPattern("MMddyy", Locale.ROOT)

        internal fun parseDate(raw: String): LocalDate? {
            return try {
                LocalDate.parse(raw, dateFormat)
            } catch (_: DateTimeParseException) {
                null
            }
        }
        internal val time = Regex("""(?:[01]\d|2[0-3])[0-5]\d[0-5]\d(?:\.\d+)?""")
        private val decimal = Regex("""-?\d+(?:\.\d+)?""")
        internal fun number(s: String) = if (decimal.matches(s)) s.toDoubleOrNull()?.takeIf { it.isFinite() } else null
        private fun angle(s: String) = number(s)?.takeIf { it >= 0 && it < 360 }

        internal fun coordinate(s: String, hemi: String, lat: Boolean): Double? {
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
