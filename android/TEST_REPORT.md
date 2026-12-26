# XP2NMEA Android 1.0.3 test report

Tested 26 December 2026 on Windows 11 with the Android Studio JBR 25, Gradle 9.6.0 and SDK 37. The app uses package `com.nmea`, version code 4, minimum and target API 37. Device checks used the Medium Phone x86_64 emulator running Android 17 (API 37).

## Build and verification

Run the following from the project directory in PowerShell.

```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
.\gradlew.bat assembleRelease lintRelease assembleDebugAndroidTest
```

| Check | Result |
| --- | --- |
| Signed debug APK | `app/build/outputs/apk/debug/app-debug.apk`, 2,620,447 bytes. Installed for instrumentation. |
| Signed release APK | `dist/android-1.0.3/XP2NMEA-1.0.3.apk`, 154,133 bytes (0.147 MiB). Signature verified with apksigner. Installed and launched. |
| Unsigned release APK | `app/build/outputs/apk/release/app-release-unsigned.apk`, 143,792 bytes. Below 5 MiB. Test code is in separate source sets. |
| Release lint | 0 errors, 9 warnings for unused resources and older test libraries. |
| JVM | 17 passed, 0 skipped. |
| Instrumentation | 9 passed on the emulator, including changing, zero and absent satellite counts, offline altitude conversion, supplied geoid offsets, missing altitude, mock picker permission and signed decimal coordinates. |

The JVM suite exercises split and merged reads, oversize recovery, checksum errors, matching UTC, invalid fields, S/W coordinates, optional data, duplicate fixes, climb rate, endpoint validation and discovery expiry. A loopback TCP replay server tests blocked reads, loss, silence, garbage, retries, reconnection, receive-only behavior and publication counters with a controllable monotonic clock. Separate tests cover Stop during connection and backoff, disabled retries and LAN denial.

The instrumentation suite verifies Android Location fields, valid and malformed JSON and local UDP reception on port 10111 with duplicate and distinct endpoints. For the UDP test grant Nearby devices access before running the test APK. The test skips if the device has no private IPv4 address or permission. To reproduce on a dedicated test emulator with one ADB target, install the debug APK, allow Nearby devices in Settings, then run the following.

```powershell
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w com.nmea.test/androidx.test.runner.AndroidJUnitRunner
```

## Version 1.0.3 recording checks

The signed update installed over 1.0.2 and retained mock authorization. Both releases received a northbound TCP replay at 125 kt with 10 satellites in each GGA sentence. A separate foreground test app subscribed to GPS and fused location through Android LocationManager while XP2NMEA ran in the background. It saved mock callbacks to a private CSV file. Recording windows differed in length. Every saved point advanced in position, wall time and elapsed time within its provider.

| Version and provider | Saved points | Duration | Distance | Satellite count in location extras |
| --- | ---: | ---: | ---: | --- |
| 1.0.2 GPS | 153 | 16.69 s | 1.074 km | Missing |
| 1.0.2 fused | 153 | 16.69 s | 1.074 km | Missing |
| 1.0.3 GPS | 324 | 35.42 s | 2.278 km | 10 on every point |
| 1.0.3 fused | 323 | 35.32 s | 2.271 km | Missing |

The 1.0.3 NMEA screen showed 362 successful publications, zero checksum errors and a 127 ms maximum publication gap before Stop. The independent recorder ran for part of that session. The GPS satellite count comes from the current GGA sentence. XP2NMEA preserves Android’s mock flag and does not change hardware GNSS status.

The user confirmed that 1.0.2 restored altitude in Pronebo, but starting a recording produced no saved points. The separate recorder confirms Android delivery. Whether Pronebo uses the satellite count or accepts these fixes for its own recorder remains unverified.

## Version 1.0.2 altitude checks

The release APK updated the signed 1.0.1 installation in place and retained mock authorization. A TCP replay at 47.489177° N, 39.923030° E supplied 1,524.0 m MSL and a blank GGA geoid separation. Android's GPS and fused providers both reported 1,524.0 m MSL and 1,535.924 m WGS84. The NMEA screen showed both values to one decimal place. All 198 fixes were published with zero checksum errors and a maximum gap of 169 ms. Disconnect removed the mock provider and stopped the service.

Android instrumentation converted the calculated WGS84 altitude back to MSL at three locations, including zero and negative MSL heights. All matched the input within 0.001 m. Separate cases verified that explicit GGA separation takes priority, including zero, and missing MSL produces neither altitude. Pronebo was unavailable for a direct check.

## Version 1.0.1 interactive checks

The optimized, release-signed APK was installed on the Android 17 emulator. Selecting XP2NMEA in Developer Options authorized the app. A moving TCP replay on a separate local port produced 270 valid fixes, 270 successful GPS publications, zero checksum errors and a **125 ms maximum publication gap** over about 30 seconds. Disconnect removed the mock provider and stopped the foreground service.

The following checks used debug builds.

The Android 17 Developer Options picker showed only “Nothing” with version 1.0 installed. After an in-place update to 1.0.1, the reopened picker listed XP2NMEA (`com.nmea`). Selecting it in the picker authorized mock publication.

The dashboard and Android GPS both reported latitude −47.489177° and longitude −39.923030° from a TCP replay of southern and western NMEA coordinates. All 190 valid fixes were published with zero checksum errors and a maximum publication gap of 134 ms.

## Earlier version 1.0 interactive checks

A Windows loopback TCP server sent moving, checksum-valid GP sentences at roughly 9 Hz through the emulator host alias. No discovery beacon was required for manual TCP. Mock authorization was changed with ADB on the disposable emulator.

| Scenario | Observation |
| --- | --- |
| Moving replay before the final log fix | One TCP client, first fix within 1 s of the connection log, 580 valid fixes and 580 successful publications over about 64 s. Zero checksum errors. **Maximum publication gap 130 ms.** |
| Final debug build | Repeated connection failures collapsed into one counted event while the original connection event remained visible. Rebuilt and reran both automated suites. |
| Screen off | Approximately 34 s within that run. Android still showed an advancing mock position before wake. The dashboard returned live with no reconnect. |
| Android GPS | ADB reported the mock flag, 5 m accuracy, changing MSL altitude, 64.30556 m/s for 125 kt and bearing 87° while HDT was 92°. No ellipsoid altitude for blank geoid separation. |
| Receive only and reauthorization | An earlier run started without authorization, then published without reconnecting after authorization. 606 received, 462 published, longest gap 128 ms. Home, rotate and reopen preserved a single client. |
| Task dismissal | Swiping the app out of Recents during retry kept the foreground service and notification active. Tapping the notification reattached to the same service with an unchanged start ID. |
| Stop | Both in-app Disconnect and notification Stop during streaming removed the mock provider and service. During retry the service and notification were absent at the 720 ms check after notification Stop. |

## Physical acceptance still required

No physical Pixel 9 Pro or live X-Plane instance was connected. The emulator results do not establish the 30-minute unplugged lock-screen requirement or a needed Pixel battery setting. Repeat on hardware with the same LAN, check the longest gap against 2 s and verify recovery after separate 30 s Wi-Fi and server outages. Also check task dismissal, real GPS reacquisition and LAN broadcast delivery within 6 s from a beacon-capable plugin. Local UDP tests used unicast.

| Navigator | 15-minute test with Android system location |
| --- | --- |
| Pronebo | Not run |
| Aircom | Not run |
