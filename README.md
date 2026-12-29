# XP2NMEA

[Читать на русском](README.ru.md)

XP2NMEA streams aircraft data from X-Plane 12 over your local network. **The Android app replaces GPS Connector for receiving NMEA over TCP and publishing mock locations.** No separate GPS bridge is required.

| Destination | Input | Address in the navigation app |
|---|---|---|
| NMEA app on the same Android device | Local TCP relay | `127.0.0.1:10110` |
| Google Maps or another system location client | Android mock location | No address required |
| Standalone TCP client on another device | Direct connection to X-Plane | Computer's LAN IPv4 address, port `10110` |

**Simulation only.** Other apps may treat the aircraft position as your actual location.

## Install the X-Plane plugin (2.2.1)

1. Install [XPPython3 4.8.0](https://xppython3.readthedocs.io/en/latest/usage/installation_plugin.html).
   Python 3.12 is bundled. No separate executable is required.
2. Copy only [PI_XP2NMEA.py](plugin/PI_XP2NMEA.py) to
   `X-Plane 12/Resources/plugins/PythonPlugins/`. Start X-Plane and load a flight.
3. Open **Plugins → XP2NMEA** for server controls, address and client count.
   The server starts automatically. Connect your phone to the same LAN and enter
   the address and TCP port **10110** only for manual setup. Initially the address is a routing
   estimate. With a VPN, multiple interfaces or a **LAN IP** placeholder, check your network
   settings. Once connected, the menu shows the local address used by the latest non-loopback client.

## Connect XP2NMEA on Android

1. Install the APK on Android 14 or later. Join the same network as the X-Plane computer.
2. Allow notifications for the **Stop** control. On Android 17+, allow Nearby devices for local network access.
3. In **Settings → Available simulators**, select **X-Plane 12**. If discovery fails, enter the **computer's IPv4 address** and port **10110** under **Manual connection**. Do not enter the phone's loopback address here.
4. Tap **Connect**. Check **Connected** and the aircraft position on **Dashboard**.

**NMEA over TCP** and **Mock location** are both on by default and can run together. Disconnect before changing either setting. Saved settings take precedence. Streaming continues in the background. After the flight, tap **Disconnect** or **Stop** in the notification.

### External GPS on the same Android device

1. Check **Settings → External GPS → NMEA over TCP**. For TCP alone, turn off **Mock location**. No developer options are required.
2. With XP2NMEA connected, open your navigation app. Choose an external NMEA 0183 receiver in **TCP client** mode. Enter host **127.0.0.1** and port **10110**.
3. In **NMEA → Android Output**, check for **Listening**, at least one client and increasing **Bytes sent**. This confirms outgoing traffic, not how the client interprets it. If binding fails, free the phone port and reconnect.

Up to four local apps can read the stream without authentication. The phone does not expose it on Wi-Fi. All complete checksum-valid sentences, including GSA/GSV and vendor extensions, bypass Android Location.

### Google Maps and Android system location

1. Enable Android Location. In **Developer options → Select mock location app**, choose **XP2NMEA**.
2. Enable **Mock location** in XP2NMEA and connect. Check **Publishing** and a rising **NMEA → Overview → Published** count.
3. In Google Maps, tap **Your location** and compare the blue dot with the aircraft position. Disconnect after testing and wait for real location to return.

Mock locations do not replace the phone's satellite status or system NMEA stream. Apps may reject mock fixes. **Incomplete** means the RMC date or PGRME accuracy is missing; use plugin 2.1.0 or later. The TCP relay works independently of mock authorization.

## Direct connection from other apps

Any NMEA 0183 TCP client on the same LAN can connect to the plugin without the Android app. Choose **TCP client**, enter the **X-Plane computer's LAN IPv4 address** and port **10110**, then connect. Check **Plugins → XP2NMEA → Clients** in X-Plane, not the phone's relay counter. Update the client if the computer's IP changes. UDP **10111** is for discovery only.

## Diagnostics

### Check incoming data

**Dashboard** shows RMC date and UTC below the coordinates. Open **NMEA → Decode** for each sentence in its original units, even in **Receive only** mode or without a complete fix. Compare UTC in RMC, GGA, GLL and PTNL,GGK with the X-Plane Zulu clock. The remaining groups show velocity, errors, headings, tracks, altitude, DOP and individual satellite observations across all GSV pages.

**Missing** means no checksum-valid sentence or page arrived for that update. `---` means a blank or absent field, **Invalid** means a field could not be decoded, and zero remains zero. PTNL,GGK is optional when WGS84 height is unavailable. The **NMEA** tab shows raw lines and checksum errors. Decoding does not change mock GPS output.

**Settings → Extended GPS output** adds available MSL, speed and track accuracy plus optional HDOP, quality, geoid separation and climb extras. Disconnect before switching profiles. Other apps may ignore extras.

**NMEA → Android Output → Start monitoring** optionally requests precise location. X-Plane is the latest decoded fix. GPS and Fused are independent Android LocationManager updates, not a readout from the navigator. Compare UTC and age; samples may differ. Missing fields show `---`; fixes expire after 5 s. Not mock may show your real location. Monitoring stops in the background. Phone locations are never relayed.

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
| `Connected` → `First TX` | Check **NMEA → Decode** or the receiving client. A successful write does not prove parsing. |
| `Disconnected` or `Rejected` | See the reason on that line. With no clients, **Last** shows the last accepted IP since server start. |
| Incoming data but no system position | Check **Mock location**, developer authorization and the **Published** count. |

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
- Mock locations use the RMC date and UTC. Apps using the system clock still show phone time.
- The plugin models 24 GLONASS satellites (65–88) in three orbital planes. GSV lists all satellites above the horizon with azimuth, elevation and simulated signal. GSA, GGA, GGK and DOP use up to 12 highest satellites at or above 5° elevation. The mask is dropped if fewer than four qualify. No live ephemerides or added coordinate noise.
- HDT/HDM: true and magnetic headings (`true_psi` and `mag_psi`). RMC includes magnetic variation. VTG reports true track (`hpath`) and magnetic track.
- MSL altitude: GGA (m), PGRMZ (ft). The plugin reads `sim/flightmodel2/position/ellipsoid_height` in feet and sends WGS84 height in metres in `PTNL,GGK`. GGA carries WGS84 − MSL. Without valid WGS84 height, only MSL is sent. No external geoid model is needed.
- PGRMV: east, north and up velocities in m/s (`local_vx/vy/vz` projected onto the aircraft’s local vertical). PGRME: simulated horizontal, vertical and total errors are HDOP, VDOP and PDOP × 5 m, not actual measurements.

## Development

- Run plugin tests from the repository root without X-Plane: `python3 -m unittest discover -s plugin -v`.
- Android: [release instructions](android/RELEASING.md) · [test report](android/TEST_REPORT.md) · [design specification](docs/ANDROID_SPEC.en.md)
