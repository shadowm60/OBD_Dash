# OBD_Dash
ESP32-S3 based OBD-II dashboard with logging capabilities.

Based on Waveshare ESP32-S3-Touch-LCD-5
    > https://www.waveshare.com/esp32-s3-touch-lcd-5.htm
    > https://www.waveshare.com/wiki/ESP32-S3-Touch-LCD-5

## Boards

The firmware builds for two Waveshare boards (menuconfig > BSW Configuration > Board).
Both have the same 800x480 RGB panel, GT911 touch, CH422G expander and SD card, so the
UI is the same.

| | ESP32-S3-Touch-LCD-5 (default) | ESP32-S3-Touch-LCD-7 |
|---|---|---|
| Build | `tools/build.sh lcd5` (= `build/`, as before) | `tools/build.sh lcd7` (`build-lcd7/`, `sdkconfig.defaults.lcd7`) |
| CAN TX / RX | GPIO15 / 16 | GPIO20 / 19, shared with native USB: CH422G EXIO5 switches them to CAN at boot |
| Console, flashing | native USB (USB serial/JTAG) | **UART USB-C port** (CH343, UART0): the native USB port disconnects at boot |
| IO page DI0/DI1, DO0/DO1 | yes | no (shown as "-") |
| RTC (PCF85063) | yes | no: the clock comes from SNTP over Wi-Fi only |

```sh
tools/build.sh lcd7 -p /dev/ttyACM0 flash monitor     # 7 inch, via the UART port
```

To flash the 7 inch board over the native USB port anyway: power it up with BOOT held
(the CH422G only forgets the CAN switch at a power cycle).

## Architecture

Dependencies only point downwards. Only the LVGL task touches LVGL; the bus
side never blocks the UI.

```
main            init order / wiring only
hmi             EEZ Studio UI (src/ui, generated) + bridge/ (hand written)
  bridge/         hmi.c        ui_init, bridge timers, EEZ tick only when a variable changed
                  uivar.c / nav.c  menu pages: EEZ variables and screens by name (from Esp32_monitor)
                  view_sys.c   status line, Home, Display;  view_obd.c  OBD + CAN page options, logging
                  view_wifi.c / view_ble.c  Wi-Fi and BLE pages;  screen.c  keyboard, screen timeout
                  ui_bridge.c  lv_timer: comsm + vehicle_data -> EEZ variables (connection, needles)
                  actions.c    EEZ actions -> comsm / obd calls
                  eez_vars.cpp typed EEZ variable setters (strings are copied)
                  diag_view.c / pid_select_view.c  trouble codes, freeze frame, parameter list
                  live_view.c   live screens: gauge scaling, cached gauge backgrounds, swipe navigation
                  live_values.c signals -> v_* text variables of the live screens ("--" when stale)
comsm           connection state machine task, owns the OBD client
                comsm_diag: DTC read/clear + freeze frame jobs (pause polling while running)
obd             obd_client (one request in flight, timeout, NRC, addressing; ISO-TP for UDS/KWP)
                obd_pids   (Service 01 catalogue in flash, support/enable state, scheduler)
isotp           ISO 15765-2 transport (isotp-c) + glue to can_if
can_if          esp_twai driver: start / restart (bitrate, listen-only), TX queue with retries,
                RX dispatch by ID range, two monitor taps (log, bus monitor), bus stats
datalog         SD logging task: raw CAN (candump .log) + polled parameters (.csv)
io_svc          IO page: DI / DO through the CH422G, I2C scan, chip temperature
canmon          CAN page bus monitor: ID table, rates, bus load (from Esp32_monitor, without its logger)
wifi_svc        Wi-Fi station: scan, connect, stored network, retry in the background, SNTP clock (from Esp32_monitor)
web_svc         log file manager over Wi-Fi (http://<IP>/): download / delete the SD card logs
dash_svc        Dash page: decodes a CAN broadcast (rusEFI) with a DBC from the SD card
dbc             DBC parser + frame decoder, pure C (PC test: tools/test/test_dbc.sh)
diagdb          diagnostic database parser (docs/diag_db.md), pure C (PC test: tools/test/test_diagdb_c.sh)
ble_svc         Bluetooth LE central (NimBLE): scan, connect, pair (from Esp32_monitor)
vehicle_data    latest value + timestamp of every signal (producers -> consumers)
settings        persistent user config in NVS (one versioned blob, saved 2 s after last change)
board           LCD, touch, IO expander, SD card, LVGL port, PCF85063 RTC (no app knowledge)
```

