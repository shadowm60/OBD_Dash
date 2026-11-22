#!/usr/bin/env python3
"""Diagnostic database (docs/diag_db.md): parser, checks, decoder and the
simulator side (respond()).

    python3 tools/diagdb.py FILE                    parse, check, print a summary
    python3 tools/diagdb.py FILE ECU REQUEST_HEX    print what the simulator answers

As a module (e.g. in a bench simulator):

    import diagdb
    db = diagdb.load('vw.txt')
    sim = diagdb.Simulator(db)
    ecu = db.ecu_by_tx(0x7E0)
    reply = sim.respond(ecu, bytes.fromhex('22F190'))   # -> bytes or None (no answer)

[field] entries are values inside a data block (KWP 21 xx, UDS 22 xxxx), e.g. imported
from OBDb (tools/obdb_import.py); the simulator answers such a block from their sim
values.
"""
import sys
import time
from dataclasses import dataclass, field

DEFAULT_SERVICES = [0x10, 0x3E, 0x22, 0x19, 0x14]
KWP_DEFAULT_SERVICES = [0x10, 0x3E, 0x1A, 0x21, 0x18, 0x14]
AUTO_DEFAULT_SERVICES = [0x10, 0x3E, 0x22, 0x19, 0x1A, 0x21, 0x18, 0x14]
FIELD_FLAGS = ('le', 's', 'unverified')
TYPES = {'ascii': 0, 'hex': 0, 'u8': 1, 'u16': 2, 'u32': 4, 's8': 1, 's16': 2, 's32': 4}


class DbError(Exception):
    pass


@dataclass
class Ecu:
    name: str
    tx: int
    rx: int
    protocol: str = 'uds'      # uds (UDS-first, then KWP fallback), kwp (KWP first), or auto
    services: list = field(default_factory=list)
    kwp_dtc_req: str = '18 00 FF 00'


@dataclass
class Did:
    ecu: str            # name or '*'
    did: int
    name: str
    type: str
    scale: float = 1.0
    offset: float = 0.0
    unit: str = ''
    sim: str = ''


@dataclass
class KwpId:
    ecu: str
    local_id: int
    name: str
    type: str
    scale: float = 1.0
    offset: float = 0.0
    unit: str = ''
    sim: str = ''


@dataclass
class Field:
    """A value inside a data block: bit = first bit, counted from the most significant
    bit of the first data byte after the echoed identifier (61 ll / 62 hh ll), so
    bit // 8 is the offset in the byte table; bits = length. Flags: le = bytes in
    little-endian order, s = signed (two's complement), unverified = not confirmed
    on a car (e.g. OBDb debug entries). Physical = raw x scale + offset."""
    ecu: str            # name or '*'
    request: bytes      # 21 01 / 22 E0 01
    name: str
    bit: int
    bits: int
    flags: str = ''     # space separated FIELD_FLAGS
    scale: float = 1.0
    offset: float = 0.0
    unit: str = ''
    sim: str = ''

    def flag(self, f):
        return f in self.flags.split()


@dataclass
class Dtc:
    ecu: str
    code: int           # 24 bit: 2 bytes SAE + failure type byte
    text: str
    status: int = None  # sim: reported with this status if set


@dataclass
class Db:
    ecus: list = field(default_factory=list)
    dids: list = field(default_factory=list)
    kwp_ids: list = field(default_factory=list)
    dtcs: list = field(default_factory=list)
    fields: list = field(default_factory=list)
    sources: list = field(default_factory=list)     # "# source: ..." lines (attribution), kept on save

    def ecu(self, name):
        for e in self.ecus:
            if e.name.lower() == name.lower():
                return e
        return None

    def ecu_by_tx(self, tx):
        for e in self.ecus:
            if e.tx == tx:
                return e
        return None

    def did_for(self, ecu, did):
        """ECU specific line first, then '*'."""
        best = None
        for d in self.dids:
            if d.did == did and d.ecu.lower() == ecu.name.lower():
                return d
            if d.did == did and d.ecu == '*':
                best = best or d
        return best

    def kwp_id_for(self, ecu, local_id):
        """ECU-specific local identifier first, then '*'."""
        best = None
        for d in self.kwp_ids:
            if d.local_id == local_id and d.ecu.lower() == ecu.name.lower():
                return d
            if d.local_id == local_id and d.ecu == '*':
                best = best or d
        return best

    def fields_for(self, ecu, request):
        """[field] entries of one block for this ECU (its own and '*'), file order."""
        return [f for f in self.fields if f.request == bytes(request) and f.ecu.lower() in ('*', ecu.name.lower())]

    def dtc_text(self, ecu, code):
        best = None
        for d in self.dtcs:
            if d.code == code and d.ecu.lower() == ecu.name.lower():
                return d.text
            if d.code == code and d.ecu == '*':
                best = best or d.text
            if best is None and d.code >> 8 == code >> 8 and d.code & 0xFF == 0 and d.ecu in ('*', ecu.name):
                best = d.text           # same SAE code, generic failure type
        return best


