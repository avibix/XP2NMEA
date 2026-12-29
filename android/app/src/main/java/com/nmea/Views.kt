package com.nmea

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import kotlin.math.abs
import kotlin.math.roundToInt
import java.util.Locale

const val MISSING = "---"
const val FILL = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
val ink = Color.rgb(11, 17, 26)
val panel = Color.rgb(18, 30, 44)
val border = Color.rgb(40, 58, 76)
val white = Color.rgb(239, 246, 254)
val muted = Color.rgb(150, 171, 192)
val mint = Color.rgb(80, 227, 194)
val amber = Color.rgb(255, 197, 110)
val coral = Color.rgb(255, 135, 128)
val blue = Color.rgb(142, 194, 255)

fun Context.dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
fun View.pad(x: Int, y: Int) = setPadding(context.dp(x), context.dp(y), context.dp(x), context.dp(y))
fun Context.box(color: Int, radius: Int = 12, stroke: Int = Color.TRANSPARENT) =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }

fun View.action(color: Int, outline: Int = Color.TRANSPARENT, click: () -> Unit) {
    background = RippleDrawable(ColorStateList.valueOf(0x33888888), context.box(color, 12, outline), null)
    isFocusable = true
    setOnClickListener { click() }
}

fun Context.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

fun <T: View> LinearLayout.put(child: T, w: Int = FILL, h: Int = WRAP, weight: Float = 0f, top: Int = 0): T {
    addView(child, LinearLayout.LayoutParams(
        if (w > 0) context.dp(w) else w, if (h > 0) context.dp(h) else h, weight
    ).apply { topMargin = context.dp(top) })
    return child
}
fun LinearLayout.divider(top: Int = 0) = put(View(context).apply { setBackgroundColor(border) }, h = 1, top = top)
fun Context.label(value: String = "", size: Int = 14, color: Int = white,
                  mono: Boolean = false, bold: Boolean = false) = TextView(this).apply {
    text = value
    textSize = size.toFloat()
    includeFontPadding = false
    gravity = Gravity.CENTER_VERTICAL
    setTextColor(color)
    typeface = Typeface.create(if (mono) "monospace" else "sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
}

fun TextView.show(value: String, color: Int = white) {
    if (text.toString() != value) text = value
    if (currentTextColor != color) setTextColor(color)
}

fun LinearLayout.section(title: String) = put(context.label(title, 12, mint, mono = true, bold = true)
    .apply { letterSpacing = 0.08f }, top = 20).also { it.pad(0, 6) }

fun LinearLayout.detail(title: String): TextView {
    val r = put(context.row()).apply { minimumHeight = context.dp(31) }
    r.put(context.label(title, color = muted), 0, weight = 1f)
    return r.put(context.label(MISSING, mono = true), WRAP)
}

fun format(pattern: String, vararg args: Any) = String.format(Locale.US, pattern, *args)
fun coordinate(value: Double) = format("%.6f°", if (abs(value) < 0.0000005) 0.0 else value)

fun duration(ms: Long): String = format("%02d:%02d:%02d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60)
fun age(ms: Long?) = when {
    ms == null -> MISSING
    ms < 1000 -> "$ms ms"
    ms < 60000 -> format("%.1f s", ms / 1000.0)
    else -> duration(ms)
}
fun utc(time: String?) = if (time == null) MISSING else time.take(2) + ":" + time.substring(2, 4) + ":" + time.drop(4)

class Dashboard(private val context: Context) {
    private val spacing = ((context.resources.configuration.screenHeightDp - 760) / 12).coerceIn(0, 12)
    val root = context.column()
    private val status = context.label(size = 15, mono = true, bold = true)
    private val endpoint = context.label(size = 14, color = muted, mono = true)
    private val issue = context.label(size = 13, color = amber)
    private val fix = context.label(size = 13, mono = true, bold = true)
    private val lat = context.label(size = 27, mono = true, bold = true)
    private val lon = context.label(size = 27, mono = true, bold = true)
    private val rmcTime = context.label(size = 13, mono = true)
    private val inputGroups = mutableListOf<InputSection>()
    private val metrics = mutableListOf<TextView>()
    private val mock: TextView
    private val rate: TextView
    private val last: TextView
    private val connected: TextView

    init {
        with(root) {
            pad(20, 6 + spacing)
            put(status, top = 6)
            put(endpoint, top = 5)
            put(issue, top = 6)
            val card = put(context.column(), top = 16 + spacing)
            card.background = context.box(panel, 16, border)
            card.pad(6, 16 + spacing)
            card.put(fix).gravity = Gravity.CENTER
            fun coordinateRow(name: String, value: TextView, top: Int) {
                val line = card.put(context.row(), top = top)
                line.gravity = Gravity.CENTER
                line.put(context.label(name, 13, muted, mono = true), 40)
                line.put(value, WRAP)
            }
            coordinateRow("LAT", lat, 9)
            coordinateRow("LON", lon, 3)
            card.put(rmcTime, top = 10).gravity = Gravity.CENTER
            for ((a, b) in listOf("GROUND SPEED" to "ALTITUDE", "TRACK" to "HEADING", "VERTICAL SPEED" to "SATELLITES")) {
                val r = put(context.row(), top = 18 + spacing)
                for (title in listOf(a, b)) {
                    val cell = r.put(context.column(), 0, weight = 1f)
                    cell.put(context.label(title, 12, muted, mono = true)).gravity = Gravity.CENTER
                    metrics += cell.put(context.label(size = 23, bold = true), top = 3).apply { gravity = Gravity.CENTER }
                }
            }
            divider(18 + spacing)
            put(Space(context), h = 4 + spacing)
            mock = detail("Mock location")
            rate = detail("Update rate")
            last = detail("Last update")
            connected = detail("Connected")
            listOf(mock, rate, last, connected).forEach { it.minimumHeight = context.dp(31 + spacing / 2) }
            divider(18)
            section("NMEA INPUT")
            put(context.label("Received fields in original units. --- means blank.", 13, muted))
            for (group in decodeInput(emptyMap())) inputGroups += InputSection(this, group.name)
            put(Space(context), h = 16)
        }
    }

    internal fun render(s: Status, now: Long, address: String, problem: String?, units: List<Int>,
                        mockHint: String, packet: Packet) {
        val delay = s.retryAt?.let { "  ·  ${maxOf(0, it - now + 999) / 1000}s" }.orEmpty()
        val state = if (s.connectedAt != null) "CONNECTED" else s.phase.label.uppercase()
        status.show("●  $state$delay", if (s.connectedAt != null) mint else if (s.active) amber else muted)
        endpoint.show(if (s.active) s.endpoint.toString() else address, muted)
        issue.visibility = if (problem.isNullOrBlank()) View.GONE else View.VISIBLE
        issue.show(problem.orEmpty(), amber)
        val f = s.last.takeIf { s.fresh }
        val dim = when (s.dimension) { 2 -> "2D"; 3 -> "3D"; 1 -> "NO FIX"; else -> MISSING }
        val label = when (s.phase) {
            Phase.STREAMING -> "GPS FIX   $dim"
            Phase.STALE, Phase.LOST, Phase.WAITING -> s.phase.label.uppercase()
            else -> "GPS FIX   $MISSING"
        }
        fix.show(label, if (s.fresh) mint else if (s.active) amber else muted)
        lat.show(f?.let { coordinate(it.latitude) } ?: MISSING)
        lon.show(f?.let { coordinate(it.longitude) } ?: MISSING)
        fun angle(value: Double?) = value?.let { format("%03d°", it.roundToInt() % 360) }
        val values = listOf(
            f?.let { if (units[1] == 0) format("%.0f kt", it.knots) else format("%.0f km/h", it.knots * 1.852) },
            f?.msl?.let { if (units[0] == 0) format("%,.0f ft", it / .3048) else format("%,.0f m", it) }?.replace(',', ' '),
            angle(f?.track), angle(s.heading),
            s.climb?.let { if (units[2] == 0) format("%+.0f fpm", it * 60 / .3048) else format("%+.1f m/s", it) },
            f?.satellites?.toString()
        )
        metrics.forEachIndexed { i, view -> view.show(values[i] ?: MISSING, if (values[i] == null) muted else white) }
        val mode = if (!s.active) mockHint else if (s.receiveOnly) "Receive only" else s.mock
        mock.show(mode, if (mode == "Publishing") mint else if (mode == "Receive only") amber else muted)
        rate.show(s.rate?.let { format("%.1f Hz", it) } ?: MISSING)
        last.show(age(s.lastAt?.let { now - it }))
        connected.show(s.connectedAt?.let { duration(now - it) } ?: MISSING)
        rmcTime.show(packet.rmcStamp(), if ("RMC" in packet) blue else muted)
        decodeInput(packet).forEachIndexed { i, group -> inputGroups[i].render(group) }
    }
}

private class InputSection(root: LinearLayout, title: String) {
    private val context = root.context
    private val header = root.put(context.row(), top = 18)
    private val source = header.put(context.label(size = 13, mono = true, bold = true), WRAP)
    private val body = root.put(context.column(), top = 5)
    private val rows = mutableListOf<Pair<TextView, TextView>>()

    init {
        header.put(context.label(title, 14, white, bold = true), 0, weight = 1f).pad(10, 4)
        body.background = context.box(panel, 12, border)
        body.pad(12, 6)
    }

    fun render(group: InputGroup) {
        source.show(if (group.received) group.id else "${group.id} · Missing", if (group.received) mint else amber)
        body.visibility = if (group.received) View.VISIBLE else View.GONE
        if (!group.received) return
        while (rows.size < group.rows.size) {
            val line = body.put(context.row()).apply { minimumHeight = context.dp(32) }
            val label = line.put(context.label(size = 13, color = muted), 0, weight = 0.43f)
            val value = line.put(context.label(size = 13, mono = true), 0, weight = 0.57f)
            value.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            rows += label to value
        }
        rows.forEachIndexed { i, (label, value) ->
            val row = group.rows.getOrNull(i)
            (label.parent as View).visibility = if (row == null) View.GONE else View.VISIBLE
            if (row != null) {
                label.show(row.first, muted)
                val color = when (row.second) {
                    null -> muted
                    "Missing", "Invalid" -> amber
                    else -> white
                }
                value.show(row.second ?: MISSING, color)
            }
        }
    }
}

class DiagnosticsView(context: Context) {
    val root = context.column().apply { pad(20, 4) }
    private val fields = listOf("TCP / fix", "Last fix UTC", "Valid fixes", "Checksum / line errors",
        "Mock location", "GPS date (UTC)", "GPS satellites", "GPS altitude (MSL)", "GPS altitude (WGS84)",
        "GPS accuracy (H)", "GPS accuracy (V)",
        "Published", "Longest gap").map { root.detail(it) }
    private val events = root.run { section("SESSION EVENTS"); put(context.label(size = 13, mono = true)) }
    private val lines = root.run { section("RECENT NMEA"); put(context.label(size = 12, mono = true), top = 4) }
    private val stamp = java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
    init {
        lines.setTextIsSelectable(true)
        lines.setLineSpacing(context.dp(4).toFloat(), 1f)
    }

    fun render(s: Status, log: Diagnostics?) {
        fun metres(value: Double?) = value?.let { format("%.1f m", it) } ?: MISSING
        listOf(s.phase.label, utc(s.last?.utc), s.fixes.toString(), s.errors.toString(), s.mock,
            s.publishedFix?.utcDate?.toString() ?: MISSING,
            s.publishedFix?.satellites?.toString() ?: MISSING,
            metres(s.publishedFix?.msl), metres(s.publishedFix?.ellipsoid),
            metres(s.publishedFix?.accuracy), metres(s.publishedFix?.takeIf { it.ellipsoid != null }?.verticalAccuracy),
            s.publications.toString(), age(s.maxGap)).forEachIndexed { i, value -> fields[i].show(value) }
        events.show(log?.events?.asReversed()?.joinToString("\n\n") {
            "${stamp.format(java.util.Date(it.wallTime))}  ${it.text}" + if (it.times > 1) " ×${it.times}" else ""
        }.orEmpty().ifEmpty { "No events yet" }, muted)
        lines.show(log?.lines?.asReversed()?.joinToString("\n").orEmpty().ifEmpty { "Waiting for sentences" }, blue)
    }
}
