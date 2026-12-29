package com.nmea

import android.Manifest.permission.ACCESS_LOCAL_NETWORK
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.window.OnBackInvokedDispatcher
import android.widget.*

class MainActivity : Activity() {
    private val dashboard by lazy { Dashboard(this) }
    private val monitor by lazy { ReceiverMonitor(this) }
    private val diagnostics by lazy {
        DiagnosticsView(this, monitor, ::toggleMonitor) {
            pages[1].scrollTo(0, 0)
            render()
        }
    }
    private var startMonitor = false
    private lateinit var pages: List<ScrollView>
    private lateinit var tabs: List<TextView>
    private lateinit var command: TextView
    private lateinit var title: TextView
    private lateinit var gear: ImageButton
    private lateinit var ip: EditText
    private lateinit var port: EditText
    private lateinit var discover: Switch
    private lateinit var mock: Switch
    private lateinit var relay: Switch
    private lateinit var extended: Switch
    private lateinit var retry: Switch
    private lateinit var setup: TextView
    private lateinit var lan: TextView
    private lateinit var notifications: TextView
    private lateinit var available: LinearLayout
    private lateinit var search: TextView
    private lateinit var validation: TextView
    private val units = MutableList(3) { 0 }
    private var page = 0
    private var discovery: Discovery? = null
    private var listed = emptyList<Simulator>()
    private var resumed = false
    private var pendingConnect = false
    private var request = 0
    private var failure: String? = null
    private var lastButton = ""
    private val session get() = StreamService.current
    private val running get() = session?.status?.active == true

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        request = state?.getInt("request") ?: 0
        pendingConnect = state?.getBoolean("pending") == true
        val root = column().apply { setBackgroundColor(ink) }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
        val header = root.put(row(), h = 58)
        header.pad(16, 0)
        header.put(ImageView(this).apply {
            setImageResource(R.drawable.plane)
            setColorFilter(mint)
            rotation = 35f
        }, 32, 32)
        title = header.put(label(size = 20, bold = true).apply { letterSpacing = .04f; pad(10, 0) }, 0, weight = 1f)
        gear = header.put(ImageButton(this).apply {
            setImageResource(R.drawable.gear)
            setColorFilter(muted)
            contentDescription = "Open settings"
            action(Color.TRANSPARENT) { switchTo(2) }
        }, 48, 48)
        root.divider()

