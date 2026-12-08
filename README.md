# AWAC for Android

The Android app connects to the AWAC web dashboard hosted on the PC. The dashboard uses the same installed Windows bridge as the AWAC desktop app for telemetry, operating modes, AI availability, training leases, and 27B residency.

## Connect a phone

1. Connect the phone to Tailscale with the same account as the PC.
2. Install the debug APK and open AWAC.
3. Enter the access key from `%LOCALAPPDATA%\AWAC\Mobile\access-key.txt` on the PC. Android stores the key encrypted with Keystore.

The app connects to `https://pc.example.invalid:9443`. In **Options**, enable **Start background alerts** to receive changes to the controller mode, AI availability, and 27B residency while the app is in the background. The persistent Android notification keeps the connection visible and includes a stop action. Alerts depend on Tailscale and an active background connection.

## Update the dashboard

Edit `host/dashboard.html` on the PC. The server reads the current file on each request. On connect or reconnect, the APK checks the file's SHA-256 hash and reuses its verified local copy when the hash matches. A changed copy replaces the old one only after verification. The native failure screen can reopen the cached dashboard when the PC is unreachable. Live controls still require the PC.

## PC host

The scheduled task **AWAC-Mobile-Web** runs `host/awac_web.py` with the installed AWAC Python environment when the Windows user signs in. The host listens on loopback port 28895 and expects Tailscale Serve on 9443. It creates an access key on first run and uses the installed AWAC desktop bridge.

## Build the APK

Use JDK 17 or later and Android SDK Platform 35 with Build Tools 35.0.0.

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It runs on Android 8.0 or later.
