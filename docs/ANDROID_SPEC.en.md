# XP2NMEA Android — v1 implementation spec

[Russian version](./ANDROID_SPEC.ru.md)

Replace GPS Connector for X-Plane 12. Stream simulated aircraft positions to Android apps that accept mock locations. **Start once; keep publishing while minimized or locked; reconnect automatically.** No internet, cloud, root or terminal app required. Manual TCP works with the existing [plugin](../plugin/PI_XP2NMEA.py); discovery is available since plugin 2.0.0. Simulation only.

## 1. Stack

Develop on Windows 11 with Android Studio, bundled JDK, SDK 37, Kotlin, Gradle Wrapper and ADB. Target Android 17 (API 37); test on Pixel 9 Pro. Older versions optional.

Standalone project in `android/`. One Activity using platform Views, one foreground service, NMEA parser and LocationManager wrapper. Use java.net.Socket and SharedPreferences. No Compose, WebView, maps, database, analytics or third-party networking. Keep logs in memory. Aim for a release APK ≤5 MiB; measure it and exclude test fixtures.

## 2. Dashboard, NMEA and Settings

One Activity, three lightweight views. Use this dashboard as the visual reference: dark background, monospace labels, prominent values and a large Connect/Disconnect button. Use native controls, not literal box characters. Values below are illustrative.

```text
┌─────────────────────────────────┐
│  ✈  XP2NMEA               ⚙     │
│                                 │
│  ● CONNECTED                    │
│  192.168.0.10:10110             │
│                                 │
│  ┌───────────────────────────┐  │
│  │       GPS FIX  3D         │  │
│  │                           │  │
│  │      47°29.3506' N        │  │
│  │      39°55.3818' E        │  │
│  └───────────────────────────┘  │
│                                 │
│  GROUND SPEED       ALTITUDE    │
│     125 kt          5 000 ft    │
│                                 │
│  TRACK              HEADING     │
│     087°              092°      │
│                                 │
│  VERTICAL SPEED     SATELLITES  │
│    +650 ft/min          10      │
│                                 │
│  ─────────────────────────────  │
│  Mock Location            [ON]  │
│  Update rate           9.8 Hz   │
│  Last update            42 ms   │
│  Connected          00:14:32    │
│                                 │
│  ┌───────────────────────────┐  │
│  │        DISCONNECT         │  │
│  └───────────────────────────┘  │
│                                 │
│    Dashboard   NMEA   Settings  │
└─────────────────────────────────┘
```

- **Dashboard:** show GGA satellite count and MSL altitude in feet, RMC speed and track, HDT true heading and GSA fix dimension. Display vertical speed from PGRMV field 3 (m/s). Show `---` for unavailable values. Never infer 3D from a TCP connection. Show elapsed connection time and age of the latest valid fix.
- **NMEA:** recent sentences, UTC, checksum errors, publication counters and event log. **Settings** (also ⚙): endpoint and Android mock location setup. Switching views must not interrupt streaming.
- Default: blank IP, port 10110. Validate PC IPv4 and port 1–65535. Save valid settings; lock fields during a session.
- Start once. Stop works during retries. Reopening attaches to the running session, never starts another.
- Show TCP, fix freshness and mock publication separately. Without mock authorization, allow receive-only diagnostics. Link to Developer Options and explain how to select XP2NMEA.
- Show last fix time, successful publication count and longest gap between publications this session. Keep 30 timestamped events with actionable errors; collapse repeats. Refresh visible UI at most twice per second.

- **Dashboard:** show the RMC date and UTC near the coordinates. **NMEA → Decode:** decode each plugin sentence independently in its transmitted units, including all GSV pages. Distinguish missing sentences, blank fields and zero. Show checksum-valid input even without a paired fix. Never use display fields as a fallback for GPS output.

### 2.1. Settings and LAN discovery

```text
┌─────────────────────────────────┐
│  ⚙ SETTINGS                     │
│                                 │
│  CONNECTION                     │
│  Auto discovery           [ON]  │
│  Auto reconnect           [ON]  │
│                                 │
│  AVAILABLE SIMULATORS           │
│  ┌───────────────────────────┐  │
│  │ ● X-Plane 12              │  │
│  │   192.168.0.10:10110      │  │
│  │   XP2NMEA 2.1.0           │  │
│  └───────────────────────────┘  │
│                                 │
│  MANUAL CONNECTION              │
│  IP address                     │
│  [ 192.168.0.10              ]  │
│  Port                           │
│  [ 10110                     ]  │
│                                 │
│  LOCATION                       │
│  Mock Location            [ON]  │
│  [ Android Developer Options ]  │
│                                 │
│  UNITS                          │
│  Altitude           [ ft  ▼ ]   │
│  Speed              [ kt  ▼ ]   │
│  Vertical speed     [ fpm ▼ ]   │
│                                 │
│  Dashboard   NMEA   Settings    │
└─────────────────────────────────┘
```

