#!/usr/bin/env python3
"""PC test of tools/diagdb.py: python3 tools/test/test_diagdb.py"""
import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import diagdb  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), '..', '..')
fails = 0


def check(cond, what):
    global fails
    if not cond:
        print('FAIL', what)
        fails += 1


TEXT = """
[ecu]
Engine | 7E0 | 7E8 | uds | 10 3E 22 19 14
Cluster | 714 | 77E | uds | 3E 22      # only these two
Airbag | 715 | 77F | kwp
[did]
* | F190 | VIN | ascii | | | | WVWZZZ1KZ6W000001
Engine | F40C | Engine speed | u16 | 0.25 | 0 | rpm | 850
Engine | 1000 | Coolant | s8 | 1 | 0 | C | -12
Engine | 1001 | Sweep | u16 | 1 | 0 | | 0..100
Engine | 1002 | Raw | hex | | | | 01 02 0A
Engine | 1003 | No sim | u8
[kwp_id]
Airbag | 80 | ECU name | ascii | | | | SRS
* | 81 | ECU serial | hex | | | | 01 02
[dtc]
* | P0301 | Cylinder 1 misfire detected
Engine | P0301 | Cylinder 1 misfire (engine) | 2F
Engine | U0100-87 | Lost communication with ECM | 08
Airbag | P0301 | Airbag fault | 2F
"""

check(diagdb.parse_dtc_code('P0301') == 0x030100, 'P0301')
check(diagdb.parse_dtc_code('U0100-87') == 0xC10087, 'U0100-87')
check(diagdb.parse_dtc_code('B1234') == 0x923400, 'B1234')
check(diagdb.format_dtc_code(0xC10087) == 'U0100-87', 'format')

db = diagdb.parse(TEXT)
check(len(db.ecus) == 3 and len(db.dids) == 6 and len(db.kwp_ids) == 2 and len(db.dtcs) == 4, 'counts')
eng, clu = db.ecu('engine'), db.ecu_by_tx(0x714)
airbag = db.ecu('airbag')
check(clu.services == [0x3E, 0x22], 'services')
check(airbag.protocol == 'kwp' and airbag.services == diagdb.KWP_DEFAULT_SERVICES and
      airbag.kwp_dtc_req == '18 00 FF 00', 'KWP ECU defaults')
custom_kwp = diagdb.parse('[ecu]\nA | 7E0 | 7E8 | kwp | | 18 02 FF 00\n')
check(custom_kwp.ecus[0].kwp_dtc_req == '18 02 FF 00', 'custom KWP DTC request')
sim = diagdb.Simulator(db, clock=lambda: 5.0)

def r(ecu, hexreq):
    out = sim.respond(ecu, bytes.fromhex(hexreq))
    return out.hex().upper() if out else None

check(r(eng, '3E00') == '7E00', 'tester present')
check(r(eng, '3E80') is None, 'suppress positive response')
check(r(eng, '1003') == '5003003201F4', 'session')
check(r(eng, '22F190') == '62F190' + b'WVWZZZ1KZ6W000001'.hex().upper(), 'VIN')
check(r(clu, '22F190').startswith('62F190'), 'VIN via *')
check(r(eng, '22F40C') == '62F40C0D48', 'rpm 850 / 0.25 = 3400 = 0D48')
check(r(eng, '221000') == '621000F4', 'signed -12')
check(r(eng, '221001') == '6210010019', 'sweep at t=5 s: 25')
check(r(eng, '221002') == '621002' + '01020A', 'hex')
check(r(eng, '221003') == '7F2231', 'no sim value')
check(r(airbag, '1081') == '5081003201F4', 'KWP diagnostic session')
check(r(airbag, '1A80') == '5A80535253', 'KWP ECU identification')
check(r(airbag, '1A81') == '5A810102', 'KWP wildcard identification')
check(r(eng, '22F190F40C') == '62F190' + b'WVWZZZ1KZ6W000001'.hex().upper() + 'F40C0D48', 'two DIDs')
check(r(eng, '22F1') == '7F2213', 'length')
check(r(eng, '1902FF') == '5902FF0301002FC1008708', 'DTCs')
check(r(eng, '190208') == '5902FF0301002FC1008708', 'mask 08: both have bit 3')
check(r(eng, '190201') == '5902FF0301002F', 'mask 01: only 2F')
check(r(airbag, airbag.kwp_dtc_req) == '580103012F', 'KWP DTC service')
check(r(airbag, '14FF00') == '54', 'KWP clear')
check(r(airbag, airbag.kwp_dtc_req) == '5800', 'KWP DTCs cleared')
check(r(eng, '1901FF') == '5901FF010002', 'count')
check(r(clu, '1902FF') == '7F1911', 'cluster has no 19')
check(r(eng, '14FFFFFF') == '54', 'clear')
check(r(eng, '1902FF') == '5902FF', 'cleared')
check(r(eng, '2E1234') == '7F2E11', 'write: not supported')

