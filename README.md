# XP2NMEA

[Читать на русском](README.ru.md)

XP2NMEA streams aircraft position, speed, heading and altitude from X-Plane 12 over your local network. The [plugin](plugin/) sends NMEA 0183 over TCP. The [Android app](android/) publishes the simulated position to apps that accept Android mock locations. Clients that read NMEA directly can connect without the Android app.

**Simulation only.** Other apps on the phone may also receive the simulated position.

## Install the X-Plane plugin (2.2.1)

1. Install [XPPython3 4.8.0](https://xppython3.readthedocs.io/en/latest/usage/installation_plugin.html).
   Python 3.12 is bundled. No FlyWithLua or separate executable is required. When upgrading,
   stop XP2NMEA.exe and remove NMEA.lua from FlyWithLua/Scripts.
2. Copy only [PI_XP2NMEA.py](plugin/PI_XP2NMEA.py) to
   `X-Plane 12/Resources/plugins/PythonPlugins/`. Start X-Plane and load a flight.
3. Open **Plugins → XP2NMEA** for server controls, address and client count.
   The server starts automatically. Connect your phone to the same LAN and enter
   the address and TCP port **10110** only for manual setup. Initially the address is a routing
   estimate. With a VPN, multiple interfaces or a **LAN IP** placeholder, check your network
   settings. Once connected, the menu shows the local address used by the latest non-loopback client.

## Connect XP2NMEA for Android

### External GPS on the same phone

1. Choose the **PC address** in XP2NMEA. Before connecting, enable **Settings → External GPS → NMEA over TCP** (off by default). Turn **Mock location** off for TCP alone; no developer options are needed. Tap **Connect**.
2. In your navigator, choose external GPS over **TCP** at **127.0.0.1:10110**. If it rejects loopback, use the PC address and plugin port directly.
3. Check **NMEA → Android Output** for **Listening**, a positive client count and increasing **Bytes sent**. This confirms outgoing traffic, not how the client interprets it. If binding fails, free the phone port and reconnect.

Up to four local apps can read the stream without authentication. The phone does not expose it on Wi-Fi. All complete checksum-valid sentences, including GSA/GSV and vendor extensions, bypass Android Location. The relay can run alongside mock output, continues in the background and closes on Disconnect or Stop.

### Android system location

**Mock location** requires plugin 2.1.0+ and app 1.0.4+. Without an RMC date or PGRME horizontal accuracy, mock publication pauses (**Incomplete**).

1. Install the APK on Android 14+ (API 34+). To build from source, open [android/](android/) in Android Studio.
2. Turn on Location. In **Developer options → Select mock location app**, choose **XP2NMEA**.
3. In XP2NMEA, allow notifications and, on Android 17+, Nearby devices. In **Settings**, enable **Auto discovery** and select **X-Plane 12** under **Available simulators**. The plugin broadcasts its version and TCP port every 3 seconds over UDP **10111**. If broadcasts are blocked, use **Manual connection** and enter the computer's IPv4 address and TCP port **10110**.
4. Enable **Mock location** and tap **Connect**. Check for **Connected**, **Publishing** and an increasing **NMEA → Published** count. Select system location in your navigation app.
5. Tap **Disconnect** or **Stop** in the notification after flying. Closing the app screen does not stop publishing.

### Check incoming data

**Dashboard** shows RMC date and UTC below the coordinates. Open **NMEA → Decode** for each sentence in its original units, even in **Receive only** mode or without a complete fix. Compare UTC in RMC, GGA, GLL and PTNL,GGK with the X-Plane Zulu clock. The remaining groups show velocity, errors, headings, tracks, altitude, DOP and individual satellite observations across all GSV pages.

**Missing** means no checksum-valid sentence or page arrived for that update. `---` means a blank or absent field, **Invalid** means a field could not be decoded, and zero remains zero. PTNL,GGK is optional when WGS84 height is unavailable. The **NMEA** tab shows raw lines and checksum errors. Decoding does not change mock GPS output.

**Settings → Extended GPS output** adds available MSL, speed and track accuracy plus optional HDOP, quality, geoid separation and climb extras. Disconnect before switching profiles. Other apps may ignore extras.

**NMEA → Android Output → Start monitoring** optionally requests precise location. X-Plane is the latest decoded fix. GPS and Fused are independent Android LocationManager updates, not a readout from the navigator. Compare UTC and age; samples may differ. Missing fields show `---`; fixes expire after 5 s. Not mock may show your real location. Monitoring stops in the background. Phone locations are never relayed.

### Test the Lua format inside X-Plane

With X-Plane closed, temporarily replace the production plugin in `Resources/plugins/PythonPlugins/` with [PI_LegacyNMEA.py](tools/PI_LegacyNMEA.py). Load a flight and use **Manual connection** with the PC's IPv4 address and TCP **10110**. This one-client XPPython3 plugin needs no Lua or relay. Every sentence ends in an XOR checksum and CRLF.

The default `MODE = "android"` sends PGRMV and simulated PGRME accuracy between RMC and GGA for **Mock location**, and puts GSV last for Decode. With Mock location enabled, check that **NMEA → Valid fixes** and **Published** increase.

For comparison, change `MODE` in the test file and restart X-Plane. `"original"` keeps Lua's sentence type order with corrected fields and three GSV pages for ten satellites. `"lua"` reproduces the ten historical lines with only checksums added. Neither comparison mode sends PGRME, so neither publishes mock locations. In `"lua"` mode, space-padded speeds below 10 knots can also prevent Android from decoding a fix. Restore the production plugin after testing.

## Alternative TCP clients

**Pronebo:** Settings → GLONASS / GPS Settings → External GPS and baro sensor →
enter IP and port → Save. Then GLONASS / GPS → ⋮ → Map view → Connect GPS → UDP/TCP GPS.
In 7.4, back up your settings and disable automatic external GPS connection to avoid
freezes when no source is available.

### Checks and troubleshooting

On Windows, start X-Plane, then run this in PowerShell from the X-Plane 12 root directory:

```powershell
Get-Content .\XPPython3Log.txt -Tail 100 -Wait | Select-String 'XP2NMEA'
```

Reconnect and match the client IP to the phone's Wi-Fi address. Ctrl+C stops monitoring.
The plugin logs connection events, not coordinates.

| Event | Next check |
|---|---|
| `Listening` but no `Connected` from the phone | Verify PC address, port, TCP/IP input, VPN, guest Wi-Fi and client isolation. Try another TCP client on the same phone. |
| `Connected` → `First TX` | The OS accepted the first bytes for transmission. Check Terminal in GPS Connector; a write does not prove NMEA parsing. |
| `Disconnected` or `Rejected` | See the reason on that line. With no clients, **Last** shows the last accepted IP since server start. |
| Terminal shows NMEA but other apps receive no location | Check the GPS fix in GPS Connector, then Android mock location settings. |

- **Clients** counts TCP connections, not successful GPS fixes. Check the parking position
  and watch the aircraft move on the map while taxiing.
- **Paused:** the plugin keeps the connection and last position, reports zero speed,
  blank track and X-Plane UTC. If the simulator clock stops, timestamps repeat.
  The Android app ignores duplicate fixes, pauses publication after 2 seconds and
  attempts to reconnect after 5 seconds without a fresh fix (without a valid sentence when relaying).
- **Invalid position:** no new messages are generated until input data is valid again.
- If the menu is missing, check `XPPython3Log.txt` in the X-Plane 12 root directory.
  For a busy port, stop the other server and select **Start server**.
- Slow clients may miss updates. If a write cannot complete within 5 seconds, only that
  client is disconnected. Reconnect it to resume streaming.
- Allow inbound TCP 10110 for X-Plane on trusted private networks only. The server listens
  on all IPv4 interfaces without authentication. Do not expose it publicly.

## Protocol

- TCP 10110 · up to 8 clients · target 10 Hz (frame dependent) · ASCII · XOR checksum · CRLF
- Up to 17 sentences per fix: GLRMC, PGRMV, PGRME, PTNL,GGK, GLGGA, GLGLL, GLVTG, GPHDT, GPHDM, PGRMZ, GLGSA, GLGSV × 1–6.
- RMC, GGA and GLL share one X-Plane UTC timestamp (`sim/time/zulu_time_sec`) in hundredths of a second, e.g. `133045.12`. Invalid simulator time skips the update; the plugin never substitutes the computer clock.
- RMC date (DDMMYY): X-Plane UTC day and month, computer UTC year. Before X-Plane 12.4.1, the plugin converts the simulator's local date to UTC. Invalid dates skip the update.
- **ProNebo time:** starting with XP2NMEA 1.0.4, **Mock location** uses the RMC date and UTC. Compare **NMEA → Last fix UTC** with X-Plane and enable **Use GPS time** in ProNebo. Apps using the system clock still show phone time.
- The plugin models 24 GLONASS satellites (65–88) in three orbital planes. GSV lists all satellites above the horizon with azimuth, elevation and simulated signal. GSA, GGA, GGK and DOP use up to 12 highest satellites at or above 5° elevation. The mask is dropped if fewer than four qualify. No live ephemerides or added coordinate noise.
- HDT/HDM: true and magnetic headings (`true_psi` and `mag_psi`). RMC includes magnetic variation. VTG reports true track (`hpath`) and magnetic track.
- MSL altitude: GGA (m), PGRMZ (ft). The plugin reads `sim/flightmodel2/position/ellipsoid_height` in feet and sends WGS84 height in metres in `PTNL,GGK`. GGA carries WGS84 − MSL. Without valid WGS84 height, only MSL is sent. No external geoid model is needed.
- PGRMV: east, north and up velocities in m/s (`local_vx/vy/vz` projected onto the aircraft’s local vertical). PGRME: simulated horizontal, vertical and total errors are HDOP, VDOP and PDOP × 5 m, not actual measurements.

## Development

- Run plugin tests from the repository root without X-Plane: `python3 -m unittest discover -s plugin -v`.
- Android: [release instructions](android/RELEASING.md) · [test report](android/TEST_REPORT.md) · [design specification](docs/ANDROID_SPEC.en.md)
