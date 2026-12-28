# AWAC for Android

The Android app connects to the AWAC web dashboard hosted on the PC. The dashboard uses the same installed Windows bridge as the AWAC desktop app for telemetry, operating modes, AI availability, training leases, and coding 27B and roleplay Gemma 4 12B residency.

## Connect a phone

1. Connect the phone to Tailscale with the same account as the PC.
2. Install the debug APK and open AWAC.
3. Enter the access key from `%LOCALAPPDATA%\AWAC\Mobile\access-key.txt` on the PC. Android stores the key encrypted with Keystore.

The app connects to `https://pc.example.invalid:9443`. In **Options**, enable **Start background alerts** to receive changes to the controller mode, AI availability, and coding 27B and roleplay Gemma 4 12B residency while the app is in the background. The persistent Android notification keeps the connection visible and includes a stop action. Alerts depend on Tailscale and an active background connection.

## Update the dashboard

Edit `host/dashboard.html` on the PC. From an administrator PowerShell session, copy it to `C:\Program Files\HomeLab\AWAC\Mobile\dashboard.html`. The server reads the installed file on each request. On connect or reconnect, the APK checks the file's SHA-256 hash and reuses its verified local copy when the hash matches. A changed copy replaces the old one only after verification. The native failure screen can reopen the cached dashboard when the PC is unreachable. Live controls still require the PC.

## PC host

The **\HomeLab\Applications\AWAC\StartMobileHost** scheduled task starts the Rust host with highest privileges at Windows sign-in. Task Scheduler retries after a failure and checks every minute for an absent instance. The executable uses the Windows GUI subsystem without opening a window. It invokes the protected AWAC desktop bridge only when needed, without a console.

Build with `cargo build --locked --release --manifest-path host/Cargo.toml`. To upgrade the existing host, run `host/Install-AwacMobileHost.ps1` from an administrator PowerShell session under the AWAC Windows account. The installer preserves the existing access key and installs the executable, dashboard, and reviewed desktop bridge into `C:\Program Files\HomeLab\AWAC\Mobile`. The loopback and Tailscale Serve ports remain 28895 and 9443.

## Build the APK

Use JDK 17 or later and Android SDK Platform 35 with Build Tools 35.0.0.

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It runs on Android 8.0 or later.


## Public distribution

Replace pc.example.invalid in both the Android client and the host configuration with your HTTPS endpoint before use. The distributed build uses a placeholder endpoint.

## Develop without replacing the installed host

The [Android client](app/src/main) connects to the [dashboard](host/dashboard.html) served by the [Rust host](host/src/main.rs). With SDK 35 and a Rust toolchain supporting edition 2024, run these checks from the repository root.

~~~powershell
.\gradlew.bat :app:assembleDebug
cargo check --locked --manifest-path host/Cargo.toml
~~~

The host shares observations between pollers for three seconds. Command state is added to each response separately.

## Host configuration

Set DASHBOARD_HOST in the build environment or in the ignored local.properties at the project root. Use just the DNS name, without a scheme, path or port. This controls both HTTPS requests and WebView navigation. The default pc.example.invalid is a placeholder.
