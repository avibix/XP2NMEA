# XP2NMEA Android releases

The Android app has its own version numbers. The 1.0.2 APK uses version code 3 and package `com.nmea`. Increase both the version number and version code in `app/build.gradle.kts` for the next update. Update the version and filename in `SETUP.ru.md` before packaging.

## Signing identity

Preserve the release keystore at `%LOCALAPPDATA%\XP2NMEA\Signing\XP2NMEA.p12`. Its alias is `xp2nmea`. The adjacent `password.dpapi` file is encrypted for the Windows user who created it. Copying these two files alone to another computer does not guarantee recovery.

Keep an encrypted offline backup of the keystore and save its password separately in a password manager before distributing the APK. To transfer the password on the original Windows account, use a trusted private session with clipboard history and sync disabled. The following PowerShell commands copy it to the clipboard without displaying it in the console.

```powershell
$secret = Get-Content -LiteralPath "$env:LOCALAPPDATA\XP2NMEA\Signing\password.dpapi" | ConvertTo-SecureString
Set-Clipboard -Value ([Net.NetworkCredential]::new('', $secret).Password)
```

Paste the password into the password manager, then run `Set-Clipboard -Value ' '`. Never include the keystore, encrypted password or plaintext password in Git or a release.

The release certificate SHA-256 fingerprint is `c88723a1a8179497ac459b4cda681146aec4809f35dcef29b208b9e4e1525e17`. Keep using this identity for Android updates. The initial key already exists. The signing script's `-CreateKey` option is for first-time initialization only.

## Build and sign

Run in PowerShell from the Android project directory under the same Windows account. The defaults use SDK Build Tools 36.0.0 in the standard Windows Android SDK location.

```powershell
.\gradlew.bat testDebugUnitTest assembleRelease lintRelease
if ($LASTEXITCODE -eq 0) { .\Sign-Release.ps1 }
```

Check the certificate fingerprint in the output against the value above. The script writes the APK, SHA-256 checksum and Russian guide to `dist\android-<version>\`. Store the matching R8 mapping from `app\build\outputs\mapping\release\mapping.txt` privately with the build records. The script does not upload files, create tags or modify Git history.

Verify mock selection, GPS publication and Stop with the signed APK. See `TEST_REPORT.md` for outstanding device checks.