# ---------------------------------------------------------------- DTC codes

def parse_dtc_code(s):
    """'P0301' -> 0x030100, 'P0301-1C' -> 0x03011C, '030100' -> 0x030100."""
    s = s.strip().upper()
    if len(s) == 6 and all(c in '0123456789ABCDEF' for c in s):
        return int(s, 16)
    ftb = 0
    if '-' in s:
        s, f = s.split('-', 1)
        ftb = int(f, 16)
    if len(s) != 5 or s[0] not in 'PCBU':
        raise DbError(f'bad DTC code {s!r}')
    top = 'PCBU'.index(s[0])
    num = int(s[1:], 16)
    if num > 0x3FFF or ftb > 0xFF:
        raise DbError(f'bad DTC code {s!r}')
    return ((top << 14 | num) << 8) | ftb


def format_dtc_code(code):
    hi = code >> 8
    s = 'PCBU'[hi >> 14] + f'{hi & 0x3FFF:04X}'
    return s if code & 0xFF == 0 else f'{s}-{code & 0xFF:02X}'


# ---------------------------------------------------------------- parser

def _hex(s, what, lineno, maxv=None):
    try:
        v = int(s, 16)
    except ValueError:
        raise DbError(f'line {lineno}: {what} {s!r} is not hex')
    if maxv is not None and v > maxv:
        raise DbError(f'line {lineno}: {what} {s!r} too big')
    return v


def _num(s, dflt, what, lineno):
    if s == '':
        return dflt
    try:
        return float(s)
    except ValueError:
        raise DbError(f'line {lineno}: {what} {s!r} is not a number')


def _hexbytes(s, what, lineno):
    parts = s.split()
    if not parts or any(len(part) != 2 for part in parts):
        raise DbError(f'line {lineno}: {what} must be space-separated hex bytes')
    return bytes(_hex(part, what, lineno, 0xFF) for part in parts)


def parse(text):
    db = Db()
    section = None
    for lineno, raw in enumerate(text.splitlines(), 1):
        if raw.lstrip().lower().startswith('# source:'):
            db.sources.append(raw.lstrip()[len('# source:'):].strip())
            continue
        line = raw.split('#', 1)[0].strip()
        if not line:
            continue
        if line.startswith('[') and line.endswith(']'):
            section = line[1:-1].strip().lower()
            if section not in ('ecu', 'did', 'kwp_id', 'dtc', 'field'):
                raise DbError(f'line {lineno}: unknown section [{section}]')
            continue
        cols = [c.strip() for c in line.split('|')]
        if section == 'ecu':
            cols += [''] * (6 - len(cols))
            if not cols[0]:
                raise DbError(f'line {lineno}: ECU without a name')
            protocol = (cols[3] or 'uds').lower()
            services = [_hex(x, 'service', lineno, 0xFF) for x in cols[4].split()]
            if not services:
                defaults = {'uds': DEFAULT_SERVICES, 'kwp': KWP_DEFAULT_SERVICES,
                            'auto': AUTO_DEFAULT_SERVICES}.get(protocol, DEFAULT_SERVICES)
                services = list(defaults)
            kwp_dtc_req = cols[5] or '18 00 FF 00'
            dtc_req = _hexbytes(kwp_dtc_req, 'KWP DTC request', lineno)
            if not 2 <= len(dtc_req) <= 7 or dtc_req[0] != 0x18:
                raise DbError(f'line {lineno}: KWP DTC request must be 2..7 bytes and start with 18')
            db.ecus.append(Ecu(cols[0], _hex(cols[1], 'tx', lineno, 0x7FF), _hex(cols[2], 'rx', lineno, 0x7FF),
                               protocol, services, dtc_req.hex(' ').upper()))
        elif section == 'did':
            cols += [''] * (8 - len(cols))
            t = cols[3].lower()
            if t not in TYPES:
                raise DbError(f'line {lineno}: unknown type {cols[3]!r} (one of {", ".join(TYPES)})')
            db.dids.append(Did(cols[0] or '*', _hex(cols[1], 'did', lineno, 0xFFFF), cols[2], t,
                               _num(cols[4], 1.0, 'scale', lineno), _num(cols[5], 0.0, 'offset', lineno),
                               cols[6], cols[7]))
        elif section == 'kwp_id':
            cols += [''] * (8 - len(cols))
            t = cols[3].lower()
            if t not in TYPES:
                raise DbError(f'line {lineno}: unknown type {cols[3]!r} (one of {", ".join(TYPES)})')
            db.kwp_ids.append(KwpId(cols[0] or '*', _hex(cols[1], 'local ID', lineno, 0xFF), cols[2], t,
                                    _num(cols[4], 1.0, 'scale', lineno), _num(cols[5], 0.0, 'offset', lineno),
                                    cols[6], cols[7]))
        elif section == 'field':
            cols += [''] * (10 - len(cols))
            db.fields.append(_parse_field(cols, lineno))
        elif section == 'dtc':
            cols += [''] * (4 - len(cols))
            try:
                code = parse_dtc_code(cols[1])
            except DbError as e:
                raise DbError(f'line {lineno}: {e}')
            status = _hex(cols[3], 'status', lineno, 0xFF) if cols[3] else None
            db.dtcs.append(Dtc(cols[0] or '*', code, cols[2], status))
        else:
            raise DbError(f'line {lineno}: entry before the first [section]')
    check(db)
    return db