- Persist both switches (default ON), selected endpoint and display units (ft/m, kt/km/h, fpm/m/s). Unit choices never change Android API units. Mock Location OFF disables only mock publication; ON requires system authorization.
- While the TCP server is running, the updated plugin broadcasts the following UTF-8 JSON on the LAN every 3 s, even with no clients. Use nonblocking UDP, destination port **10111**. Advertise the actual plugin version and TCP port. Discovery errors must not stop TCP.

```json
{"service":"XP2NMEA","version":"2.1.0","port":10110,"simulator":"X-Plane 12"}
```

- Listen only while Settings is visible, discovery is on and LAN access is granted. No subnet scanning. Use the datagram source IPv4 and advertised TCP port. Ignore malformed packets, other services and invalid ports. Deduplicate by IP:port; expire after 10 s without a beacon.
- Tapping a simulator fills the fields; Connect confirms. Never switch an active session automatically. Manual entry always works without discovery. If no server appears, show manual entry immediately. After an IP change, select the new entry.
- Auto reconnect retries the selected endpoint only. If disabled, end the session on connection failure or loss. All retry requirements below assume it is enabled.

## 3. Background operation

- Start a foreground service from the visible Activity. Immediately post an ongoing notification showing endpoint, actual state (including receive-only), and Stop. Tapping opens the same screen.
- Service owns socket, parser, state and test provider. One worker thread handles network I/O. Never stop on Activity pause, stop, destruction, rotation, task dismissal or screen lock.
- Service type: `connectedDevice` for the networked PC. Declare `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, and `CHANGE_NETWORK_STATE` (service prerequisite; do not switch networks). Request `ACCESS_LOCAL_NETWORK` before connecting on target 37 and `POST_NOTIFICATIONS` for notification controls. Handle denials separately without crash or prompt loops.
- No boot autostart or restart after explicit Stop. Do not keep the display on or hold permanent power locks by default. A foreground service alone does not guarantee network access in deep Doze. If lock-screen tests fail, diagnose via ADB, check battery restrictions and use only necessary session-scoped measures. Release on stop. Document any required Pixel battery setting and retest unplugged. Force-stop, power-off and network loss are distinct from minimizing.

## 4. TCP and recovery

- States: stopped → connecting → awaiting fix → streaming; retry on failure. Report permission errors separately. One client socket, one connection attempt at a time.
- Connect timeout: 5 s. On EOF, I/O failure or 5 s without a valid fix, close, discard partial data and retry after 1, 2, 4, 8, then 10 s repeatedly. Reset backoff only on a valid fix.
- After 2 s without a fresh fix, show stale status and remove the app's mock provider. Never republish stale coordinates with a new timestamp. Use monotonic deadlines even during silence, garbage input or incomplete lines.
- Stop from UI or notification cancels retries, closes the socket even during reads, removes the app's test provider and notification, and stops the service. Cleanup must be idempotent. Never forward old-session data.

## 5. NMEA → Android

- ASCII, CRLF, up to 10 fixes/s. Handle fragmented and coalesced TCP reads. Limit each line to 256 bytes; on overflow discard through LF. Validate XOR between `$` and `*` against two hex digits. Count and skip corrupt lines.
- Pair RMC (status A) and GGA (quality > 0) by identical UTC in either order. Accept GP/GN/GL. Publish once per fix. Never mix timestamps. Explicit fix loss stops mocking immediately. Use HDT and GSA for display only; never require them for publication. Ignore unsupported sentences.
- Convert degrees/minutes to signed decimal degrees (S/W negative). Reject nonfinite or out-of-range values and invalid minutes. Speed: knots × 1852/3600 → m/s. Use RMC track, not heading. Omit blank bearing at rest, never substitute north. Accept fresh zero-speed fixes while paused.
- The production plugin 2.1.0 does not send PXPNV or PXPND. Android decodes RMC coordinates and converts knots to m/s for Location. Never estimate motion from consecutive fixes. Settings → Extended GPS output controls optional accuracy and extras.
- NMEA → Android Output: show local TCP status, clients and bytes sent. With optional foreground precise location, compare the last simulator fix with independent LocationManager GPS and Fused updates. Expire readings after 5 s and stop monitoring on pause. Never forward phone positions.
- NMEA over TCP (off by default): listen only on 127.0.0.1:10110, up to 4 nonblocking clients. Relay checksum-valid sentences with CRLF independently of mock authorization. While listening, count the 5 s reconnect timeout from the last valid sentence, without extending mock fix freshness. Test Pronebo's external TCP input separately from the system mode.
- Plugin 2.1.0 sends RMC → PGRMV → PGRME → optional PTNL,GGK → GGA. The untimed Garmin fields belong only to the open RMC, never to a later fix. Use PGRMV field 3 for climb and PGRME fields 1/3 for horizontal/vertical errors in metres. Without an RMC date or horizontal accuracy, show data but do not mock.
- Use GGA for MSL in metres and the EHT field of PTNL,GGK for WGS84 height, matching UTC, date (MMDDYY) and position against RMC. Never derive altitude on the phone. Omit unavailable fields.
- User selects XP2NMEA under Android Developer Options → Select mock location app. Use LocationManager GPS test provider. Preserve mock flag. Check authorization at start and handle revocation.
- For each fresh fix publish a GPS Location with coordinates, horizontal accuracy from PGRME, speed, available altitude and track. Count only successful setTestProviderLocation calls.
- Set Location.time from the RMC date (DDMMYY) and fractional UTC time. Reject invalid dates and include the date in duplicate detection. Use device monotonic time only for elapsedRealtimeNanos, timeouts and arrival rate.
- Test Pronebo and Aircom using system location, not their external GPS inputs. Other apps may also receive simulated positions. Apps rejecting mocks or using another source are not guaranteed to work.

## 6. Acceptance tests

Use a moving aircraft, same LAN, XP2NMEA selected instead of GPS Connector. Example endpoint: `192.168.0.10:10110` (never hardcode).

| Scenario | Pass condition |
|---|---|
| Start with server available | Fresh coordinates and rising publication count within 5 s; one new plugin client. |
| Navigator foreground, 15 min | Marker follows aircraft position, speed and track. Record Pronebo and Aircom results separately. |
| Screen locked, unplugged, 30 min | Stable source/network: no TCP disconnect, maximum publication gap ≤2 s. Live on unlock without restart. |
| Rotate, reopen, dismiss task | No duplicate client; service and notification remain active. |
| Disable Wi-Fi for 30 s; separately stop server | No stale fixes; automatic fresh fix within 20 s of restoring network and server. |
| TCP open but stream stalls | Stale at 2 s; recovery starts at 5 s. |
| Mock not authorized / LAN denied | Receive-only with instructions / distinct network permission error. |
| Stop via notification, including during retry | Within 2 s socket closed, provider removed, notification gone, no retries. Verify normal location source returns; real satellite fix may take longer. |

Automate split/merged lines, bad XOR, oversized input, S/W, zero speed, missing fields, mismatched UTC, stalls, retries and stop during backoff. Use a local TCP replay server for integration tests and live X-Plane for acceptance.

Discovery tests: verify listing within 6 s on a broadcast-capable LAN, multiple servers, deduplication, expiry, changed IP, malformed beacons, manual TCP with UDP blocked and no retries when disabled.

## 7. Deliverables

Updated plugin with UDP discovery, Android source, Gradle Wrapper, installable debug APK, short Russian setup guide, test report with Android/app versions and maximum publication gap. From PowerShell in `android/`: `.\gradlew.bat testDebugUnitTest assembleDebug`. Keep secrets and signing keys out of Git.

**Out of scope:** maps, GPX, Bluetooth, NMEA over UDP, widgets, store publishing. Prioritize continuity and reliable Stop.

[Service types](https://developer.android.com/develop/background-work/services/fgs/service-types) · [Android 17 LAN](https://developer.android.com/about/versions/17/behavior-changes-17) · [LocationManager](https://developer.android.com/reference/android/location/LocationManager) · [Location](https://developer.android.com/reference/android/location/Location) · [Doze](https://developer.android.com/training/monitoring-device-state/doze-standby)