### Common changes

| Want to...                         | Touch                                                        |
|------------------------------------|--------------------------------------------------------------|
| add a Service 01 PID               | `obd/obd_pid_table.c` (+ `vehicle_data/vehicle_signals.def`) |
| show a value on a live screen      | EEZ Studio: string variable + tile (copy one), `tools/eez-build.sh`, row in `s_values[]` (`hmi/bridge/live_values.c`) |
| drive a gauge needle               | EEZ variable on the meter, row in `s_bindings[]` (`hmi/bridge/ui_bridge.c`), scale fix in `live_view.c` |
| change a menu page (sidebar pages)  | edit its builder in `tools/obd_ui.py`, run it, then `tools/eez-build.sh`. EEZ Studio edits to these pages are overwritten by the next run; the live views are only edited in EEZ Studio |
| regenerate the UI code             | `tools/eez-build.sh` (headless EEZ Studio build, same as Build in the GUI) |
| handle a new EEZ action            | `hmi/bridge/actions.c`                                       |
| change bitrate / timeouts          | `idf.py menuconfig` -> BSW Configuration -> CAN / OBD        |
| persist a new setting              | field at the END of `app_settings_t` (no version bump), read / write it in the page's view (`settings_get` / `settings_put`) |
| add a diagnostic job               | new steps in `comsm/comsm_diag.c`, command in `comsm.c`      |
| log row rate / full bus capture    | `idf.py menuconfig` -> BSW Configuration -> Data logging / CAN |

### Connection sequence

1. `Connect` -> `01 00` functional on `0x7DF`; first responder in `0x7E8..0x7EF` is used.
2. Switch to physical addressing (`0x7E0` -> `0x7E8`), read `01 20`, `01 40`, ... while supported.
3. Poll the PIDs selected in OBD > Select parameters (only ECU-supported ones can be
   selected): fast group continuously, medium every 500 ms, slow every 2 s, up to 6 PIDs
   per request (OBD > Read speed). With nothing
   selected the bus stays quiet (optional keepalive: `CONFIG_OBD_KEEPALIVE_MS`).
4. `CONFIG_OBD_MAX_CONSECUTIVE_TIMEOUTS` timeouts in a row -> reconnect after `CONFIG_OBD_RECONNECT_DELAY_MS`.

CAN: 11-bit IDs, `CONFIG_CAN_BITRATE` (default 500 kbit/s), hardware filter `0x7E8/0x7F8`
(opened for a full bus capture with CAN > All traffic), ISO-TP frames padded to 8
bytes, flow control sent to the physical request ID. A send that loses arbitration to the
car's traffic is retried (up to 16 attempts within 20 ms): the ESP32-S3's CAN controller
would otherwise try each frame only once.

## Pages

The look comes from Esp32_monitor (`~/git/Esp32_monitor`): dark theme, a sidebar with
the page buttons and a status line (OBD, REC, Wi-Fi, BLE, SD card, clock) on every page.