def _parse_field(cols, lineno):
    """ecu | request | name | bit | bits | flags | scale | offset | unit | sim"""
    req = bytes.fromhex(cols[1]) if all(c in '0123456789abcdefABCDEF ' for c in cols[1]) and \
        len(cols[1].replace(' ', '')) % 2 == 0 else b''
    if not ((len(req) == 2 and req[0] == 0x21) or (len(req) == 3 and req[0] == 0x22)):
        raise DbError(f'line {lineno}: field request must be 21 ll or 22 hh ll, not {cols[1]!r}')
    try:
        bit, bits = int(cols[3]), int(cols[4])
    except ValueError:
        raise DbError(f'line {lineno}: bit and bits must be decimal numbers')
    flags = cols[5].lower().split()
    bad = [f for f in flags if f not in FIELD_FLAGS]
    if bad:
        raise DbError(f'line {lineno}: unknown flag {bad[0]!r} (le, s, unverified)')
    if not 0 <= bit <= 8 * 250 or not 1 <= bits <= 64 or ('le' in flags and bits % 8):
        raise DbError(f'line {lineno}: bit 0..2000, bits 1..64 (multiple of 8 with le)')
    if not cols[2]:
        raise DbError(f'line {lineno}: field without a name')
    return Field(cols[0] or '*', req, cols[2], bit, bits, ' '.join(f for f in FIELD_FLAGS if f in flags),
                 _num(cols[6], 1.0, 'scale', lineno), _num(cols[7], 0.0, 'offset', lineno), cols[8], cols[9])


def check(db):
    names = set()
    for e in db.ecus:
        if e.name.lower() in names:
            raise DbError(f'ECU {e.name!r} twice')
        names.add(e.name.lower())
        if e.protocol not in ('uds', 'kwp', 'auto'):
            raise DbError(f'ECU {e.name!r}: protocol must be uds, kwp or auto')
    for d in db.dids + db.kwp_ids + db.dtcs + db.fields:
        if d.ecu != '*' and d.ecu.lower() not in names:
            raise DbError(f'{type(d).__name__} for unknown ECU {d.ecu!r}')
    for d in db.dids:
        if d.sim and d.type in ('hex',):
            bytes.fromhex(d.sim)


def load(path):
    with open(path, encoding='utf-8') as f:
        return parse(f.read())


# ---------------------------------------------------------------- writing

def _g(x, dflt):
    return '' if x == dflt else f'{x:.10g}'


