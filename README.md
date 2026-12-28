# XP2NMEA

[Читать на русском](README.ru.md)

XP2NMEA streams aircraft position, speed, heading and altitude from X-Plane 12 over your local network. The [plugin](plugin/) sends NMEA 0183 over TCP. The [Android app](android/) publishes the simulated position to apps that accept Android mock locations. Clients that read NMEA directly can connect without the Android app.

**Simulation only.** Other apps on the phone may also receive the simulated position.

## Install the X-Plane plugin (2.0.0)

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

## Connect XP2NMEA for Android (1.0.3)

1. Install the APK on Android 17 (API 37). To build from source, open [android/](android/) in Android Studio.
2. Turn on Location. In **Developer options → Select mock location app**, choose **XP2NMEA**.
3. In XP2NMEA, allow nearby devices and notifications. In **Settings**, enable **Auto discovery** and select **X-Plane 12** under **Available simulators**. The plugin broadcasts its version and TCP port every 3 seconds over UDP **10111**. If broadcasts are blocked, use **Manual connection** and enter the computer's IPv4 address and TCP port **10110**.
4. Enable **Mock location** and tap **Connect**. Check for **Connected**, **Publishing** and an increasing **NMEA → Published** count. Select system location in your navigation app.
5. Tap **Disconnect** or **Stop** in the notification after flying. Closing the app screen does not stop publishing.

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
  attempts to reconnect after 5 seconds without a fresh fix.
- **Invalid position:** no new messages are generated until input data is valid again.
- If the menu is missing, check `XPPython3Log.txt` in the X-Plane 12 root directory.
  For a busy port, stop the other server and select **Start server**.
- Slow clients may miss updates. If a write cannot complete within 5 seconds, only that
  client is disconnected. Reconnect it to resume streaming.
- Allow inbound TCP 10110 for X-Plane on trusted private networks only. The server listens
  on all IPv4 interfaces without authentication. Do not expose it publicly.

## Protocol

- TCP 10110 · up to 8 clients · target 10 Hz (frame dependent) · ASCII · XOR checksum · CRLF
- 12 sentences per fix: GLRMC, GLGGA, GLGLL, GLVTG, GPHDT, GPHDM, PGRMZ, PGRMV, GLGSA, GLGSV × 3.
- For the ProNebo test, RMC, GGA and GLL share a whole-second X-Plane UTC timestamp (`sim/time/zulu_time_sec`), e.g. `133045`. Invalid simulator time skips the update; the plugin never substitutes the computer clock.
- The Android client drops duplicate timestamps, accepting one fix per second at 1× speed. To restore hundredths, set `UTC_HUNDREDTHS = True` in the [plugin](plugin/PI_XP2NMEA.py) and reload it. Mock locations use the phone clock, not NMEA UTC.
- The RMC date field is empty because X-Plane does not expose a simulation year for the full DDMMYY date.
- Simulated GLONASS: 10 satellites (IDs 65–74), 3D fix, PDOP/HDOP/VDOP 1.5/0.9/1.2.
- HDT/HDM: true and magnetic headings (`true_psi` and `magpsi`). RMC includes magnetic variation. VTG reports true track (`hpath`) and magnetic track.
- MSL altitude: GGA (m), PGRMZ (ft). PGRMV: east, north and up velocities in m/s (vertical speed converted from `vh_ind_fpm`).

## Development

- Run plugin tests from the repository root without X-Plane: `python3 -m unittest discover -s plugin -v`.
- Android: [release instructions](android/RELEASING.md) · [test report](android/TEST_REPORT.md) · [design specification](docs/ANDROID_SPEC.en.md)