| Page | What it does |
|---|---|
| **Home** | Board and firmware, uptime, clock, free RAM; one line per service (OBD, CAN, Wi-Fi, BLE, SD, logging) |
| **OBD** | Connect / disconnect, ECU status, MIL telltale next to Connect while connected (red = MIL on, amber = stored codes without MIL, green = none; tap = DTC page), the three live views, Select parameters, read speed, log parameters. Uses the **Car interface** chosen on the IO page |
| **DTC** | Read / clear / save the trouble codes, freeze frame. Read (and Clear, freeze frame) connect to the ECU first when OBD is not connected; it stays connected afterwards |
| **Dash** | 3 x 3 tiles with signals decoded from a CAN broadcast (rusEFI first) with a DBC file in `/db/dbc/` on the SD card (upload it on the web page); `--` when a signal stops. **Settings**: DBC file, base ID (bus ID of the DBC's first message; rusEFI's CAN base is configurable, default 512 = 0x200; all 11-bit IDs move with it), All signals (table). **Tap a tile** to choose its signal and warning / alarm limits (below / above): amber = warning, red blinking = alarm. Layout and limits are saved per DBC in `/db/dash/<dbc>.txt` (`1 = RPM | whi=6500 ahi=7200`), editable by hand. Listen only. Source = the **Car interface** (IO page): board CAN at the CAN page bitrate, or the BLE adapter in monitor mode (ID filter from the DBC; paused while OBD uses the adapter) |
| **Diag** | Diagnostics over UDS and KWP/ISO-TP from a database file per make in `/db/diag/` on the SD card (upload it on the web page): choose the file, **Scan ECUs** probes each candidate CAN ID pair (UDS first, then a KWP session probe; `kwp` entries probe KWP first), list who answers; **Scan + DTCs** also reads each answering ECU's trouble codes, **Save report** writes all of them to `dtc_scan_<date>.txt`; **tap an ECU**: Identification (UDS DIDs or configured KWP local IDs), Read DTCs, Clear DTCs (asks first), Save to SD (`dtc_<ECU>_<date>.txt`), **Read data**: an identifier from the database, or typed: a DID (`F190`), a KWP local ID (`01` = `21 01`, ReadDataByLocalIdentifier) or a whole read request with spaces (`09 02`, `1A 90`); answers as a byte table with offsets, Live (every 0.5 s) marks bytes that just changed (amber) or changed before (cyan); format and simulator notes in [docs/diag_db.md](docs/diag_db.md), starter file `sd/db/diag/generic.txt`, checker / simulator helper `tools/diagdb.py` |
| **CAN** | Board CAN bus monitor: every ID on the bus (DLC, last data, count, period; our own OBD requests too), frames/s, peak, bus load, error counters. Bitrate and listen-only (only while OBD is disconnected; Connect switches listen-only off). Raw log options |
| **Wi-Fi** | Scan, connect, forget, auto connect; IP, RSSI, SNTP time (stored in the RTC), address of the log file web page |
| **BLE** | 10 s scan, connect + pair, GATT services, forget bonds; Adapter console: raw commands to a BLE ELM327 adapter (ATZ, ATI, ATRV, 0100, custom) |
| **IO** | **Car interface** for OBD and the Dash: board CAN or the BLE ELM327 adapter (connect it once on the BLE page; it is remembered and reconnected by itself, every 5 s while not connected; Disconnect on the BLE page pauses that), with a status line, and the **receive filter** for listening (CAN monitor, raw log, Dash): Auto, Allow all, OBD 7E0-7EF, Dash DBC IDs, Custom ID / mask (hex); OBD itself is never filtered. Isolated inputs DI0 / DI1, outputs DO0 / DO1, I2C scan, chip temperature |
| **Display** | Brightness, screen timeout, gauge animation, SD card (remount), restart |

Text fields open an on-screen keyboard.

### Inputs and outputs (terminal block)

- **DI0 / DI1:** optocoupler inputs, 5-36 V between DIN0/DIN1 and DI COM, either polarity
  (NPN / PNP sensors, dry contacts with DI COM to the supply). Active = current flows.
- **DO0 / DO1:** optocoupler-isolated open-drain outputs to GND, 5-36 V, max 450 mA each.
  Off at power-up, never stored.