def _table(rows):
    """rows of columns -> lines with aligned '|' (trailing empty columns dropped)."""
    rows = [list(r) for r in rows]
    for r in rows:
        for c in r:
            if '#' in c or '|' in c or '\n' in c:
                raise DbError(f'"#", "|" and line breaks are not allowed in a value: {c!r}')
    for r in rows:
        while r and r[-1] == '':
            r.pop()
    n = max((len(r) for r in rows), default=0)
    w = [max((len(r[i]) for r in rows if i < len(r)), default=0) for i in range(n)]
    out = []
    for r in rows:
        cells = [c.ljust(w[i]) if i < len(r) - 1 else c for i, c in enumerate(r)]
        out.append(' | '.join(cells).rstrip())
    return out


def dump(db, header=None):
    """Db -> file text in the canonical layout (comments of an edited file are not kept,
    except `header`)."""
    lines = []
    for h in (header or ['OBD_Dash diagnostic database, format: docs/diag_db.md']):
        lines.append(f'# {h}' if h else '#')
    for src in db.sources:
        lines.append(f'# source: {src}')
    lines += ['', '[ecu]', '# name | tx | rx | protocol | services (sim)']
    lines += _table([[e.name, f'{e.tx:03X}', f'{e.rx:03X}', e.protocol,
                      '' if e.services == (KWP_DEFAULT_SERVICES if e.protocol == 'kwp' else
                                           AUTO_DEFAULT_SERVICES if e.protocol == 'auto' else DEFAULT_SERVICES)
                      else ' '.join(f'{x:02X}' for x in e.services),
                      '' if e.kwp_dtc_req == '18 00 FF 00' else e.kwp_dtc_req]
                     for e in db.ecus])
    lines += ['', '[did]', '# ecu | did | name | type | scale | offset | unit | sim']
    lines += _table([[d.ecu, f'{d.did:04X}', d.name, d.type, _g(d.scale, 1.0), _g(d.offset, 0.0), d.unit, d.sim]
                     for d in db.dids])
    lines += ['', '[kwp_id]', '# ecu | local ID | name | type | scale | offset | unit | sim']
    lines += _table([[d.ecu, f'{d.local_id:02X}', d.name, d.type, _g(d.scale, 1.0), _g(d.offset, 0.0), d.unit, d.sim]
                     for d in db.kwp_ids])
    if db.fields:
        lines += ['', '[field]', '# ecu | request | name | bit | bits | flags | scale | offset | unit | sim']
        lines += _table([[f.ecu, f.request.hex(' ').upper(), f.name, str(f.bit), str(f.bits), f.flags,
                          _g(f.scale, 1.0), _g(f.offset, 0.0), f.unit, f.sim] for f in db.fields])
    lines += ['', '[dtc]', '# ecu | code | text | status (sim)']
    lines += _table([[d.ecu, format_dtc_code(d.code), d.text, '' if d.status is None else f'{d.status:02X}']
                     for d in db.dtcs])
    return '\n'.join(lines) + '\n'


# ---------------------------------------------------------------- decoding (dash side)

def decode(did, data):
    """Data bytes of a 62 response -> text."""
    if did.type == 'ascii':
        return data.rstrip(b' \x00\xff').decode('latin-1')
    if did.type == 'hex':
        return data.hex(' ').upper()
    n = TYPES[did.type]
    if len(data) < n:
        return f'(short: {data.hex(" ")})'
    raw = int.from_bytes(data[:n], 'big', signed=did.type.startswith('s'))
    v = raw * did.scale + did.offset
    return f'{v:g} {did.unit}'.strip()


