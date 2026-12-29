package com.nmea

internal typealias Packet = Map<String, List<String>>

// Display only. The plugin starts a burst with RMC and ends it with the last
// GSV page. Keep the previous burst while TCP is delivering the next one.
internal class NmeaInput {
    private val current = mutableMapOf<String, List<String>>()
    private var previous: Packet = emptyMap()
    private var started = 0L
    private var previousStart = 0L

    fun clear() {
        current.clear()
        previous = emptyMap()
    }

    private fun finish() {
        previous = current.toMap()
        previousStart = started
        current.clear()
    }

    fun accept(fields: List<String>, now: Long) {
        val id = fields.first()
        val key = when {
            id == "PTNL" && fields.getOrNull(1) == "GGK" -> "GGK"
            id == "PGRMV" || id == "PGRME" || id == "PGRMZ" || id == "PXPNV" || id == "PXPND" -> id
            id.length == 5 && id.take(2) in Nmea.talkers -> id.drop(2)
            else -> return
        }
        val slot = when (key) {
            "RMC", "GGA", "GLL", "VTG", "HDT", "HDM", "GSA", "PGRMV", "PGRME", "PGRMZ",
            "PXPNV", "PXPND", "GGK" -> key
            "GSV" -> {
                val page = fields.getOrNull(2)?.toIntOrNull() ?: return
                if (page !in 1..9) return
                "GSV$page"
            }
            else -> return
        }
        if (now - started >= 2000) clear()
        // Also accept a matching GGA before RMC, as the GPS parser does.
        val startsBurst = key == "RMC" && current["GGA"]?.getOrNull(1) != fields.getOrNull(1)
        if (current.isNotEmpty() && (startsBurst || slot in current)) finish()
        if (current.isEmpty()) started = now
        current[slot] = fields
        if (key == "GSV" && fields[1] == fields[2]) finish()
    }

    fun snapshot(now: Long): Packet = when {
        previous.isNotEmpty() && now - previousStart < 2000 &&
            (current.isEmpty() || now - started < 200) -> previous
        now - started < 2000 -> current.toMap()
        else -> emptyMap()
    }
}

internal data class InputGroup(val id: String, val name: String, val received: Boolean,
                               val rows: List<Pair<String, String?>>)

// Keep transmitted precision and units. Do not copy values between sentences,
// even when two of them normally report the same position, time or speed.
private class Fields(private val data: List<String>) {
    val rows = mutableListOf<Pair<String, String?>>()
    fun raw(i: Int) = data.getOrNull(i)?.ifEmpty { null }
    fun row(label: String, value: String?) { rows += label to value }
    fun code(i: Int, vararg meanings: Pair<String, String>): String? {
        val value = raw(i) ?: return null
        val meaning = meanings.firstOrNull { it.first == value }?.second ?: return value
        return "$value · $meaning"
    }
    fun number(i: Int, suffix: String = "", marker: String? = null, prefix: String = ""): String? {
        val value = raw(i) ?: return null
        if (!value.startsWith(prefix) || Nmea.number(value.drop(prefix.length)) == null ||
            (marker != null && raw(i + 1) != marker)) return "Invalid"
        return value.drop(prefix.length) + suffix
    }
    fun time(i: Int) = raw(i)?.let {
        if (Nmea.time.matches(it)) it.take(2) + ":" + it.substring(2, 4) + ":" + it.drop(4) else "Invalid"
    }
    fun date(i: Int, monthFirst: Boolean = false) = raw(i)?.let {
        val dmy = if (monthFirst && it.length == 6) it.substring(2, 4) + it.take(2) + it.drop(4) else it
        Nmea.parseDate(dmy)?.toString() ?: "Invalid"
    }
    fun position(i: Int) {
        fun coordinateAt(index: Int, latitude: Boolean): String? {
            val value = raw(index) ?: return null
            val hemi = raw(index + 1).orEmpty()
            if (Nmea.coordinate(value, hemi, latitude) == null) return "Invalid"
            val digits = if (latitude) 2 else 3
            return "${value.take(digits)}°${value.drop(digits)}′ $hemi"
        }
        row("Latitude", coordinateAt(i, true))
        row("Longitude", coordinateAt(i + 2, false))
    }
    fun status(i: Int) = code(i, "A" to "Valid", "V" to "Void")
    fun dimension(i: Int) = code(i, "1" to "No fix", "2" to "2D", "3" to "3D")
}

internal fun Packet.rmcStamp(): String {
    val rmc = Fields(get("RMC").orEmpty())
    return "RMC  ${rmc.date(9) ?: "---"}  ${rmc.time(1) ?: "---"} UTC"
}

