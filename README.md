# AWAC for Android

AWAC for Android displays the model catalog and the models currently resident on an AWAC gateway. A resident model shows its device, context length and VRAM use when the gateway supplies those fields.

Open **Connection** and enter the gateway’s HTTPS origin and bearer token, if required. The phone must be able to resolve and reach the origin. If your gateway uses a private CA, install that CA through Android’s credential settings first. Use **Refresh** to check the model state again. The app stores the token on the device encrypted with Android Keystore.

The app reads AWAC’s existing `GET /api/ps` and `GET /v1/models` routes.

## Build

Use JDK 17 or later with Android SDK Platform 35 and Build Tools 35.0.0. Point `ANDROID_HOME` at the SDK or open the project in Android Studio.

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. It runs on Android 8.0 or later.