- The inputs sit on the CH422G IO expander, which has a single direction bit for all eight
  IO pins: reading them means switching every pin to input for ~0.3 ms, the SD card's CS
  included. The read holds the SD card's SPI bus meanwhile (between two SD commands), and
  only runs while the IO page is open.

## Live data screens

The **OBD** page opens them: **Drive**, **Race**, **Tune**. On a live screen, swipe
left/right to cycle Drive -> Race -> Tune; swipe up/down or long press to return to the OBD
page. The last page (live view or menu page) is shown again at power-up. A tile shows `--` when its PID is not
selected in OBD > Select parameters, not supported, or no reply for 10 s.

Every field is fed by one Mode 01 PID (or two for derived values). Select the PIDs you
want in OBD > Select parameters; only selected and supported PIDs are polled.

### Drive

Everyday driving: big RPM gauge on the left, tiles on the right.

| Field | Unit | PID | Notes |
|---|---|---|---|
| RPM gauge (needle) | rpm x1000 | 0C | scale 0..8, red zone from about 6.5 |
| RPM (digital, under the gauge) | rpm | 0C | |
| SPEED | km/h | 0D | large tile |
| COOLANT | °C | 05 | |
| FUEL | % | 2F | fuel tank level |
| BATTERY | V | 42 | control module voltage |
| INTAKE | °C | 0F | intake air temperature |
| CHECK ENGINE | – | 01 | see MIL below |

### Race

The original two-gauge screen (`liveData` in EEZ) with three tiles on each side.

| Field | Unit | PID | Notes |
|---|---|---|---|
| RPM gauge (needle) | rpm x100 | 0C | scale 0..90 |
| AFR gauge (needle) | AFR | 24 or 34 | lambda x 14.7, scale 10..20 |
| SPEED | km/h | 0D | left column |
| BOOST | bar | 0B (+ 33) | left column, MAP - BARO, see below |
| INTAKE | °C | 0F | left column |
| AFR | AFR | 24 or 34 | right column, lambda x 14.7 |
| COOLANT | °C | 05 | right column |
| OIL | °C | 5C | right column, engine oil temperature |
| CHECK ENGINE | – | 01 | see MIL below |
| max (under the RPM gauge) | rpm | 0C | peak hold |
| max (BOOST tile) | bar | 0B (+ 33) | peak hold |
| min - max (AFR tile) | AFR | 24 or 34 (+ 11) | peak hold, only while throttle >= 50 % (any throttle if PID 11 is not polled), so idle and overrun fuel cut don't count |

**Peak hold:** kept since boot or the last reset, also over a disconnect. Tap the RPM max,
the BOOST tile or the AFR tile to reset all three (a swipe starting there still changes
screens; a long press still returns to the OBD page). Every new sample counts, at the
rate the PID is polled.

### Tune

No gauges, a 4 x 4 grid of text tiles. All of it is also in `par_NNN.csv` when parameter
logging is on.

| Row | Field | Unit | PID |
|---|---|---|---|
| 1 | RPM | rpm | 0C |
| 1 | LOAD | % | 04 (calculated engine load) |
| 1 | MAP | kPa | 0B |
| 1 | BOOST | bar | 0B (+ 33) |
| 2 | THROTTLE | % | 11 |
| 2 | TIMING | ° before TDC | 0E |
| 2 | MAF | g/s | 10 |
| 2 | INTAKE | °C | 0F |
| 3 | STFT B1 / LTFT B1 | % | 06 / 07 |
| 3 | STFT B2 / LTFT B2 | % | 08 / 09 |
| 4 | AFR | AFR | 24 or 34 (lambda x 14.7) |
| 4 | AFR TARGET | AFR | 44 (commanded lambda x 14.7) |
| 4 | COOLANT | °C | 05 |
| 4 | FUEL | L/h | 5E (engine fuel rate) |
| – | CHECK ENGINE | – | 01 |

### Shared rules

