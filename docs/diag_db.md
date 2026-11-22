# Diagnostic database (Diag page)

One plain-text file per make in `/db/diag/` on the SD card, for example `vw.txt` or
`mercedes.txt`. The same file serves two readers:

- **the dash** (Diag page): which ECUs to scan, which identifiers to read, how to
  decode them, the DTC texts;
- **a simulator** (bench): what each simulated ECU answers. `tools/diagdb.py` parses
  the file and builds the replies (`respond()`), so a simulator can import it.

Columns marked *sim* are only read by the simulator; the dash ignores them.

The dash never unlocks security access or runs routines. Clear DTC remains an
explicit, confirmed action on the ECU page.

## Layout

```
# comment (also after a value: "7E0  # engine")
[ecu]
Engine   | 7E0 | 7E8 | uds | 10 3E 22 19 14
[did]
*        | F190 | VIN | ascii | | | | WVWZZZ1KZ6W000001
[kwp_id]
Engine   | 90 | VIN (current) | ascii
[dtc]
Engine   | P0301 | Cylinder 1 misfire detected | 2F
```

- Sections `[ecu]`, `[did]`, `[kwp_id]`, `[field]`, `[dtc]`, in any order, each may appear more than once.
- `# source: <text>` lines (attribution of imported data, e.g. OBDb) are kept when the
  PC tool saves the file; other comments are not.
- One entry per line, columns separated by `|`, spaces around them ignored.
  Trailing empty columns can be left out.
- `#` starts a comment (whole line, or the rest of a line).
- Hex numbers without `0x`. Names are case-insensitive.

### [ecu]: control units

| Column | Meaning |
|---|---|
| name | unique name, used in `[did]` / `[dtc]` and shown on the dash |
| tx | request CAN ID (11-bit hex), the dash sends to this |
| rx | response CAN ID (11-bit hex), the ECU answers on this |
| protocol | `uds`, `kwp`, or `auto`; all use ISO-TP over the configured CAN IDs |
| services *(sim)* | service IDs the simulated ECU answers, hex, space separated. Others get NRC 0x11 (service not supported). Empty defaults to `10 3E 22 19 14` for `uds`, `10 3E 1A 21 18 14` for `kwp`, and both sets for `auto` |
| KWP DTC request | complete KWP ReadDTCByStatus request in hex, including `18`; default `18 00 FF 00`. KWP variants differ, so this is editable per ECU |

**Scan behavior:** `uds` and `auto` try UDS Tester Present (`3E 00`) first, then
probe KWP with diagnostic-session start (`10 81`) at the same request/response CAN
IDs. A positive KWP session response (`50 81`) selects KWP for that ECU for the
rest of the scan and ECU page. `kwp` starts with the KWP probe. The scan checks
only the candidate ECU addresses in this file; it does not sweep arbitrary CAN IDs.

### [did]: data identifiers (service 0x22, ReadDataByIdentifier)

| Column | Meaning |
|---|---|
| ecu | ECU name, or `*` = every ECU (e.g. the standard identification IDs) |
| did | identifier, 4 hex digits |
| name | shown on the dash |
| type | how the data bytes are decoded, see below |
| scale | physical = raw x scale + offset (numeric types; empty = 1) |
| offset | (empty = 0) |
| unit | e.g. `rpm`, `C`, `V` |
| sim *(sim)* | the value the simulator returns, see below; empty = the simulator answers NRC 0x31 (request out of range) |

An ECU-specific line wins over a `*` line with the same DID.

The dash's **Identification** button reads every DID in F180..F1FF that applies to the
ECU (its own lines and `*` lines), in file order.

### [kwp_id]: KWP ECU identification (service 0x1A)

| Column | Meaning |
|---|---|
| ecu | ECU name, or `*` = every ECU |
| local ID | one-byte KWP local identifier, hex |
| name | shown on the dash |
| type / scale / offset / unit | decoding, using the same numeric / ASCII / hex rules as `[did]` |
| sim *(sim)* | value returned by the bench simulator |

The KWP **Identification** button reads the listed local IDs for that ECU, in file
order. These IDs are manufacturer-specific; the database must list the IDs the ECU
actually implements. A KWP ECU can also use its `[kwp_id]` entries on the Read data
page. An empty `[kwp_id]` section is valid.

Types (multi-byte numbers are big-endian):

