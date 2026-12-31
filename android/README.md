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
| 4b | Diag: session keepalive (positive 10 03 on Read data -> 3E 80 every 2 s while idle; ends on 10 01, other ECU, 10 min idle) | built, simulator-tested only |
| 5 | Dash: DBC files (Import DBC, or `sd/db/dbc/*.dbc` bundled), Base ID (bus ID of the lowest DBC ID), adapter monitor (ATCAF0 ATCSM0 ATCF/ATCM = smallest block over the DBC's IDs, ATMA, restart on BUFFER FULL; stops by itself when OBD / Diag / console need the adapter), 3 x 3 tiles (`--` after 3 s), tap = signal + warning / alarm limits (amber / red blinking, 1 % hysteresis), layout per DBC in the dash's line format, All signals table | built, tested on the tablet with the simulated adapter and the owner's hyundai_i20_pb.dbc (~84 frames/s); not on a car |
| 6b | OBD layout per PID: Tile / Dial / Graph (chips in Select parameters, saved; graph = last 60 s, auto range; dials share the row, 1-3 per row). Event log for analysis after a drive: header (app, device, Android, adapter), connect / set-up replies with timings, BLE disconnect reason (GATT status, e.g. 8 = link timeout, 133 = GATT error), OBD phases, timeouts / NO DATA / adapter errors (first 5 of each, with the request), stats every 10 s, stop reason, Dash monitor start / stop / restarts | built, emulator-tested at the tablet's resolution with the simulated adapter; failure cases (BLE loss, timeouts) not run |
| 6c | Protocol search (Adapter page "Protocol", default Auto): 01 00 on CAN 11/500, CAN 29/500, K-line KWP fast init, KWP 5 baud, ISO 9141-2, J1850 VPW, J1850 PWM, then CAN 250 kbit/s last (a wrong bit rate puts error frames on a running bus); the protocol that worked last is tried first; nothing answers = fallback + search again at OBD Start; every attempt in evt_. K-line / J1850 answers parsed from their headers (KWP format byte / ISO 9141 3-byte header, checksum dropped, multi-message DTC / VIN joined), 1 PID per request there. Diag, Dash monitor and raw CAN log need 11-bit CAN (clear message otherwise). Background running: foreground service + partial wake lock while OBD polls or the Dash monitors (notification "OBD Dash") | built; emulator: search finds a simulated K-line car in ~1 s, full search without a car ~9 s (longer on a real car), OBD + DTCs over K-line OK, par_ log kept its 200 ms rate with the screen off in forced deep idle; not on a real car / K-line / with the real adapter in the background |
| 6e | GPS in logs (Logs page switch, default off; interval 1 / 2 / 5 / 10 s): Android's LocationManager (GPS provider, no Google services), receiver only on while OBD polls with the switch on (battery); columns `lat,lon,alt [m],gps speed [km/h],heading [deg],gps acc [m]` after `local_time` in `par_` (latest fix, empty when older than max(5 s, 3 x interval)) and in the OBD export (fixes kept since the last Clear, matched to each answer time); switching it while a par_ file is open starts a new file; foreground service type `location` while GPS runs (positions with the screen off); first fix / lost / back in evt_ | built; emulator with `emu geo fix` positions: par_ and export columns filled, Logs page status; not on the tablet / in a car yet |
| 8a | Car profiles (new "Car" page, first in the sidebar; status line shows "Car: <name>"): list + switch (only while OBD / Dash / DPF are stopped), New (copy settings) / New (empty), Delete, details (name, make, model, year, engine, VIN, notes). Per car: protocol setting + last protocol found, selected PIDs + Tile / Dial / Graph, Diag database, Dash DBC + base IDs + tile layouts, DPF field choices + last regen. Shared: adapter, log switches, GPS, imported files. Switching saves the live settings files into `p<id>_<group>` and loads the other car's copy; graphs / recording start empty. Log file names end in `_<profile>` (par_ / can_ / evt_ / obd_ / dtc_). The first start turns today's settings into profile "My car". Next: 8b VIN recognition, 8c learned data per car, 8d saved read sequences (read-only) | built; emulator: two profiles, PIDs / layout kept per car across switches; not on the tablet yet |
| 8b | VIN recognition: once the protocol is found on a new adapter connection, 09 02 is read once (CAN and K-line answers, count / padding bytes dropped). A profile with that VIN is switched to (if OBD / Dash / DPF are stopped). Unknown VIN: banner under the status line "This is <current car>" (saves the VIN, fills empty make / year) / "New profile for this car" (copy of the current settings, named "<make> <year>", Diag database picked by make: hyundai.txt, vw.txt, ...) / "Later". Make from the WMI (short list), model year from character 10 (hint: European makes do not always fill it). Car page: switch "Recognise the car by its VIN" (default on), Read VIN button, status. No VIN answer (older cars): the car is chosen by hand | built; emulator with the simulated adapter: banner, new profile from the VIN with hyundai.txt, reconnect from another profile switches back automatically; unit tests for CAN / K-line VIN answers; not on the tablet / a car yet |
| 8c | Learned data per car: `files/learned/car<id>.txt` in the database format (docs/diag_db.md), merged over the chosen database file (a learned entry replaces the one with the same key and comes first). Learned automatically: the protocol an ECU really answers in the Diag scan (e.g. a KWP-only engine ECU marked uds). By hand: Read data "Save for this car" (22 hh ll / 1A ll as identifier with name + type + scale / offset / unit; a value inside a 21 ll / 22 hh ll block as field: byte offset after the echo, 1 / 2 / 4 bytes, signed, little endian, preview), "OK?" on an unverified field (kept without the mark), "Add / Edit text" on Diag and OBD DTC rows (OBD page: ecu `*`; texts from the chosen database's `*` entries now show there too). Car page: summary, Export learned file (logs folder as `learned_<car>.txt`, for the PC tool / sharing), Delete learned data. Deleting a profile deletes its file | built; emulator with the simulated adapter: scan learned TCM = KWP, identifier, field (preview 49 = byte 9), DTC text, Car page counts; merge / dump unit test; not on the tablet / a car yet |
| 7b | Supported PIDs read once per adapter connection: when the OBD page opens (or Select parameters), kept until the adapter disconnects; Start and the DPF page reuse the list (no new 01 00 round); an empty answer (ignition off) is not kept, the next open / Start asks again; not read while the Dash monitors | built; emulator: one "PIDs supported" line for OBD page + Start + DPF Start; not on the tablet / a car yet |
| 7 | DPF page (diesel): standard J1979-DA PIDs 7A / 7B (DPF Δ / inlet / outlet pressure), 7C (DPF inlet / outlet temperature), 78 (exhaust gas temperatures), 8B (regen running, active / passive, normalized regen trigger % ~ soot load, average km / min between regens), 85 (AdBlue level, consumption), A6 (odometer), plus rpm / speed / coolant, one PID per request ~1 s per round; drawing of the filter (darkens with soot, green / amber / red edge, glows orange with a timer while regenerating), Δp / inlet temperature / soot graphs (10 min), tiles. km to the next regen = estimate (average distance x (1 - trigger)); regen start / end noticed by the app go to evt_ and are remembered (date, duration, odometer -> "since last regen"). Values standard OBD lacks (soot mass, soot load, ash, km since / to regen, regen status / count, AdBlue level / range) come from [field] lines of the chosen Diag database: matched by name, or picked per database under "Manufacturer values". Start stops OBD polling and the other way round. Simulated adapter: diesel PIDs with a 2 min soot cycle ending in a 20 s regen. OBD Export now only saves into the logs folder; a "Share" button sends the last export | built; emulator with the simulated adapter (DPF view before / during regen, sources list); PID layouts from J1979-DA, not checked on a real diesel yet |
| 6d | OBD page "Export": every value recorded since the app started or the last "Clear", over all Start / Stop sessions (ring buffer of up to 2 M values, oldest dropped) -> `obd_<date>.csv` (one row per answer time, column `session` = which Start, a column per PID; each PID holds its last value until a new one is read, as MegaLogViewer and similar viewers expect, empty only before its first value in a session; a new session starts empty; GPS columns hold the session's last position), then the share sheet; also on the Logs page. Works without "Log parameters". Graphs keep their data after Stop (axis stands still) and across a new Start: the stopped time is cut out and a dashed amber "Start" line separates the sessions. "Clear" (only while stopped) empties graphs and recording. Numbers in all CSVs always use '.' | built; emulator with the simulated adapter: 2 sessions -> graphs with the separator, export with session 1 / 2, share sheet; not on the tablet / a car yet |
| 6 | Logs: Log parameters (`par_<date>.csv`, every 200 ms while OBD runs, new file on start / selection change), Log raw CAN (`can_<date>.log` candump: every frame sent / reported by the adapter incl. monitor frames), Log events (`evt_<date>.txt`, own switch, on by default), reports `dtc_obd_` (DTC page), `dtc_scan_` / `dtc_<ECU>_` (Diag), file list with viewer, multi-select Share (Android share sheet) / Delete; folder `Android/data/io.obddash.tablet/files/logs` (also over USB) | built, tested on the emulator with the simulated adapter (all four file types, share sheet); not on the tablet / a car yet |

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
| `dash/Dbc.kt` | port of the dash's DBC parser (components/dbc): Intel / Motorola, signed, mux, ID offset |
| `dash/Dash.kt`, `ui/DashPage.kt` | DBC files, base ID, layout + limits (SharedPreferences `dash`), monitor loop, Dash page |
| `logs/Logger.kt`, `ui/LogsPage.kt` | log files (formats as the dash's datalog), reports, file list / share (FileProvider `io.obddash.tablet.files`) |
| `diag/Diag.kt`, `ui/DiagPage.kt` | Diag jobs (scan, identification, DTCs, clear, read data / live) over `Elm327.request(tx, rx, ..)` (ATSH / ATCRA only on change), Diag page |
| `ui/` | dark sidebar layout + status line like the dash |

## Android 10 notes

- Scanning needs the location permission **and** location switched on (Android 10 finds no
  BLE devices otherwise); the Adapter page says so and its Fix button opens the setting.
- Android 12+ uses "Nearby devices" (BLUETOOTH_SCAN / CONNECT) instead.