d = db.did_for(eng, 0xF40C)
check(diagdb.decode(d, bytes.fromhex('0D48')) == '850 rpm', 'decode u16')
check(diagdb.decode(db.did_for(eng, 0x1000), b'\xf4') == '-12 C', 'decode s8')
check(db.dtc_text(eng, 0x030100) == 'Cylinder 1 misfire (engine)', 'ECU text wins')
check(db.dtc_text(clu, 0x030100) == 'Cylinder 1 misfire detected', '* text')
check(db.dtc_text(clu, 0x03011C) == 'Cylinder 1 misfire detected', 'generic failure type')

for bad in ['[did]\n* | F190 | VIN | float', '[ecu]\nA | 7E0 | 7E8\nA | 7E1 | 7E9', '[dtc]\nX | P0301 | t',
            '[ecu]\nA | 7E0 | 7E8 | can', '[kwp_id]\nMissing | 80 | ID | ascii',
            '[ecu]\nA | 7E0 | 7E8 | kwp | | 22 00',
            '[ecu]\nA | 7E0 | 7E8 | kwp | | 1800FF00',
            '[ecu]\nA | 8000 | 7E8', 'Engine | 7E0']:
    try:
        diagdb.parse(bad)
        check(False, f'should fail: {bad!r}')
    except diagdb.DbError:
        pass

gen = diagdb.load(os.path.join(ROOT, 'sd', 'db', 'diag', 'generic.txt'))
check(len(gen.ecus) == 2 and gen.ecu('Engine').rx == 0x7E8, 'generic.txt')

# sessions with the S3 timeout
t = [100.0]
ss = diagdb.Simulator(db, clock=lambda: t[0])
check(ss.session_of(eng) == 1, 'default session')
ss.respond(eng, bytes.fromhex('1003')); check(ss.session_of(eng) == 3, 'extended')
t[0] += 4; check(ss.respond(eng, bytes.fromhex('3E80')) is None, '3E 80 no answer')
t[0] += 4; check(ss.session_of(eng) == 3, 'kept alive by 3E 80')
t[0] += 6; check(ss.session_of(eng) == 1, 'S3 timeout')
check(any('-> default' in e for e in ss.events), 'timeout event')

# writing: dump -> parse gives the same database
for src in (db, gen):
    text = diagdb.dump(src)
    back = diagdb.parse(text)
    check(back == src, 'dump / parse round trip')
check(diagdb.dump(db).count('[ecu]') == 1 and 'U0100-87' in diagdb.dump(db) and '[kwp_id]' in diagdb.dump(db),
      'dump content')
bad_db = diagdb.parse(TEXT)
bad_db.dids[0].name = 'VIN # comment'
try:
    diagdb.dump(bad_db)
    check(False, 'dump must refuse "#" in a value')
except diagdb.DbError:
    pass

# [field]: values inside a block, bit 0 = MSB of the first data byte after 61 ll
FT = """[ecu]
Engine | 7E0 | 7E8 | kwp
[field]
Engine | 21 01 | RPM     | 16 | 16 | le | 0.25 |     | rpm | 800..800
Engine | 21 01 | Coolant | 32 | 8  |    | 0.75 | -48 | C   | 90
Engine | 21 01 | Fan     | 41 | 1  | unverified |   |     |     | 1
Engine | 21 01 | Trim    | 48 | 16 | s  | 0.1  |     | %   | -5
"""
fdb = diagdb.parse(FT)
eng = fdb.ecu('Engine')
check(len(fdb.fields) == 4 and fdb.fields[2].flag('unverified') and fdb.fields[0].flag('le'), 'field parse')
data = bytes([0, 0, 0x80, 0x0C, 0xB8, 0x40, 0xFF, 0xCE])   # RPM 0x0C80 LE = 800, coolant 0xB8, fan bit 1
check(diagdb.field_value(fdb.fields[0], data) == 800, 'field le')
check(diagdb.field_value(fdb.fields[1], data) == 0xB8 * 0.75 - 48, 'field scale offset')
check(diagdb.field_value(fdb.fields[2], data) == 1, 'field single bit')
check(abs(diagdb.field_value(fdb.fields[3], data) - (-5.0)) < 1e-9, 'field signed')
check(diagdb.field_value(fdb.fields[3], data[:7]) is None, 'field beyond the data')
rsp = diagdb.Simulator(fdb).respond(eng, bytes.fromhex('2101'))
check(rsp[:2] == b'\x61\x01' and [diagdb.field_value(f, rsp[2:]) for f in fdb.fields] == [800, 90, 1, -5],
      'simulator answers 21 from the fields')