| type | data bytes | decoded as | sim value |
|---|---|---|---|
| `ascii` | any | text (trailing spaces / 0x00 / 0xFF removed) | the text |
| `hex` | any | hex bytes | hex bytes, e.g. `01 02 0A` |
| `u8` `u16` `u32` | 1 / 2 / 4 | unsigned x scale + offset | physical value, e.g. `850`; or a sweep `800..6000` (changes every second) |
| `s8` `s16` `s32` | 1 / 2 / 4 | signed (two's complement) | as above |

The simulator turns a physical sim value back into raw: raw = (value - offset) / scale,
rounded. The `[kwp_id]` simulator uses the same value conversion.

### [field]: values inside a data block (KWP 21 ll, UDS 22 hh ll)

Manufacturer live data often comes as one block with many values, e.g. Hyundai / Kia
KWP `21 01` (battery voltage, rpm, temperatures, ...). Each `[field]` line is one value:

```
[field]
# ecu | request | name | bit | bits | flags | scale | offset | unit | sim
ECM | 21 01 | Engine RPM                | 56  | 16 | le unverified | 0.25 |     | rpm | 800..6000
ECM | 21 01 | Engine coolant temperature | 200 | 8  | unverified    | 0.75 | -48 | C   | 90
```

| Column | Meaning |
|---|---|
| ecu | ECU name or `*` |
| request | the block request: `21 ll` (KWP ReadDataByLocalIdentifier) or `22 hh ll` (UDS) |
| name | shown on the dash / PC tool |
| bit | first bit, decimal, counted from the most significant bit of the first data byte after the echoed identifier (`61 ll` / `62 hh ll`): `bit / 8` is the offset in the Read data byte table, `bit % 8` the bit in that byte (0 = MSB) |
| bits | length in bits, 1..64 |
| flags | space separated: `le` = bytes in little-endian order (bits a multiple of 8), `s` = signed (two's complement), `unverified` = not confirmed on a car |
| scale / offset | physical = raw x scale + offset (empty = 1 / 0) |
| unit | e.g. `rpm`, `C`, `V` |
| sim *(sim)* | simulator value or sweep `a..b`; the simulator answers a `21 ll` / `22 hh ll` request from the fields of that block (bytes without a field are 0) |

This is the model of OBDb's signal sets (`bix`, `len`, `blsb`, `sign`, `mul`/`div`/`add`),
checked against OBDb's recorded answers; `tools/obdb_import.py` (and the PC tool's
"Import from OBDb") converts them. OBDb data is CC BY-SA 4.0: the importer adds a
`# source:` line with the attribution, and a file with imported fields stays under
CC BY-SA 4.0.

The dash reads `[field]` lines but does not use them yet (Live data page: roadmap L2).

### [dtc]: trouble code texts, simulated faults

| Column | Meaning |
|---|---|
| ecu | ECU name or `*` (text for every ECU) |
| code | `P0301` (SAE style, failure type 00), `P0301-1C` (with failure type byte), or 6 hex digits `030100` |
| text | shown on the dash |
| status *(sim)* | if set (hex status byte, e.g. `2F`), the simulated ECU reports this DTC with that status; empty = text only |

A UDS DTC is 3 bytes: the SAE code in the first two (P = 00, C = 01, B = 10, U = 11 in the
top two bits, then the 14 bits of the number, e.g. P0301 = 03 01), and a failure type byte.
KWP service 18 returns a two-byte code plus status; the dash displays those code bytes
as four hex digits and looks up the corresponding six-digit `[dtc]` entry with `00`
as the failure-type byte (for example `030100`).

UDS status bits (ISO 14229): 0x01 test failed, 0x02 test failed this cycle, 0x04 pending,
0x08 confirmed, 0x10 not completed since clear, 0x20 failed since clear, 0x40 not
completed this cycle, 0x80 warning indicator (MIL) requested.

## What the dash sends, what the simulator answers

| Request | Meaning | Answer (`respond()`) |
|---|---|---|
| `3E 00` | tester present (UDS ECU scan) | `7E 00` |
| `10 01` / `10 03` / `10 81` | UDS default / extended or KWP session start | `50 xx 00 32 01 F4` (simulated P2 50 ms, P2* 5000 ms); a non-default session falls back to default 5 s (S3) after the last request |
| `3E 80` | tester present, no answer wanted (the dash sends it every 2 s while a session is open) | nothing; keeps the session alive |
| `22 hh ll` | read DID | `62 hh ll` + data; unknown or no sim value: `7F 22 31` |
| `19 02 mm` | DTCs by status mask | `59 02 FF` + per DTC (status & mm != 0): 3 DTC bytes + status |
| `1A ll` | KWP read ECU identification by local ID | `5A ll` + the configured `[kwp_id]` data |
| `21 ll` | KWP ReadDataByLocalIdentifier (live data block; Read data field `01`, PC tool Probe / Watch) | `61 ll` + data built from the block's `[field]` sim values; no fields: `7F 21 31` |
| `09 ii` | OBD vehicle information (`09 02` VIN, `09 04` CAL ID, `09 06` CVN), Read data field `09 02` | not simulated (`7F 09 11`) |
| `18 ...` | KWP read DTCs by status | `58 nn` + `nn` records of 2 DTC bytes + status; request bytes are configured per ECU (default `18 00 FF 00`) |
| `19 01 mm` | number of DTCs | `59 01 FF 01 nn nn` |
| `14 FF FF FF` (UDS) / `14 FF 00` (KWP) | clear all DTCs | `54`; the simulator forgets its DTCs until restart |
| service not in the ECU's list | | `7F sid 11` |
| wrong length | | `7F sid 13` |

Example session:

```
dash -> 7E0  3E 00          sim -> 7E8  7E 00
dash -> 7E0  22 F1 90       sim -> 7E8  62 F1 90 57 56 57 5A 5A 5A 31 4B 5A 36 57 30 30 30 30 30 31
dash -> 7E0  19 02 FF       sim -> 7E8  59 02 FF 03 01 00 2F
```

## Editing

`tools/obd_dash_tool.py` edits the file in tables, uploads it to the dash and has a
console to try UDS and KWP requests (through the dash or against the built-in simulator),
see the decoding, and add an observed DID or local ID to the database. A file saved by
the tool is rewritten in the standard layout; comments are not kept.

## Checking a file

```sh
python3 tools/diagdb.py sd/db/diag/generic.txt                 # parse, check, summary
python3 tools/diagdb.py sd/db/diag/generic.txt Engine 22F190   # what the simulator answers
```
