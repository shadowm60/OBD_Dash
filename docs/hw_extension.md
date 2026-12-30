# Hardware extension: free pins and a CAN FD + K-line board

Research notes (2026-12-30), nothing built yet. Goal: an extension board with two CAN FD
channels and a K-line, wired to an OBD-II (SAE J1962) connector, usable from both dash
boards (Waveshare ESP32-S3-Touch-LCD-5 and -7).

Sources: Waveshare's ESP32-S3-Touch-LCD-5 wiki "Pinouts" section, the 7" V1.2 schematic
notes in `~/git/Esp32_monitor/README.md`, and this repo's board code. Marked *unverified*
where only one source says it.

## 1. ESP32-S3 pin use on both boards

Both boards use an ESP32-S3-WROOM-1-N16R8 (16 MB flash, 8 MB octal PSRAM).

| GPIO | Use (both boards) |
|---|---|
| 0, 1, 2, 3, 5, 7, 10, 14, 17, 18, 21, 38-42, 45-48 | RGB LCD (data, VSYNC 3, HSYNC 46, DE 5, PCLK 7) |
| 4 | touch interrupt (GT911) |
| 8 / 9 | I2C SDA / SCL: CH422G, GT911, RTC (5"), and the I2C terminal / header |
| 11 / 12 / 13 | SD card SPI MOSI / SCK / MISO (CS = CH422G EXIO4) |
| 26-37 | flash + octal PSRAM inside the module: never usable |

What is left differs per board:

| GPIO | 5" (Touch-LCD-5) | 7" (Touch-LCD-7 V1.2) |
|---|---|---|
| 6 | PCF85063 RTC interrupt (repo note; the wiki does not give it: *unverified*). Not on a connector | **free**, on the J8 "Sensor AD" header (3V3 / GND / AD), 0-3.3 V, ADC1 ch5 |
| 15 / 16 | CAN TX / RX (TJA1051 transceiver, terminal) | RS485 TX / RX (J7, auto direction) |
| 19 / 20 | native USB D- / D+ (USB-C) | CAN RX / TX, shared with native USB (EXIO5 switch) |
| 43 / 44 | RS485 RX / TX (SP3485, auto direction, terminal) | UART0 = console (CH343 USB-C, H3 header) |

CH422G expander: 5" EXIO0 = DI0, EXIO5 = DI1, OC0 / OC1 = DO0 / DO1, EXIO1-4 = touch
reset, backlight, LCD reset, SD CS. 7": EXIO1-4 the same, EXIO5 = USB / CAN switch,
EXIO6 = LCD supply, IO0 / IO7 / OC0-3 not connected. The expander is slow (one I2C
transaction per change) and all IO pins share one direction bit: fine for enables and
resets, not for SPI chip selects or interrupts.

**Conclusion: neither board has a free bare GPIO on a connector, except GPIO6 on the 7".**
An extension has to use one of the board's existing interfaces:

| Interface | 5" | 7" | For an extension |
|---|---|---|---|
| RS485 (differential, half duplex, auto direction) | terminal, GPIO43/44 | J7, GPIO15/16 | **best fit**: robust over a cable, unused today on both boards. Max baud rate of the auto-direction circuit unknown: measure (try 921600, then 2 M) |
| CAN 2.0 (TWAI) | terminal | J6 | possible as a private 1 Mbit/s link, but then the board no longer sits on the car's HS-CAN itself |
| I2C (terminal / H1, 3.3 / 5 V) | yes | yes | control only: shared with touch, 400 kHz |
| native USB (OTG host, 12 Mbit/s) | USB-C, free once the console moves | used by CAN | 5" only, fast, but the 5" then has no console (UART0 pins are the RS485) |
| SD SPI bus 11/12/13 | only on the card slot | same | no: no connector, and no free CS / interrupt pins for SPI CAN controllers |

So SPI CAN FD controllers (MCP2518FD) wired straight to the ESP32 are out: no free pins
for two chip selects and an interrupt.

## 2. Proposed extension board: a co-processor

A small MCU on the extension does the real-time work (CAN FD, ISO-TP, K-line timing) and
talks to the dash over one link (RS485 recommended, see above).

```
 OBD J1962 ──┬─ 6/14  ─[CAN FD xcvr]─ FDCAN1 ┐
             ├─ 3/11  ─[CAN FD xcvr]─ FDCAN2 │  STM32G0B1 (2x FDCAN)
             │  (jumper matrix 1,3,8,9,11,12,13)  or STM32G474 (3x FDCAN)
             ├─ 7 / 15 ─[L9637D]──── UART + GPIO│
             ├─ 16 +12 V (KL30) ─[fuse, ideal diode, TVS]─ buck 5 V / 3.3 V ─┐
             └─ 4 / 5 GND                     └── RS485 ── dash (terminal / J7)
                                                    load switch ── dash VIN
```

| Part | Suggestion | Why |
|---|---|---|
| MCU | STM32G0B1 (2 FDCAN, USB, cheap) or STM32G474 (3 FDCAN, 170 MHz) | FD controllers built in: no SPI controllers, hardware filters, timestamps |
| CAN FD transceivers | TCAN1462-Q1 / TJA1462 (SIC, up to 8 Mbit/s) or TCAN1044A-Q1 (5 Mbit/s) | automotive, standby pin; 2-5 Mbit/s data phase is what cars use |
| CAN protection | PESD2CANFD24 ESD diode, switchable split termination per channel | the car is terminated already: termination off by default |
| K-line | L9637D (K and L line) | ISO 9141-2 / ISO 14230 (KWP2000) at 10.4 kbit/s; L-line for 5-baud init on old cars |
| Power in | OBD pin 16 (permanent +12 V), fuse, ideal-diode reverse protection (LM74700-Q1), TVS for load dump | the OBD socket is always live |
| Dash power | MCU-controlled load switch to the dash's VIN (5": 7-36 V input) | dash on with ignition / bus activity, off with < 1 mA standby; closes logs cleanly first |
| Ignition sense | battery voltage > ~13.2 V (engine running) or CAN activity, optional KL15 wire | OBD pin 16 doesn't switch with ignition |

### OBD connector routing

| J1962 pin | Signal | On the extension |
|---|---|---|
| 6 / 14 | HS-CAN (ISO 15765-4); CAN FD on newer cars | FD channel 1. Or a jumper to the dash's own TWAI **only if the bus is classic CAN** (see "Gotchas") |
| 3 / 11 | manufacturer-specific, e.g. Ford / Mazda / GM MS-CAN | FD channel 2 through the jumper matrix |
| 1, 8, 9, 12, 13 | manufacturer-specific (GM single-wire CAN on 1, DoIP Ethernet on 3/11/12/13 on some newer cars) | jumper matrix, **open by default** |
| 7 | K-line | L9637D K |
| 15 | L-line | L9637D L |
| 2 / 10 | J1850 (old US Ford / GM) | not planned |
| 4 / 5 | chassis / signal ground | GND |
| 16 | +12 V battery | power in |

## 3. What it opens up

- UDS over CAN FD (ISO 15765-2:2016: 64-byte frames, escape-sequence first frames):
  newer Hyundai / Kia, GM, Stellantis cars whose OBD CAN is FD.
- Two buses at once: HS-CAN plus a comfort / MS-CAN on 3/11 (Dash page from body CAN,
  diagnostics on the other).
- K-line: KWP2000 and ISO 9141-2 for older cars (pre-2008 Europe), including the
  5-baud and fast init timings the MCU handles; VAG KWP1281 possible later (needs an
  exact 5-baud init and byte-level timing: an MCU can, an ELM327 can't).
- Logging without the BLE adapter's limits: the MCU timestamps and buffers every frame.

## 4. Firmware work on the dash

- A third car link next to the board CAN and the ELM327 (`obd_client_set_link`, comsm,
  datalog taps): request / response with tx / rx IDs, frames for the monitor and log.
- A framed link protocol over RS485 (COBS or SLIP + CRC; commands: open channel with
  bitrates, filters, send, frames up with timestamps, K-line init / send).
- `isotp`: CAN FD frame sizes (DLC up to 64) and the 2016 first-frame escape.
- `can_if` monitor / datalog: FD frames (candump `##` format) and the channel number.
- Extension firmware itself (STM32): its own repo or a `ext/` folder.

## 5. Gotchas

- **The ESP32-S3 TWAI is classic CAN only.** A classic controller treats every FD frame
  as a format error and sends error frames, which disturbs the whole bus. Never connect
  the dash's own CAN to an FD bus, not even listen-only by default; on FD cars route
  pins 6/14 to the extension's FD channel.
- OBD pin 16 is permanent +12 V: without the load switch the dash drains the battery.
- The 3/11/12/13 pins carry Ethernet (DoIP) on some newer cars: don't connect CAN
  transceivers to them blindly, hence the matrix open by default.
- RS485 auto direction: the board switches TX / RX itself, so the link is half duplex and
  its maximum speed has to be measured on each board before choosing the protocol speed.
- The 5" terminal pin order is not given on Waveshare's wiki; check it on the board
  before designing the cable.

## 6. Open questions for the owner

1. Link to the dash: RS485 (recommended, both boards), or 5"-only USB host (faster).
2. MCU: STM32G0B1 (two FD channels) or STM32G474 (three: room for HS-CAN + MS-CAN + a
   third, e.g. a dedicated logger tap).
3. Power the dash from the extension (OBD-only install, one cable) or keep the dash on
   KL15 as today.
4. Single-wire CAN (GM) and J1850: leave out (current proposal)?