        pages = listOf(dashboard.root, diagnostics.root, settingsPage(state)).map { content ->
            root.put(ScrollView(this).apply {
                addView(content)
                isVerticalScrollBarEnabled = false
            }, FILL, 0, 1f)
        }
        val controls = root.put(column())
        controls.pad(20, 10)
        command = controls.put(label(size = 16, bold = true).apply {
            gravity = Gravity.CENTER
            letterSpacing = .08f
        }, h = 56)
        root.divider()
        val nav = root.put(row(), h = 64)
        tabs = listOf("Dashboard", "NMEA", "Settings").mapIndexed { i, text ->
            nav.put(label(text, 12, bold = true).apply {
                gravity = Gravity.CENTER
                compoundDrawablePadding = dp(4)
                action(Color.TRANSPARENT) { switchTo(i) }
            }, 0, WRAP, 1f).apply { pad(0, 8) }
        }
        setContentView(root)
        diagnostics.select(state?.getInt("nmeaTab") ?: 0)
        switchTo(state?.getInt("page") ?: 0)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            when {
                page == 0 -> moveTaskToBack(true)
                page == 1 && diagnostics.selected != 0 -> {
                    diagnostics.select(0)
                    pages[1].scrollTo(0, 0)
                    render()
                }
                else -> switchTo(0)
            }
        }
    }

    private fun switchTo(index: Int) {
        currentFocus?.let {
            getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
        page = index
        title.text = listOf("XP2NMEA", "NMEA", "Settings")[page]
        gear.visibility = if (index == 2) View.INVISIBLE else View.VISIBLE
        pages.forEachIndexed { i, view -> view.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { i, tab ->
            val color = if (i == index) mint else muted
            val icon = getDrawable(listOf(R.drawable.dashboard, R.drawable.terminal, R.drawable.settings)[i])!!.mutate()
            icon.setTint(color)
            tab.setCompoundDrawablesWithIntrinsicBounds(null, icon, null, null)
            tab.setTextColor(color)
            tab.isSelected = i == index
        }
        render()
    }

    private fun settingsPage(state: Bundle?): LinearLayout = column().apply {
        pad(20, 0)
        fun toggle(name: String, key: String, initial: Boolean = true) = put(Switch(this@MainActivity).apply {
            text = name
            textSize = 16f
            setTextColor(white)
            isChecked = preferences.getBoolean(key, initial)
            setOnCheckedChangeListener { _, enabled ->
                preferences.edit().putBoolean(key, enabled).apply()
                render()
            }
        }, h = 48)

        fun link(text: String, click: () -> Unit) = put(label(text, 14, mint, bold = true).apply {
            gravity = Gravity.CENTER
            action(panel, border, click)
            pad(8, 14)
        }, top = 8)

        section("CONNECTION")
        discover = toggle("Auto discovery", "discovery")
        retry = toggle("Auto reconnect", "retry")
        lan = link("Allow local network access") { askNetwork() }
        notifications = link("Enable notification controls") {
            if (canAsk(POST_NOTIFICATIONS)) ask(POST_NOTIFICATIONS, 2) else appSettings()
        }
        section("AVAILABLE SIMULATORS")
        search = put(label(size = 14, color = muted))
        available = put(column())
        section("MANUAL CONNECTION")
        val fields = put(row())
        fun input(name: String, key: String, initial: String, weight: Float): EditText {
            val cell = fields.put(column(), 0, weight = weight)
            cell.put(label(name, 13, muted))
            return cell.put(EditText(this@MainActivity).apply {
                background = box(panel, 10, border)
                pad(12, 0)
                setSingleLine()
                setTextColor(white)
                setHintTextColor(muted)
                textSize = 16f
                contentDescription = name
                inputType = InputType.TYPE_CLASS_NUMBER or (if (key == "ip") InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
                keyListener = android.text.method.DigitsKeyListener.getInstance(if (key == "ip") "0123456789." else "0123456789")
                hint = if (key == "ip") "PC IPv4" else "TCP port"
                setText(state?.getString(key) ?: preferences.getString(key, initial))
            }, h = 50, top = 6)
        }
        ip = input("IP address", "ip", "", 2f)
        fields.put(Space(this@MainActivity), 12, 1)
        port = input("Port", "port", "10110", 1f)
        validation = put(label(size = 13, color = amber), top = 5)
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                failure = null
                val endpoint = selected()
                validation.text = if (endpoint == null) getString(R.string.invalid_endpoint) else ""
                endpoint?.let { save(it) }
            }
        }
        ip.addTextChangedListener(watcher)
        port.addTextChangedListener(watcher)
        section("EXTERNAL GPS")
        relay = toggle("NMEA over TCP", "relay", false)
        put(label("On this phone, choose external GPS in your navigator and connect to $RELAY_ADDRESS after Connect. Any local app can read the simulator stream. Mock location is optional.", 13, muted))
        section("LOCATION")
        mock = toggle("Mock location", "mock")
        setup = put(label(size = 14, color = muted))
        extended = toggle("Extended GPS output", "extended")
        put(label("Adds simulator accuracy and fix details. Turn off to compare with the basic GPS profile. Disconnect before switching.", 13, muted))
        link("Android Developer Options") {
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            catch (_: android.content.ActivityNotFoundException) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
        section("DISPLAY UNITS")
        listOf("Altitude" to listOf("ft", "m"), "Speed" to listOf("kt", "km/h"),
            "Vertical speed" to listOf("fpm", "m/s")).forEachIndexed { i, (name, choices) ->
            units[i] = preferences.getInt("unit$i", 0)
            val r = put(row(), h = 50)
            r.put(label(name, 16), 0, weight = 1f)
            r.put(Spinner(this@MainActivity).apply {
                contentDescription = name
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, choices)
                setSelection(units[i])
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                        units[i] = pos
                        preferences.edit().putInt("unit$i", pos).apply()
                    }
                }
            }, 124)
        }
        put(label("XP2NMEA ${BuildConfig.VERSION_NAME}   ·   Simulation only", 12, muted, true).apply { pad(0, 16) })
    }

    private fun selected() = Endpoint.parse(ip.text.toString(), port.text.toString())
    private fun save(endpoint: Endpoint) {
        preferences.edit().putString("ip", endpoint.ip).putString("port", endpoint.port.toString()).apply()
    }

    private fun canAsk(permission: String) = !preferences.getBoolean(permission, false) ||
        shouldShowRequestPermissionRationale(permission)

    private fun ask(permission: String, code: Int) {
        if (request != 0) return
        preferences.edit().putBoolean(permission, true).apply()
        request = code
        requestPermissions(arrayOf(permission), code)
    }

    private fun appSettings() {
        pendingConnect = false
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun askNetwork() {
        if (canAsk(ACCESS_LOCAL_NETWORK)) ask(ACCESS_LOCAL_NETWORK, 1) else appSettings()
    }

    private fun toggleMonitor() {
        when {
            monitor.active -> monitor.stop()
            granted(ACCESS_FINE_LOCATION) -> monitor.start()
            request != 0 -> return
            !canAsk(ACCESS_FINE_LOCATION) -> appSettings()
            else -> {
                preferences.edit().putBoolean(ACCESS_FINE_LOCATION, true).apply()
                request = 3
                requestPermissions(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION), request)
            }
        }
        render()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        request = 0
        if (code == 3) {
            if (resumed) monitor.start() else startMonitor = true
        }
        if (code == 1 && !hasNetworkPermission()) {
            pendingConnect = false
            failure = "Local network denied. Allow Nearby devices in Settings."
        }
        if (resumed) continueConnect()
        render()
    }

    private fun connect() {
        if (running || pendingConnect) return
        if (selected() == null) {
            switchTo(2)
            validation.setText(R.string.invalid_endpoint)
            ip.requestFocus()
            return
        }
        pendingConnect = true
        continueConnect()
    }

    private fun continueConnect() {
        if (!pendingConnect || request != 0 || !resumed || running) return
        if (!hasNetworkPermission()) return askNetwork()
        if (!granted(POST_NOTIFICATIONS) && !preferences.getBoolean(POST_NOTIFICATIONS, false)) {
            return ask(POST_NOTIFICATIONS, 2)
        }
        pendingConnect = false
        save(selected() ?: return)
        failure = null
        try {
            startForegroundService(Intent(this, StreamService::class.java))
            if (page != 1 || diagnostics.selected != 2 || !monitor.active) switchTo(0)
        } catch (_: RuntimeException) {
            failure = "Cannot start service. Reopen XP2NMEA and check permissions."
        }
    }

    private fun render() {
        val activeSession = session
        val state = activeSession?.status ?: Status()
        monitor.checkPermission()
        val network = hasNetworkPermission()
        val visible = page == 2 && resumed
        if (visible && discover.isChecked && network) {
            if (discovery == null) discovery = Discovery()
        } else stopDiscovery()
        val button = if (state.active) "DISCONNECT" else "CONNECT"
        if (lastButton != button) {
            lastButton = button
            command.show(button, ink)
            command.action(if (state.active) coral else mint) {
                if (state.active) stopService(Intent(this, StreamService::class.java)) else connect()
            }
            val icon = getDrawable(if (state.active) R.drawable.stop else R.drawable.connect)!!.mutate()
            icon.setTint(ink)
            command.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            command.setPadding(dp(20), 0, dp(42), 0)
        }
        val authorized = mockAllowed()
        val problem = if (!network && preferences.getBoolean(ACCESS_LOCAL_NETWORK, false))
            "Local network denied. Allow Nearby devices in Settings."
            else failure ?: state.problem ?: when {
                state.active && activeSession?.relayStatus?.state == "Bind failed" -> "External GPS unavailable. Check port $RELAY_PORT on this phone."
                state.active && activeSession?.relayStatus?.state == "Denied" -> "External GPS denied by Android."
                state.active && state.mock == "Unauthorized" -> "Mock GPS off. Select XP2NMEA in Developer Options."
                state.active && state.mock == "Incomplete" -> "Mock GPS paused. Check RMC date and PGRME (plugin 2.1.0+)."
                state.active && !granted(POST_NOTIFICATIONS) -> "Notification controls disabled. Use Disconnect to stop."
                else -> null
            }
        when (page) {
            0 -> dashboard.render(state, SystemClock.elapsedRealtime(), selected()?.toString() ?: "Set the PC address in Settings",
                problem, units, if (!mock.isChecked) "Off" else if (authorized) "Ready" else "Receive only",
                activeSession?.received().orEmpty(), activeSession?.relayStatus.takeIf { state.active })
            1 -> diagnostics.render(state, activeSession, extended.isChecked)
            2 -> {
                listOf(ip, port, retry, mock, relay).forEach { it.isEnabled = !state.active }
                extended.isEnabled = !state.active && mock.isChecked
                lan.visibility = if (network) View.GONE else View.VISIBLE
                lan.show(if (network || !preferences.getBoolean(ACCESS_LOCAL_NETWORK, false)) "Allow local network access"
                    else "Local network denied · Allow Nearby devices", mint)
                notifications.visibility = if (granted(POST_NOTIFICATIONS)) View.GONE else View.VISIBLE
                setup.show(when {
                    !mock.isChecked && relay.isChecked -> "External GPS only. Android location stays unchanged."
                    !mock.isChecked -> "Receive only. Positions stay in XP2NMEA."
                    authorized -> "XP2NMEA is authorized. Simulated positions can reach other apps."
                    else -> "For mock GPS, open Developer Options → Select mock location app → XP2NMEA."
                }, if (!authorized && mock.isChecked) amber else muted)
                showServers(state.active, network)
            }
        }
    }

    private fun showServers(locked: Boolean, network: Boolean) {
        val servers = discovery?.servers().orEmpty()
        search.show(when {
            !discover.isChecked -> "Discovery off. Enter the PC address below."
            !network -> "Allow local network access to find simulators."
            discovery?.failed == true -> "Discovery unavailable. Enter the PC address below."
            locked -> "Disconnect to change the endpoint."
            servers.isEmpty() -> "Listening for beacons. You can also enter the PC address below."
            else -> "Select a simulator, then tap Connect."
        }, muted)
        if (listed == servers && available.isEnabled == !locked) return
        available.isEnabled = !locked
        listed = servers
        available.removeAllViews()
        for (server in servers) {
            available.put(label("●  ${server.simulator}\n   ${server.endpoint}\n   XP2NMEA ${server.version}",
                14, mint, true).apply {
                action(panel, border) {
                    if (!running) {
                        ip.setText(server.endpoint.ip)
                        port.setText(format("%d", server.endpoint.port))
                    }
                }
                pad(14, 12)
                isEnabled = !locked
            }, top = 8)
        }
    }

    private val update = object : Runnable {
        override fun run() {
            if (resumed) {
                render()
                command.postDelayed(this, 500)
            }
        }
    }
    private fun stopDiscovery() {
        discovery?.close()
        discovery = null
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (startMonitor) {
            startMonitor = false
            monitor.start()
        }
        continueConnect()
        update.run()
    }

    override fun onPause() {
        resumed = false
        monitor.stop()
        command.removeCallbacks(update)
        stopDiscovery()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("page", page)
        outState.putInt("nmeaTab", diagnostics.selected)
        outState.putString("ip", ip.text.toString())
        outState.putString("port", port.text.toString())
        outState.putBoolean("pending", pendingConnect)
        outState.putInt("request", request)
    }
}
