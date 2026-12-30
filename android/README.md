# OBD Dash for Android tablets

The OBD_Dash functions as an Android app for a 10" tablet (first target: Lenovo Tab M10
FHD, Android 10), connected to the car through an ELM327 Bluetooth adapter: BLE (Vgate
iCar Pro 2S / IOS-Vlink, 18F0, FFE1 layouts) or Bluetooth Classic (SPP).

Kotlin + Jetpack Compose, minSdk 29 (Android 10), landscape, screen kept on.

## Build and install

Needs the Android SDK (`~/Android/Sdk`, local.properties) and Android Studio's JDK.

```sh
cd android
export JAVA_HOME=/opt/android-studio/jbr
./gradlew assembleDebug testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or open the `android/` folder in Android Studio and press Run.

On the tablet, once: Settings > About tablet > tap "Build number" 7 times, then
Developer options > USB debugging on; connect USB and allow the PC.

## Status

| Step | Page | State |
|---|---|---|
| 1 | Adapter: scan (Classic + BLE), connect, ELM327 set-up, console, simulated adapter, "Connect last" | built, emulator-tested with the simulated adapter; real adapter not tried yet |
| 2 | OBD live data (PIDs) with gauges | next |
| 3 | DTCs: read / clear, freeze frame | |
| 4 | Diag: ECU scan, identification, DTCs, read data, `[field]` blocks (database files from `sd/db/diag/`) | |
| 5 | Dash tiles from a DBC (adapter monitor mode, ATMA) | |
| 6 | Logs: parameter / CAN logs, shared as files | |

## Layout

| File | Role |
|---|---|
| `bt/Transport.kt` | byte pipe interface |
| `bt/ClassicTransport.kt` | SPP / RFCOMM (with the channel-1 fallback many clones need) |
| `bt/BleTransport.kt` | BLE serial: Vgate bef8d6c9 > 18F0 (2AF1 / 2AF0) > FFE1, by UUID like the dash's ble_svc.c; MTU 247, high connection priority, writes split to MTU-3 |
| `bt/SimTransport.kt` | simulated ELM327 + engine ECU (sweeping rpm / speed, VIN) for the emulator |
| `bt/Scanner.kt` | paired devices + Classic discovery + BLE scan; OBD-like names first |
| `elm/Elm327.kt` | one command at a time, answer = text up to the `>` prompt; set-up = the dash's (ATZ ATE0 ATL0 ATS0 ATH1 ATAT1 ATSP6) |
| `Link.kt` | app-wide connection state, console log, last adapter (SharedPreferences) |
| `ui/` | dark sidebar layout + status line like the dash |

## Android 10 notes

- Scanning needs the location permission **and** location switched on (Android 10 finds no
  BLE devices otherwise); the Adapter page says so and its Fix button opens the setting.
- Android 12+ uses "Nearby devices" (BLUETOOTH_SCAN / CONNECT) instead.
