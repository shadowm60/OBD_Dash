#!/usr/bin/env python3
"""Import live data block definitions from OBDb (https://github.com/OBDb) into a
diagnostic database file (docs/diag_db.md, section [field]).

    python3 tools/obdb_import.py MODEL_REPO YEAR DB_FILE [--engine PROFILE] [--dry-run]
    python3 tools/obdb_import.py Hyundai-i20 2012 sd/db/diag/hyundai.txt --engine petrol

OBDb has one GitHub repo per model (Make-Model) with signalsets/v3/default.json:
commands (hdr = request ID, rax = answer ID, cmd {"21": "01"} / {"22": "E001"},
filter / dbgfilter by model year, dbg) with signals (fmt: bix = bit index after the
echoed identifier, len, blsb = little endian, sign, mul, div, add, min, max, unit).
Checked against OBDb's recorded test answers: bix counts from the most significant
bit of the first data byte after 61 ll / 62 hh ll, like [field] bit.

Only KWP 21 and UDS 22 blocks are imported (Service 01 PIDs are the dash's own OBD
part). Entries OBDb marks as debug for that year come in with the flag
`unverified`. The engine profile leaves out signals of other engine types (diesel,
LPG, turbo, direct injection, dual-clutch) by their names; check the result.

License: OBDb data is CC BY-SA 4.0. The importer writes the attribution as a
"# source:" line into the file (kept when the PC tool saves it); files with
imported entries stay under CC BY-SA 4.0.

Standard library only (urllib); the model list is cached in ~/.obd_dash_obdb.json.
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import diagdb  # noqa: E402

RAW = 'https://raw.githubusercontent.com/OBDb/{repo}/main/signalsets/v3/default.json'
REPOS = 'https://api.github.com/orgs/OBDb/repos?per_page=100&page={page}'
CACHE = os.path.join(os.path.expanduser('~'), '.obd_dash_obdb.json')
ATTRIBUTION = ('Vehicle signal definitions from the OBDb (https://github.com/OBDb), by OBDb contributors, '
               'licensed under CC BY-SA 4.0 (https://creativecommons.org/licenses/by-sa/4.0/)')

UNITS = {'kilometersPerHour': 'km/h', 'celsius': 'C', 'volts': 'V', 'percent': '%', 'rpm': 'rpm',
         'degrees': 'deg', 'milliseconds': 'ms', 'seconds': 's', 'minutes': 'min', 'hours': 'h',
         'kilometers': 'km', 'amps': 'A', 'kilopascal': 'kPa', 'bar': 'bar', 'liters': 'l',
         'gramsPerSecond': 'g/s', 'newtonMeters': 'Nm', 'hertz': 'Hz', 'ohms': 'Ohm',
         'scalar': '', 'offon': '', 'unknown': '', 'noyes': '', 'normal': '', 'meters': 'm',
         'milligramsPerStroke': 'mg/str', 'litersPerHour': 'l/h', 'kilowatts': 'kW', 'watts': 'W',
         'metersPerSecondSquared': 'm/s2', 'degreesPerSecond': 'deg/s', 'pascal': 'Pa'}

# well-known Hyundai / Kia / generic request IDs, used for new ECUs
ECU_NAMES = {0x7E0: 'Engine', 0x7E1: 'Transmission', 0x7E2: 'Hybrid', 0x7E4: 'BMS', 0x7E7: 'AWD',
             0x7D1: 'ABS', 0x7D4: 'Steering', 0x7D6: 'TPMS', 0x7A0: 'BCM', 0x770: 'Gateway',
             0x7C6: 'Cluster', 0x7B3: 'Climate', 0x7D2: 'Airbag', 0x7A5: 'Smart key'}

_OTHER_ENGINES = ['diesel', 'particulate', 'dpf', 'regeneration', 'soot', 'sulfur', 'pilot injection',
                  'post injection', 'main injection', 'rail pressure', 'glow', 'urea', 'egr cooler',
                  'liquefied', 'lpg', 'butane']
_TURBO_GDI = ['turbo', 'boost', 'waste gate', 'wastegate', 'direct injection', 'gasoline direct',
              'fuel pressure', 'injection impulse', 'high pressure']
_GEARBOX = ['dual-clutch', 'dct', 'clutch #', 'clutch 1', 'clutch 2', 'odd shaft', 'even shaft']
_ELECTRIC = ['hybrid', 'electric motor', 'high voltage', 'hv battery', 'inverter', 'charging']
PROFILES = {
    'petrol (no turbo, no direct injection)': _OTHER_ENGINES + _TURBO_GDI + _GEARBOX + _ELECTRIC,
    'petrol turbo / direct injection': _OTHER_ENGINES + _GEARBOX + _ELECTRIC,
    'diesel': ['liquefied', 'lpg', 'butane', 'gasoline', 'knock', 'spark'] + _GEARBOX + _ELECTRIC,
    'keep all': [],
}
PROFILE_ALIASES = {'petrol': 'petrol (no turbo, no direct injection)', 'gdi': 'petrol turbo / direct injection',
                   'turbo': 'petrol turbo / direct injection', 'diesel': 'diesel', 'all': 'keep all'}


class ObdbError(Exception):
    pass


def _get(url, timeout=20):
    req = urllib.request.Request(url, headers={'User-Agent': 'obd-dash-tool'})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as f:
            return f.read()
    except urllib.error.HTTPError as e:
        raise ObdbError(f'{url}: HTTP {e.code}' + (' (model not in OBDb?)' if e.code == 404 else ''))
    except (urllib.error.URLError, OSError) as e:
        raise ObdbError(f'{url}: {e}')


def list_models(refresh=False, max_age=7 * 86400):
    """All OBDb model repos (Make-Model), cached for a week."""
    if not refresh:
        try:
            with open(CACHE) as f:
                c = json.load(f)
            if time.time() - c.get('time', 0) < max_age and c.get('repos'):
                return c['repos']
        except (OSError, ValueError):
            pass
    repos = []
    for page in range(1, 30):
        part = json.loads(_get(REPOS.format(page=page)))
        repos += [r['name'] for r in part if not r['name'].startswith('.') and '-' in r['name']]
        if len(part) < 100:
            break
    repos.sort(key=str.lower)
    try:
        with open(CACHE, 'w') as f:
            json.dump({'time': time.time(), 'repos': repos}, f)
    except OSError:
        pass
    return repos


def fetch(repo):
    try:
        return json.loads(_get(RAW.format(repo=repo)))
    except ValueError as e:
        raise ObdbError(f'{repo}: signal set is not JSON: {e}')


def year_applies(flt, year):
    """OBDb filter {from, to, years}: from > to = 'up to `to` or from `from`'."""
    if not flt:
        return True
    if year in flt.get('years', []):
        return True
    lo, hi = flt.get('from'), flt.get('to')
    if lo is not None and hi is not None:
        return (year <= hi or year >= lo) if lo > hi else lo <= year <= hi
    if lo is not None:
        return year >= lo
    if hi is not None:
        return year <= hi
    return False


@dataclass
class Signal:
    id: str
    name: str
    bit: int
    bits: int
    flags: list
    scale: float
    offset: float
    unit: str
    sim: str
    note: str = ''          # e.g. "enumeration", "on/off"


@dataclass
class Block:
    tx: int
    rx: int
    request: bytes
    unverified: bool
    freq: float
    signals: list = field(default_factory=list)

    def title(self):
        return f'{self.tx:03X} {self.request.hex(" ").upper()}'


def _clean(name):
    return ' '.join(name.replace('#', '').replace('|', '/').split())


def _signal(s, unverified):
    fmt = s.get('fmt', {})
    bits = int(fmt.get('len', 8))
    flags = []
    if fmt.get('blsb') and bits % 8 == 0 and bits > 8:
        flags.append('le')
    if fmt.get('sign'):
        flags.append('s')
    if unverified:
        flags.append('unverified')
    scale = float(f'{fmt.get("mul", 1) / fmt.get("div", 1):.10g}')
    offset = float(f'{fmt.get("add", 0):.10g}')
    unit = UNITS.get(fmt.get('unit', ''), '')
    note = 'enumeration' if 'map' in fmt else 'on/off' if fmt.get('unit') == 'offon' else ''
    lo, hi = fmt.get('min', 0), fmt.get('max')
    sim = f'{lo:g}..{hi:g}' if hi is not None and 'map' not in fmt else ''
    return Signal(s['id'], _clean(s.get('name', s['id'])), int(fmt.get('bix', 0)), bits, flags,
                  scale, offset, unit, sim, note)


def blocks(sigset, year):
    """21 / 22 blocks of a signal set that apply to the model year."""
    out = []
    for c in sigset.get('commands', []):
        if len(c.get('cmd', {})) != 1:
            continue
        (svc, arg), = c['cmd'].items()
        if svc not in ('21', '22') or not year_applies(c.get('filter'), year):
            continue
        try:
            req = bytes.fromhex(svc + arg)
            tx = int(c['hdr'], 16)
            rx = int(c.get('rax', ''), 16) if c.get('rax') else tx + 8
        except (ValueError, KeyError):
            continue
        if tx > 0x7FF or rx > 0x7FF or len(req) != (2 if svc == '21' else 3):
            continue                        # 29-bit or unusual: not for this dash
        unverified = bool(c.get('dbg')) or ('dbgfilter' in c and year_applies(c['dbgfilter'], year))
        b = Block(tx, rx, req, unverified, float(c.get('freq', 1)))
        b.signals = [_signal(s, unverified) for s in c.get('signals', []) if s.get('fmt', {}).get('len')]
        if b.signals:
            out.append(b)
    return out


def skipped_by_profile(signal, profile):
    words = PROFILES.get(PROFILE_ALIASES.get(profile, profile), [])
    n = signal.name.lower()
    return any(w in n for w in words)


def ecu_for(db, tx, rx, protocol):
    """ECU with this request ID in db, else a new one (appended)."""
    e = db.ecu_by_tx(tx)
    if e:
        return e, False
    name = ECU_NAMES.get(tx, f'ECU {tx:03X}')
    if db.ecu(name):
        name = f'{name} {tx:03X}'
    services = {'kwp': diagdb.KWP_DEFAULT_SERVICES, 'uds': diagdb.DEFAULT_SERVICES}.get(
        protocol, diagdb.AUTO_DEFAULT_SERVICES)
    e = diagdb.Ecu(name, tx, rx, protocol, list(services))
    db.ecus.append(e)
    return e, True


def merge(db, repo, year, blks, keep):
    """Add the chosen signals (keep(block, signal) -> bool) as [field] entries.
    Fields already in db for the same ECU + request are replaced. Returns report lines."""
    report = []
    by_tx = {}
    for b in blks:
        by_tx.setdefault(b.tx, []).append(b)
    added = 0
    for tx, bl in by_tx.items():
        chosen = [(b, s) for b in bl for s in b.signals if keep(b, s)]
        if not chosen:
            continue
        svcs = {b.request[0] for b, _ in chosen}
        protocol = 'kwp' if svcs == {0x21} else 'uds' if svcs == {0x22} else 'auto'
        ecu, new = ecu_for(db, tx, bl[0].rx, protocol)
        if new:
            report.append(f'new ECU {ecu.name} ({ecu.tx:03X} / {ecu.rx:03X}, {ecu.protocol})')
        elif 0x21 in svcs and ecu.protocol == 'uds':
            report.append(f'{ecu.name} is marked uds but has KWP 21 blocks: the scan tries KWP too; '
                          f'set it to kwp (or auto) if it only answers KWP')
        reqs = {b.request for b, _ in chosen}
        db.fields = [f for f in db.fields if not (f.ecu.lower() == ecu.name.lower() and f.request in reqs)]
        for b, s in chosen:
            db.fields.append(diagdb.Field(ecu.name, b.request, s.name, s.bit, s.bits, ' '.join(s.flags),
                                          s.scale, s.offset, s.unit, s.sim))
            added += 1
        report.append(f'{ecu.name}: {len(chosen)} fields in {len(reqs)} blocks')
    src = f'OBDb {repo} model year {year}. {ATTRIBUTION}'
    db.sources = [x for x in db.sources if not x.startswith(f'OBDb {repo} ')] + [src]
    diagdb.check(db)
    unv = sum(1 for f in db.fields if f.flag('unverified'))
    report.insert(0, f'{added} fields imported from OBDb {repo} ({year}); {unv} of all fields are unverified')
    return report


def main(argv):
    args = [a for a in argv[1:] if not a.startswith('--')]
    opts = dict(a[2:].split('=', 1) if '=' in a else (a[2:], '1') for a in argv[1:] if a.startswith('--'))
    if '--engine' in argv:
        i = argv.index('--engine')
        opts['engine'] = argv[i + 1] if i + 1 < len(argv) else ''
        args = [a for a in args if a != opts['engine']]
    if len(args) != 3:
        print(__doc__)
        print('engine profiles:', ', '.join(PROFILE_ALIASES))
        return 2
    repo, year, path = args[0], int(args[1]), args[2]
    profile = opts.get('engine', 'all')
    if PROFILE_ALIASES.get(profile, profile) not in PROFILES:
        print(f'unknown engine profile {profile!r}: {", ".join(PROFILE_ALIASES)}')
        return 2
    try:
        db = diagdb.load(path) if os.path.exists(path) else diagdb.Db()
        blks = blocks(fetch(repo), year)
    except (ObdbError, diagdb.DbError, OSError) as e:
        print(e)
        return 1
    if not blks:
        print(f'{repo} has no 21 / 22 blocks for {year}')
        return 1
    for line in merge(db, repo, year, blks, lambda b, s: not skipped_by_profile(s, profile)):
        print(line)
    if 'dry-run' in opts:
        return 0
    text = diagdb.dump(db, header=[f'OBD_Dash diagnostic database {os.path.basename(path)}',
                                   'format: docs/diag_db.md, written by tools/obdb_import.py'])
    diagdb.parse(text)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    print(f'written {path}')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