def field_raw(f, data):
    """Raw integer of a field in the data bytes; None if the data is too short."""
    if f.bit + f.bits > 8 * len(data):
        return None
    total = 8 * len(data)
    raw = (int.from_bytes(data, 'big') >> (total - f.bit - f.bits)) & ((1 << f.bits) - 1)
    if f.flag('le'):
        raw = int.from_bytes(raw.to_bytes(f.bits // 8, 'big'), 'little')
    if f.flag('s') and raw >> (f.bits - 1):
        raw -= 1 << f.bits
    return raw


def field_value(f, data):
    """Physical value of a field, None if the data is too short."""
    raw = field_raw(f, data)
    return None if raw is None else raw * f.scale + f.offset


def format_field(f, data):
    v = field_value(f, data)
    if v is None:
        return '(not in this answer)'
    return f'{v:.6g} {f.unit}'.strip()


# ---------------------------------------------------------------- simulator side

def _encode_sim(did, now):
    """sim column -> data bytes, None if the DID has no sim value."""
    s = did.sim
    if not s:
        return None
    if did.type == 'ascii':
        return s.encode('latin-1')
    if did.type == 'hex':
        return bytes.fromhex(s)
    if '..' in s:                       # sweep a..b, one step per second over 20 s, up and down
        a, b = (float(x) for x in s.split('..', 1))
        ph = int(now) % 40
        frac = ph / 20 if ph < 20 else (40 - ph) / 20
        v = a + (b - a) * frac
    else:
        v = float(s)
    raw = round((v - did.offset) / (did.scale or 1))
    n = TYPES[did.type]
    signed = did.type.startswith('s')
    lo, hi = (-(1 << (8 * n - 1)), (1 << (8 * n - 1)) - 1) if signed else (0, (1 << (8 * n)) - 1)
    raw = max(lo, min(hi, raw))
    return raw.to_bytes(n, 'big', signed=signed)


def _sim_value(s, now):
    """sim text -> physical value (a..b sweeps over 40 s), None if empty."""
    if not s:
        return None
    if '..' in s:
        a, b = (float(x) for x in s.split('..', 1))
        ph = int(now) % 40
        frac = ph / 20 if ph < 20 else (40 - ph) / 20
        return a + (b - a) * frac
    return float(s)


def encode_fields(fields, now):
    """Data bytes of a block built from its fields' sim values (others 0)."""
    n = max((f.bit + f.bits + 7) // 8 for f in fields)
    bits = 0
    for f in fields:
        v = _sim_value(f.sim, now)
        if v is None:
            continue
        raw = round((v - f.offset) / (f.scale or 1))
        lo, hi = (-(1 << (f.bits - 1)), (1 << (f.bits - 1)) - 1) if f.flag('s') else (0, (1 << f.bits) - 1)
        raw = max(lo, min(hi, raw)) & ((1 << f.bits) - 1)
        if f.flag('le'):
            raw = int.from_bytes(raw.to_bytes(f.bits // 8, 'big'), 'little')
        shift = 8 * n - f.bit - f.bits
        bits = (bits & ~(((1 << f.bits) - 1) << shift)) | (raw << shift)
    return bits.to_bytes(n, 'big')


S3_TIMEOUT = 5.0   # s without a request: a non-default session falls back to default


class Simulator:
    """Answers requests from the database. Keeps per ECU: the 'cleared' state and
    the diagnostic session (10 xx); a non-default session falls back to the default
    session S3_TIMEOUT s after the last request, like a real ECU. Session changes are
    appended to `events` (text), for a simulator to show."""

    def __init__(self, db, clock=time.time):
        self.db = db
        self.clock = clock
        self.cleared = set()
        self.sessions = {}          # ecu name (lower) -> [session, time of the last request]
        self.events = []

    def session_of(self, ecu):
        """Current session of an ECU (1 default, 3 extended, ...), S3 timeout applied."""
        self._s3(ecu, self.clock())
        return self.sessions.get(ecu.name.lower(), [1, 0])[0]

    def _s3(self, ecu, now):
        s = self.sessions.get(ecu.name.lower())
        if s and s[0] != 1 and now - s[1] > S3_TIMEOUT:
            self.events.append(f'{ecu.name}: no request for {S3_TIMEOUT:g} s, session {s[0]:02X} -> default (01)')
            s[0] = 1

    def respond(self, ecu, req):
        """req: request bytes (service + data). Returns the response bytes;
        None = no answer at all (e.g. 3E 80, suppress positive response)."""
        if not req:
            return None
        now = self.clock()
        self._s3(ecu, now)
        sess = self.sessions.setdefault(ecu.name.lower(), [1, now])
        sess[1] = now                               # every request keeps the session alive
        sid = req[0]
        if sid not in ecu.services:
            return bytes([0x7F, sid, 0x11])
        if sid == 0x3E:
            if len(req) != 2:
                return bytes([0x7F, sid, 0x13])
            return None if req[1] & 0x80 else bytes([0x7E, req[1] & 0x7F])
        if sid == 0x10:
            if len(req) != 2:
                return bytes([0x7F, sid, 0x13])
            if req[1] != sess[0]:
                self.events.append(f'{ecu.name}: session {sess[0]:02X} -> {req[1]:02X}')
            sess[0] = req[1]
            return bytes([0x50, req[1], 0x00, 0x32, 0x01, 0xF4])
        if sid == 0x1A:
            if len(req) != 2:
                return bytes([0x7F, sid, 0x13])
            d = self.db.kwp_id_for(ecu, req[1])
            data = _encode_sim(d, self.clock()) if d else None
            return bytes([0x7F, sid, 0x31]) if data is None else bytes([0x5A, req[1]]) + data
        if sid == 0x21:
            if len(req) != 2:
                return bytes([0x7F, sid, 0x13])
            fields = self.db.fields_for(ecu, req)
            return bytes([0x61, req[1]]) + encode_fields(fields, now) if fields else bytes([0x7F, sid, 0x31])
        if sid == 0x22:
            if len(req) < 3 or len(req) % 2 != 1:
                return bytes([0x7F, sid, 0x13])
            out = bytearray([0x62])
            for i in range(1, len(req), 2):
                did_id = req[i] << 8 | req[i + 1]
                d = self.db.did_for(ecu, did_id)
                data = _encode_sim(d, self.clock()) if d else None
                fields = self.db.fields_for(ecu, bytes([0x22, req[i], req[i + 1]])) if d is None else []
                if fields:
                    data = encode_fields(fields, now)
                if data is None:
                    return bytes([0x7F, sid, 0x31])
                out += bytes([req[i], req[i + 1]]) + data
            return bytes(out)
        if sid == 0x19:
            if len(req) != 3 or req[1] not in (0x01, 0x02):
                return bytes([0x7F, sid, 0x12 if len(req) == 3 else 0x13])
            mask = req[2]
            dtcs = [] if ecu.name.lower() in self.cleared else [
                d for d in self.db.dtcs
                if d.status is not None and d.ecu.lower() in ('*', ecu.name.lower()) and d.status & mask]
            if req[1] == 0x01:
                return bytes([0x59, 0x01, 0xFF, 0x01, len(dtcs) >> 8, len(dtcs) & 0xFF])
            out = bytearray([0x59, 0x02, 0xFF])
            for d in dtcs:
                out += d.code.to_bytes(3, 'big') + bytes([d.status])
            return bytes(out)
        if sid == 0x18:
            if not 2 <= len(req) <= 7:
                return bytes([0x7F, sid, 0x13])
            mask = req[1]
            dtcs = [] if ecu.name.lower() in self.cleared else [
                d for d in self.db.dtcs
                if d.status is not None and d.ecu.lower() in ('*', ecu.name.lower()) and
                (mask == 0 or d.status & mask)]
            dtcs = dtcs[:255]
            out = bytearray([0x58, len(dtcs)])
            for d in dtcs:
                out += (d.code >> 8).to_bytes(2, 'big') + bytes([d.status])
            return bytes(out)
        if sid == 0x14:
            if len(req) not in (3, 4):
                return bytes([0x7F, sid, 0x13])
            self.cleared.add(ecu.name.lower())
            return bytes([0x54])
        return bytes([0x7F, sid, 0x11])


# ---------------------------------------------------------------- command line

def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    try:
        db = load(argv[1])
    except (OSError, DbError, ValueError) as e:
        print(f'{argv[1]}: {e}')
        return 1
    if len(argv) >= 4:
        ecu = db.ecu(argv[2])
        if ecu is None:
            print(f'no ECU {argv[2]!r}')
            return 1
        req = bytes.fromhex(argv[3])
        rsp = Simulator(db).respond(ecu, req)
        print(f'{ecu.tx:03X} {req.hex(" ").upper()}  ->  {ecu.rx:03X} {rsp.hex(" ").upper() if rsp else "(no answer)"}')
        if rsp and rsp[0] == 0x62:
            d = db.did_for(ecu, rsp[1] << 8 | rsp[2])
            if d:
                print(f'  {d.name}: {decode(d, rsp[3:])}')
        if rsp and rsp[0] in (0x61, 0x62):
            hdr = 2 if rsp[0] == 0x61 else 3
            for f in db.fields_for(ecu, req[:hdr]):
                print(f'  {f.name}: {format_field(f, rsp[hdr:])}{"  (unverified)" if f.flag("unverified") else ""}')
        return 0
    print(f'{argv[1]}: OK, {len(db.ecus)} ECUs, {len(db.dids)} DIDs, {len(db.fields)} fields, {len(db.dtcs)} DTC texts '
          f'({sum(d.status is not None for d in db.dtcs)} simulated)')
    for e in db.ecus:
        print(f'  {e.name:<16} tx {e.tx:03X} rx {e.rx:03X} {e.protocol}  services {" ".join(f"{s:02X}" for s in e.services)}')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