internal fun decodeInput(packet: Packet): List<InputGroup> = buildList {
    fun group(key: String, name: String, read: Fields.() -> Unit) {
        val data = packet[key]
        val source = if (key == "GGK") "PTNL,GGK" else data?.first() ?: key
        add(InputGroup(source, name, data != null, Fields(data.orEmpty()).apply(read).rows))
    }
    group("RMC", "Navigation") {
        row("UTC", time(1))
        row("Date (UTC)", date(9))
        row("Status", status(2))
        position(3)
        row("Ground speed", number(7, " kt"))
        row("True track", number(8, "°"))
        row("Magnetic variation", number(10, "°")?.let {
            if (it == "Invalid" || raw(11) !in listOf("E", "W")) "Invalid" else "$it ${raw(11)}"
        })
    }
    group("GGA", "GPS fix") {
        row("UTC", time(1))
        position(2)
        row("Quality", code(6, "0" to "No fix", "1" to "GPS", "2" to "DGPS"))
        row("Satellites used", number(7))
        row("HDOP", number(8))
        row("MSL altitude", number(9, " m", "M"))
        row("Geoid separation", number(11, " m", "M"))
        row("DGPS age", number(13, " s"))
        row("Station ID", raw(14))
    }
    group("GGK", "WGS84 height") {
        row("UTC", time(2))
        row("Date (UTC)", date(3, monthFirst = true))
        position(4)
        row("Fix quality", number(8))
        row("Satellites used", number(9))
        row("DOP", number(10))
        row("Ellipsoid height", number(11, " m", "M", "EHT"))
    }
    group("GLL", "Geographic position") {
        row("UTC", time(5))
        row("Status", status(6))
        position(1)
    }
    group("VTG", "Track and speed") {
        row("True track", number(1, "°", "T"))
        row("Magnetic track", number(3, "°", "M"))
        row("Speed (knots)", number(5, " kt", "N"))
        row("Speed (km/h)", number(7, " km/h", "K"))
    }
    group("HDT", "True heading") { row("Heading", number(1, "°", "T")) }
    group("HDM", "Magnetic heading") { row("Heading", number(1, "°", "M")) }
    group("PGRMZ", "Altitude") {
        row("Altitude", number(1, " ft", "f"))
        row("Fix", dimension(3))
    }
    group("PGRMV", "Velocity") {
        row("East", number(1, " m/s"))
        row("North", number(2, " m/s"))
        row("Up", number(3, " m/s"))
    }
    group("PGRME", "Estimated error") {
        row("Horizontal", number(1, " m", "M"))
        row("Vertical", number(3, " m", "M"))
        row("Total", number(5, " m", "M"))
    }
    group("PXPNV", "Simulator motion") {
        row("UTC", time(1))
        row("Latitude", number(2, "°"))
        row("Longitude", number(3, "°"))
        row("Speed", number(4, " m/s"))
        row("Speed error (sim)", number(5, " m/s"))
        row("Track error (sim)", number(6, "°"))
    }
    group("PXPND", "Display units") {
        row("UTC", time(1))
        row("Ground speed", number(2, " km/h"))
        row("MSL altitude", number(3, " ft"))
        row("Vertical speed", number(4, " fpm"))
    }
    group("GSA", "Active satellites") {
        row("Selection", code(1, "A" to "Auto", "M" to "Manual"))
        row("Fix", dimension(2))
        row("Satellite IDs", (3..14).mapNotNull { raw(it) }.joinToString(" ").ifEmpty { null })
        row("PDOP", number(15))
        row("HDOP", number(16))
        row("VDOP", number(17))
    }
    add(satellitesInView(packet.filterKeys { it.startsWith("GSV") }))
}

private fun satellitesInView(pages: Packet): InputGroup {
    val first = pages.values.firstOrNull()
    val total = first?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..9 }
    val sky = Fields(first.orEmpty())
    sky.row("Total satellites", sky.number(3))
    if (first != null && total == null) sky.row("Pages", "Invalid")
    for (page in 1..(total ?: 0)) {
        val data = pages["GSV$page"]
        sky.row("Page $page / $total", when {
            data == null -> "Missing"
            data[0] != first?.first() || data[1] != first[1] || data.getOrNull(3) != first.getOrNull(3) -> "Invalid"
            else -> "Elev · Az · SNR"
        })
        if (data == null) continue
        val sat = Fields(data)
        for (i in 4..16 step 4) {
            if (i >= data.size) break
            val values = listOf(sat.number(i + 1, "°"), sat.number(i + 2, "°"), sat.number(i + 3))
            sky.row("ID ${sat.raw(i) ?: "---"}", values.joinToString(" · ") { it ?: "---" })
        }
    }
    return InputGroup(first?.first() ?: "GSV", "Satellites in view", first != null, sky.rows)
}