- **MIL:** `CHECK ENGINE` appears top right on all three screens when PID 01 reports the
  MIL on; `(n)` is the stored DTC count from the same PID. PID 01 is always polled when the ECU supports
  it (shown checked and locked in Select parameters), so the MIL works without selecting
  it; it costs one request every ~2 s.
- **Boost** = (MAP - BARO) / 100 bar, from PID 0B minus PID 33. If 33 is not polled,
  101.3 kPa is used.
- **AFR** assumes gasoline (stoichiometric 14.7). PID 24 (O2 sensor 1, wide range,
  voltage) and PID 34 (same, current) both feed it; select whichever your ECU supports.
- **Needle animation** (Display > Gauge animation, on by default): each new sample moves
  the needle linearly to the new value over about the time between samples, so it keeps
  moving instead of jumping. The needle lags by up to one sample interval; untick it to
  show each sample as it arrives. Text tiles are never animated.
- **Read speed** (OBD > Read speed slider, x1..x6, default x6): how many PIDs are asked for in
  one Service 01 request (ISO 15765-4 allows 6). The ECU's answer time, not the bus or
  the CPU, limits the rate, so asking for 6 at once gives up to 6x the values per second.
  If the ECU rejects or half-answers a multi-PID request, the dash drops to 1 PID per
  request by itself (the OBD page then says "ECU accepts 1 PID");
  moving the slider tries again. The status line shows the result as `values/s`.
  Due slow/medium PIDs (temperatures, trims) get at most half of each request; the
  rest goes to the fast ones (rpm, speed, load, ...).
- **Brightness** (Display > slider, 10..100 %). The board's backlight driver (AP3032) is
  only switched on/off by the CH422G (EXIO2), so by default dimming is done in software:
  a black semi-transparent layer over the UI (the backlight keeps full power).
  Real dimming needs a wire: connect a GPIO whose function you don't use to the dimming
  pad next to R11 (10K) / C11 (1uF) in the backlight section of the schematic, and set
  `CONFIG_BACKLIGHT_PWM_GPIO` (menuconfig > Display brightness). The firmware then drives
  an inverted 20 kHz PWM there. Every ESP32 pin is already assigned on this board
  (GPIO6 = RTC interrupt, GPIO43/44 = RS485, ...). Auto brightness is disabled: the board
  has no light sensor.
- The formatting (decimals, derived values) is in `components/hmi/bridge/live_values.c`;
  the gauge scaling is in `components/hmi/bridge/live_view.c`.

The layout lives in `components/hmi/OBD_Dash.eez-project` (EEZ Studio 0.29). On screens
with a meter, the scale, arcs and labels lying fully inside a meter are drawn once into a
cached image; values placed on a meter must sit inside a panel, like the tiles do.

## PC tool (diagnostic database)

`python3 tools/obd_dash_tool.py sd/db/diag/generic.txt` (Python 3 with Tk, nothing else):

- **ECUs / DIDs / KWP IDs / DTCs** tabs: add, edit, delete entries (checked like the dash reads
  them); **Save** writes the file in the standard layout (`docs/diag_db.md`; comments in
  an edited file are not kept).
- **Upload to dash**: the dash's IP (Wi-Fi page) -> the file lands in `db/diag/`; open
  the Diag page again to load it.