check(diagdb.Simulator(fdb).respond(eng, bytes.fromhex('2102')) == b'\x7F\x21\x31', 'unknown block')
fdb.sources.append('OBDb test. CC BY-SA 4.0')
check(diagdb.parse(diagdb.dump(fdb)) == fdb, 'field + source round trip')
for bad in ('Engine | 23 01 | X | 0 | 8', 'Engine | 21 01 | X | 0 | 12 | le', 'Engine | 21 01 | X | 0 | 8 | big',
            'Nobody | 21 01 | X | 0 | 8', 'Engine | 21 01 |  | 0 | 8'):
    try:
        diagdb.parse('[ecu]\nEngine | 7E0 | 7E8 | kwp\n[field]\n' + bad + '\n')
        check(False, f'should fail: {bad!r}')
    except diagdb.DbError:
        pass

# OBDb import (offline: a small signal set in OBDb's layout)
import obdb_import
SIG = {'commands': [
    {'hdr': '7E0', 'rax': '7E8', 'cmd': {'21': '01'}, 'freq': 1, 'filter': {'from': 2012},
     'signals': [{'id': 'RPM', 'name': 'Engine RPM', 'fmt': {'bix': 56, 'len': 16, 'blsb': True, 'div': 4, 'max': 16383.75, 'unit': 'rpm'}},
                 {'id': 'DPF', 'name': 'Diesel particulate filter regeneration', 'fmt': {'bix': 8, 'len': 1, 'max': 1, 'unit': 'offon'}}]},
    {'hdr': '7E0', 'rax': '7E8', 'cmd': {'21': '01'}, 'freq': 1, 'filter': {'to': 2011},
     'signals': [{'id': 'OLD', 'name': 'Old RPM', 'fmt': {'bix': 0, 'len': 8, 'max': 255, 'unit': 'rpm'}}]},
    {'hdr': '7D1', 'rax': '7D9', 'cmd': {'22': 'C101'}, 'freq': 1, 'dbgfilter': {'to': 2020, 'from': 2022},
     'signals': [{'id': 'WS', 'name': 'Wheel speed #1', 'fmt': {'bix': 0, 'len': 8, 'max': 255, 'unit': 'kilometersPerHour'}}]},
    {'hdr': '7E0', 'cmd': {'01': '0C'}, 'freq': 1, 'signals': [{'id': 'X', 'name': 'x', 'fmt': {'len': 8, 'max': 1}}]},
]}
check(obdb_import.year_applies({'to': 2017, 'from': 2028}, 2012) and not obdb_import.year_applies({'to': 2011}, 2012)
      and obdb_import.year_applies({'years': [2012]}, 2012) and obdb_import.year_applies({'from': 2010, 'to': 2014}, 2012),
      'OBDb year filter')
bl = obdb_import.blocks(SIG, 2012)
check([b.title() for b in bl] == ['7E0 21 01', '7D1 22 C1 01'] and not bl[0].unverified and bl[1].unverified,
      'OBDb blocks for a year (service 01 left out, debug years = unverified)')
check(obdb_import.skipped_by_profile(bl[0].signals[1], 'petrol') and
      not obdb_import.skipped_by_profile(bl[0].signals[0], 'petrol'), 'engine profile')
idb = diagdb.parse('[ecu]\nECM | 7E0 | 7E8 | kwp\n')
rep = obdb_import.merge(idb, 'Hyundai-Test', 2012, bl, lambda b, s: not obdb_import.skipped_by_profile(s, 'petrol'))
rpm = idb.fields_for(idb.ecu('ECM'), b'\x21\x01')
check(len(rpm) == 1 and rpm[0].bit == 56 and rpm[0].flag('le') and rpm[0].scale == 0.25 and rpm[0].unit == 'rpm',
      'OBDb signal -> field')
check(idb.ecu_by_tx(0x7D1) is not None and idb.ecu_by_tx(0x7D1).name == 'ABS' and 'Wheel speed 1' in
      [f.name for f in idb.fields] and any('new ECU ABS' in r for r in rep), 'new ECU, "#" removed from names')
check(len(idb.sources) == 1 and 'CC BY-SA 4.0' in idb.sources[0], 'attribution')
obdb_import.merge(idb, 'Hyundai-Test', 2012, bl, lambda b, s: True)
check(len(idb.fields) == 3 and len(idb.sources) == 1, 'import again replaces the blocks and the source line')
check(diagdb.parse(diagdb.dump(idb)) == idb, 'imported database round trip')

print(f'{fails} FAILED' if fails else 'all diagdb tests passed')
sys.exit(1 if fails else 0)
