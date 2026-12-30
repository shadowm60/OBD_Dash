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
| 1 | Adapter: scan (Classic + BLE), connect, ELM327 set-up, console, simulated adapter, "Connect last" | tested OK on the Lenovo Tab M10 FHD with the Vgate iCar Pro 2S over BLE (2026-12-30) |
| 2 | OBD: supported PIDs (01 00/20/40..), polling of selected + supported PIDs (FAST / MEDIUM 500 ms / SLOW 2 s, several per request while the answer fits one frame, response count digit, fallback to 1 PID), rpm + speed gauges with animated needles, value tiles (`--` after 10 s), Select parameters (saved) | works on the tablet (owner, 2026-12-30); simulated adapter: ~54 values/s, 48 ms/request, 3 PIDs/request |
| 3 | DTCs: MIL + count (01 01), stored / pending / permanent (03 / 07 / 0A) from every ECU, texts from `sd/db/diag/generic.txt` (bundled as an asset at build time) else the SAE J2012 group, clear (04) with confirmation, freeze frame 0 (02 02 00 + supported PIDs); one row per code and ECU with its lists (stored / pending / permanent) | built, tested on the tablet with the simulated adapter; not tried on a car yet |
| 4 | Diag: database files (every `sd/db/diag/*.txt` bundled at build time, plus Import file), Scan ECUs / Scan + DTCs (UDS 3E 00, then KWP 10 81, as the dash), ECU page: identification (22 F1xx / KWP 1A from `[kwp_id]`), DTCs (19 02 FF / KWP 18 ..) with the status bits listed, clear (14) with confirmation, Read data (list, `F190` = 22, `01` = 21, whole requests; read-only list as the dash), Live every 0.5 s with changed bytes amber / cyan, `[field]` values of a block | built, tested on the tablet with the simulated adapter (UDS engine 7E0, KWP gearbox 7E1); not tried on a car yet |
| 4b | Diag: session keepalive (10 03 + 3E 80), save reports | |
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
| `obd/Pids.kt` | Service 01 PID catalogue (port of the dash's obd_pid_table.c + vehicle_signals.def), answer splitting, supported bitmaps |
| `obd/CanText.kt` | adapter answer lines (ATH1 ATS0) -> messages per sender, multi-frame reassembled |
| `obd/Scheduler.kt` | next batch of PIDs (the dash's obd_pid_next_batch, answer kept in one frame) |
| `obd/Obd.kt` | discovery + polling loop, values / status flows, selection (SharedPreferences `obd`) |
| `ui/ObdPage.kt`, `ui/Gauge.kt` | OBD page: gauges, tiles, parameter selection |
| `obd/Dtc.kt`, `obd/Dtcs.kt`, `ui/DtcPage.kt` | DTC codes / texts, read / clear / freeze frame jobs, DTC page |
| `diag/DiagDb.kt` | port of the dash's database parser (`docs/diag_db.md`): [ecu] [did] [kwp_id] [field] [dtc], decoding, read-only allow list |
| `diag/Diag.kt`, `ui/DiagPage.kt` | Diag jobs (scan, identification, DTCs, clear, read data / live) over `Elm327.request(tx, rx, ..)` (ATSH / ATCRA only on change), Diag page |
| `ui/` | dark sidebar layout + status line like the dash |

## Android 10 notes

- Scanning needs the location permission **and** location switched on (Android 10 finds no
  BLE devices otherwise); the Adapter page says so and its Fix button opens the setting.
- Android 12+ uses "Nearby devices" (BLUETOOTH_SCAN / CONNECT) instead.