- **Console**: pick an ECU, type a request (`22 F1 90`) or use the quick buttons; the
  answer is shown decoded. It goes through the dash (IP + the **PC tool PIN** shown on
  the dash's Wi-Fi / Diag page; OBD must be disconnected on the dash) or, ticked, to the
  built-in simulator. **Add this DID** turns an answer into a database entry. The dash
  only forwards read requests (3E, 10 01 / 10 03 / 10 81, UDS 22 / 19, KWP 1A / 21 / 18,
  OBD 01 / 09); wrong PINs are slowed down, 10 lock the API until the dash restarts.
- **Probe**: tries a range on the chosen ECU (KWP `21 01..FE`, `1A 80..9F`, UDS
  `22 0100..01FF`, `F180..F1FF`, `F400..F4FF`, OBD `09 00..0A`) and lists what answers;
  stops early when the service itself is not supported.
- **Import from OBDb...**: choose the model (OBDb repo, e.g. `Hyundai-i20`; "Model list"
  loads all), the model year and the engine type, Load: a tree of the model's KWP 21 / UDS 22
  blocks for that year with their signals, preselected by the engine type (diesel / LPG /
  turbo / GDI / dual-clutch / hybrid signals left out for "petrol, no turbo"). Import
  selected -> `[field]` entries (bit position, length, byte order, sign, scale, unit;
  `unverified` where OBDb has no confirmation for that year), new ECUs added by request
  ID, the CC BY-SA 4.0 attribution as a `# source:` line. Same from the command line:
  `python3 tools/obdb_import.py Hyundai-i20 2012 sd/db/diag/hyundai.txt --engine petrol`.
  The console and Watch decode the fields of a block next to the bytes (`?` = unverified).
- **Watch request**: repeats the request in the field (e.g. `21 01`) every 0.2-2 s and
  shows each data byte with min / max / number of changes (orange = changed now, blue =
  before) and the u16 of it and the next byte: rev the engine or let it warm up to find
  the bytes behind a value.

## Logging

Switched on the CAN page (Log raw CAN, All traffic) and the OBD page (Log parameters);
the choice is saved. A ticked box arms the log; files are only written during a session:
the raw log while OBD is connected or the CAN page monitor runs (Start monitor), the
parameter log while OBD is connected. Disconnect / Stop monitor closes the file, the next
session starts a new one; a short ECU dropout (reconnect) keeps the file. Files go to the
SD card root. Once the clock is set they are named by date and time
(`can_20261114_095436.log`) and stamped in Unix time; the CSV also gets a `local_time`
column. Before that (clock never set) they are numbered (`can_003.log`) and stamped in
seconds since boot. The clock comes from Wi-Fi (SNTP) and is kept in the board's RTC
(PCF85063, backup cell), so one Wi-Fi connection is enough until the cell runs out.
Time zone: `CONFIG_APP_TZ` (menuconfig > Clock and network, default Romania).

| Checkbox | File | Content |
|---|---|---|
| Log raw CAN | `can_<date>.log` | every frame received and sent (over the BLE adapter: our requests and the replies / monitored frames as the adapter reports them, timed on arrival), candump format (`(1.234000) can0 7E8#04410C1AF8`), opens in SavvyCAN / python-can / `canplayer`. Only `0x7E8..0x7EF` + our requests, or every frame on the bus with the **All traffic** checkbox next to it (the hardware filter is only opened while a raw log is written; a busy car bus can be 1000-2000 frames/s, ~60-80 KB/s on the card) |
| (with Log raw CAN) | `evt_<date>.txt` | what the dash itself did, same time base as the raw log: connection state changes, request timeouts, and once a second (only when something changed) the CAN error counters: failed sends, send retries, dropped frames, bus errors, bus state. A request that failed to go out never appears in `can_NNN.log`; it shows up here |
| Log parameters | `par_<date>.csv` | one row per `CONFIG_DATALOG_PARAM_PERIOD_MS` (200 ms), one column per polled PID, empty cell = no fresh value. A new file starts on every connect or PID selection change |

Files are synced every `CONFIG_DATALOG_SYNC_PERIOD_MS` (2 s); untick the box before
pulling the card. Status line shows `REC` while a log is open.

### Getting the logs over Wi-Fi

No need to pull the card: with the dash on Wi-Fi, open `http://<IP>/` (the Wi-Fi
page shows the address, e.g. `http://192.168.1.57/`) in a browser on the same network.
The page lists the `can_`, `par_`, `evt_` and `dtc_` files on the card by type, newest
first, with date and size, and the free space on the card. Click a name to download it;
delete single files or tick several (or "select all" per type) and **Delete selected**. DBC files for the Dash page are listed too and can be uploaded there (into `/db/dbc/`).
Files being recorded right now are marked *(recording)*: they can be downloaded (contents
up to the last sync) but not deleted. Nothing else on the card is listed or reachable.
There is no password, so anyone on the same network can do this; use it on your own
network or a phone hotspot.

**Auto connect** (Wi-Fi page, on by default): connect to the stored network at boot,
and keep trying while it is out of reach (5 quick attempts, then one every 30 s), also
after the connection is lost. So a dash started in the car connects by itself once it
is back in range of the home network. Disconnect or Forget stops the retries until the
next Connect.

## Enclosure

`CAD/` holds a 3D-printable back cover for the display: a parametric FreeCAD
macro, the STL/STEP exports and preview pictures. It has a chin below the glass
for the car cable, side openings for USB-C / microSD / BOOT / RESET, and an
AMPS mount pattern. Car wiring (KL15 → VIN, KL31 → GND, CAN-H, CAN-L) and what
to measure before printing: see `CAD/README.md`.

## Roadmap

1. Communication layer (done: can_if, obd, comsm, vehicle_data, ui_bridge)
2. Settings in NVS, DTC read/clear (Service 03/07/0A/04), freeze frame (Service 02) (done)
3. Live data screens: Drive / Race / Tune (done)
4. SD card logging (done)
5. Back cover for the car (designed in `CAD/`, waiting for measurements, not printed)
8. Android tablet app (`android/`, Kotlin + Compose, ELM327 over BLE / Bluetooth Classic):
   step 1 (adapter scan / connect / console) and step 2 (OBD live data, gauges) work on the tablet;
   step 3 (DTCs, freeze frame) and step 4 (Diag: scan, identification, DTCs, Read data with
   `[field]` values), step 5 (Dash tiles from a DBC over the adapter's monitor mode) and step 6
   (logs, reports, share) built, simulator-tested; see [android/README.md](android/README.md).
7. Hardware extension (research only): free pins of both boards, and an OBD-connector board with
   two CAN FD channels + K-line behind an STM32 co-processor, linked over RS485:
   [docs/hw_extension.md](docs/hw_extension.md).
6. Live data from manufacturer blocks (Hyundai/Kia first; their engine ECU answers KWP
   only). Packed blocks: KWP `21 01` / `21 02`, UDS `22 0100..0105`; byte layouts are not
   published and are found by watching bytes change.
   - **L1 (built, not run yet):** Read data on the Diag page sends `21 xx` / whole read
     requests and shows a byte table with change marks; the PC tool has Probe and Watch
     request (see "PC tool").
   - **Waiting for a trace from the car**, then L2. To collect, with the PC tool on ECM:
     1. Probe "KWP 21 01..FE" and "OBD 09 00..0A": save the console text.
     2. Watch `21 01` (then each other answering block): note the byte offsets that move
        at idle -> revving, cold -> warm, throttle closed -> open, and the readings of
        OBD rpm / coolant / IAT / battery at the same time (to match scale and offset).
     3. If `21` is refused (NRC 22 / 7F / 11), try "KWP session" (`10 81`) first.
   - **OBDb** (github.com/OBDb, CC BY-SA 4.0) has candidate layouts for these blocks per
     model (`Hyundai-i20`: 7E0 `21 00..B3`, 7E1 `21 A0`, ABS / steering `21 01`), all
     unverified for the 2012 i20 PB: the trace checks them. The PC tool imports a model +
     year from OBDb into the database file as `[field]` entries (done, see "PC tool").
   - **L2:** `[field]` section (done in the PC tool, simulator, importer; the dash skips it
     for now), then the dash: parse the fields, a Live data page polling the chosen blocks
     back to back with a CSV log.
   - **L3 (only if agreed):** UDS `2A` periodic / `2C` dynamic DIDs. Also check the CAN
     page for broadcast traffic on the OBD port and try an opendbc Hyundai DBC on the
     Dash page.
