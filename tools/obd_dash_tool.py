#!/usr/bin/env python3
"""OBD_Dash PC tool (roadmap D2): edit the diagnostic database, upload it to the
dash, and try requests through the dash (or the built-in simulator).

    python3 tools/obd_dash_tool.py [database.txt]

Needs only Python 3 with Tk (Linux: package python3-tk). The database format is
docs/diag_db.md; parsing, checking and the simulator are tools/diagdb.py.

Dash connection: the dash's IP (Wi-Fi page) and the PC tool PIN shown on the
dash (Wi-Fi or Diag page). The dash only forwards read requests (3E, 10 01 /
10 03 / 10 81, UDS 22 / 19, KWP 1A / 21 / 18, OBD 01 / 09) and only while OBD
is disconnected on the dash.

Exploring an ECU: Probe tries a range of identifiers (e.g. KWP 21 01..FF) and
lists the ones that answer; Watch repeats one request and shows each data byte
with min / max and how often it changed, so the bytes behind a live value
(rpm, temperature, ...) can be found; [field] entries of that block are decoded
next to it.

Import from OBDb: model (OBDb repo, e.g. Hyundai-i20) + model year + engine type
-> the block definitions as [field] entries (tools/obdb_import.py, CC BY-SA 4.0,
attribution kept in the file).
"""
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import diagdb  # noqa: E402
import obdb_import  # noqa: E402

SETTINGS = os.path.join(os.path.expanduser('~'), '.obd_dash_tool.json')


# ---------------------------------------------------------------- dash connection

class DashError(Exception):
    pass


class Dash:
    def __init__(self, ip, pin):
        self.base = f'http://{ip.strip()}'
        self.pin = pin.strip()

    def _call(self, method, path, body=None, timeout=12):
        r = urllib.request.Request(self.base + path, data=body, method=method)
        try:
            with urllib.request.urlopen(r, timeout=timeout) as f:
                return f.read()
        except urllib.error.HTTPError as e:
            text = e.read().decode('utf-8', 'replace')
            try:
                text = json.loads(text).get('error', text)
            except ValueError:
                pass
            raise DashError(f'{e.code}: {text}')
        except (urllib.error.URLError, OSError) as e:
            raise DashError(f'dash not reachable at {self.base}: {e}')

    def status(self):
        return json.loads(self._call('GET', '/api/status', timeout=4))

    def uds(self, tx, rx, req):
        q = urllib.parse.urlencode({'pin': self.pin, 'tx': f'{tx:03X}', 'rx': f'{rx:03X}', 'req': req.hex().upper()})
        r = json.loads(self._call('POST', '/api/uds?' + q, body=b''))
        return r

    def upload(self, name, data):
        self._call('POST', '/up/diag/' + urllib.parse.quote(name), body=data, timeout=20)


def data_header(req):
    """Answer bytes before the data: positive SID + echoed identifier."""
    return {0x22: 3, 0x21: 2, 0x1A: 2, 0x09: 2}.get(req[0], 1) if req else 1


def byte_table(data):
    """Data bytes, 16 per row with offsets (the offsets a [field] would use)."""
    rows = []
    for i in range(0, len(data), 16):
        chunk = data[i:i + 16]
        txt = ''.join(chr(b) if 32 <= b < 127 else '.' for b in chunk)
        rows.append(f'    {i:02X}: {chunk.hex(" ").upper():<47}  {txt}')
    return rows


def field_lines(db, ecu, request, data):
    """[field] entries of this block, decoded (unverified ones marked '?')."""
    if not db or ecu is None:
        return []
    return [f'    {"?" if f.flag("unverified") else " "} {f.bit // 8:02X}.{f.bit % 8} {f.name}: {diagdb.format_field(f, data)}'
            for f in db.fields_for(ecu, request)]


def describe(db, ecu, req, rsp):
    """Response bytes -> readable lines."""
    if rsp is None:
        return ['(no answer)']
    out = [rsp.hex(' ').upper()]
    if len(rsp) >= 3 and rsp[0] == 0x7F:
        out.append(f'negative answer to {rsp[1]:02X}: NRC {rsp[2]:02X} {NRC.get(rsp[2], "")}')
    elif rsp[0] == 0x62 and len(rsp) >= 3:
        did = rsp[1] << 8 | rsp[2]
        d = db.did_for(ecu, did) if db else None
        if d:
            out.append(f'{did:04X} {d.name}: {diagdb.decode(d, rsp[3:])}')
        else:
            data = rsp[3:]
            txt = ''.join(chr(b) if 32 <= b < 127 else '.' for b in data)
            out.append(f'{did:04X} (not in the database), {len(data)} bytes, text "{txt}"')
            if len(data) > 4:
                out += byte_table(data)
            out += field_lines(db, ecu, bytes([0x22]) + rsp[1:3], data)
    elif rsp[0] == 0x5A and len(rsp) >= 2:
        local_id = rsp[1]
        d = db.kwp_id_for(ecu, local_id) if db else None
        if d:
            out.append(f'{local_id:02X} {d.name}: {diagdb.decode(d, rsp[2:])}')
        else:
            data = rsp[2:]
            txt = ''.join(chr(b) if 32 <= b < 127 else '.' for b in data)
            out.append(f'{local_id:02X} (not in the database), {len(data)} bytes, text "{txt}"')
    elif rsp[0] == 0x61 and len(rsp) >= 2:
        out.append(f'KWP local ID {rsp[1]:02X}: {len(rsp) - 2} data bytes')
        out += byte_table(rsp[2:])
        out += field_lines(db, ecu, bytes([0x21, rsp[1]]), rsp[2:])
    elif rsp[0] == 0x49 and len(rsp) >= 2:
        data = rsp[2:]
        name = {0x02: 'VIN', 0x04: 'calibration ID', 0x06: 'CVN', 0x0A: 'ECU name'}.get(rsp[1], f'info type {rsp[1]:02X}')
        if rsp[1] in (0x02, 0x04, 0x0A) and data:
            txt = ''.join(chr(b) if 32 <= b < 127 else ' ' for b in data[1:]).strip()   # data[0] = item count
            out.append(f'OBD {name}: "{txt}"')
        else:
            out.append(f'OBD {name}: {data.hex(" ").upper()}')
    elif rsp[0] == 0x59 and len(rsp) >= 3 and rsp[1] == 0x02:
        n = (len(rsp) - 3) // 4
        out.append(f'{n} DTC(s)')
        for i in range(n):
            p = rsp[3 + 4 * i: 7 + 4 * i]
            code = int.from_bytes(p[:3], 'big')
            text = db.dtc_text(ecu, code) if db else None
            out.append(f'  {diagdb.format_dtc_code(code)}  status {p[3]:02X}  {text or "(no text)"}')
    elif rsp[0] == 0x58 and len(rsp) >= 2:
        off = 2
        n = rsp[1]
        if len(rsp) == off + n * 3:
            out.append(f'{n} KWP DTC(s)')
            for i in range(n):
                p = rsp[off + 3 * i: off + 3 * i + 3]
                code = int.from_bytes(p[:2], 'big') << 8
                text = db.dtc_text(ecu, code) if db else None
                out.append(f'  {code >> 8:04X}  status {p[2]:02X}  {text or "(no text)"}')
    return out


NRC = {0x10: 'general reject', 0x11: 'service not supported', 0x12: 'sub-function not supported',
       0x13: 'wrong length', 0x22: 'conditions not correct', 0x31: 'request out of range (not supported)',
       0x33: 'security access denied', 0x78: 'response pending', 0x7E: 'not in this session',
       0x7F: 'service not in this session'}


# ---------------------------------------------------------------- edit dialog

class EditDialog(simpledialog.Dialog):
    """fields: list of (label, initial, choices or None)"""

    def __init__(self, parent, title, fields):
        self.fields = fields
        self.result = None
        super().__init__(parent, title)

    def body(self, master):
        self.vars = []
        for i, (label, init, choices) in enumerate(self.fields):
            ttk.Label(master, text=label).grid(row=i, column=0, sticky='w', padx=4, pady=2)
            v = tk.StringVar(value=init)
            if choices:
                w = ttk.Combobox(master, textvariable=v, values=choices, width=40)
            else:
                w = ttk.Entry(master, textvariable=v, width=42)
            w.grid(row=i, column=1, sticky='we', padx=4, pady=2)
            self.vars.append(v)
            if i == 0:
                first = w
        return first

    def apply(self):
        self.result = [v.get().strip() for v in self.vars]


# ---------------------------------------------------------------- main window

class App(tk.Tk):
    def __init__(self, path=None):
        super().__init__()
        self.title('OBD_Dash tool')
        self.geometry('1000x640')
        self.db = diagdb.Db()
        self.path = None
        self.dirty = False
        self.sim = diagdb.Simulator(self.db)
        self.cfg = self._load_cfg()
        self._build()
        if path:
            self.open_file(path)
        self.protocol('WM_DELETE_WINDOW', self.quit_app)

    # ---- settings
    def _load_cfg(self):
        try:
            with open(SETTINGS) as f:
                return json.load(f)
        except (OSError, ValueError):
            return {}

    def _save_cfg(self):
        self.cfg.update(ip=self.ip.get(), last=self.path or '')
        try:
            with open(SETTINGS, 'w') as f:
                json.dump(self.cfg, f)
        except OSError:
            pass

    # ---- layout
    def _build(self):
        bar = ttk.Frame(self)
        bar.pack(fill='x', padx=6, pady=4)
        for text, cmd in (('Open...', self.ask_open), ('Save', self.save), ('Save as...', self.save_as),
                          ('Upload to dash', self.upload), ('Import from OBDb...', self.import_obdb)):
            ttk.Button(bar, text=text, command=cmd).pack(side='left', padx=2)
        ttk.Label(bar, text='   Dash IP').pack(side='left')
        self.ip = tk.StringVar(value=self.cfg.get('ip', '192.168.1.50'))
        ttk.Entry(bar, textvariable=self.ip, width=16).pack(side='left', padx=2)
        ttk.Label(bar, text='PIN').pack(side='left')
        self.pin = tk.StringVar()
        ttk.Entry(bar, textvariable=self.pin, width=6).pack(side='left', padx=2)
        ttk.Button(bar, text='Check', command=self.check_dash).pack(side='left', padx=2)

        self.nb = ttk.Notebook(self)
        self.nb.pack(fill='both', expand=True, padx=6)
        self.tables = {}
        self._table('ecus', 'ECUs', ('name', 'tx', 'rx', 'protocol', 'services (sim)', 'KWP DTC request'))
        self._table('dids', 'DIDs', ('ecu', 'did', 'name', 'type', 'scale', 'offset', 'unit', 'sim'))
        self._table('kwp_ids', 'KWP IDs', ('ecu', 'local ID', 'name', 'type', 'scale', 'offset', 'unit', 'sim'))
        self._table('dtcs', 'DTCs', ('ecu', 'code', 'text', 'status (sim)'))
        self._table('fields', 'Fields', ('ecu', 'request', 'name', 'bit', 'bits', 'flags', 'scale', 'offset',
                                         'unit', 'sim'))
        self._console()

        self.status = tk.StringVar(value='Open a database (e.g. sd/db/diag/generic.txt) or start a new one.')
        ttk.Label(self, textvariable=self.status, relief='sunken', anchor='w').pack(fill='x', side='bottom')

    def _table(self, key, title, cols):
        f = ttk.Frame(self.nb)
        self.nb.add(f, text=title)
        tv = ttk.Treeview(f, columns=cols, show='headings', selectmode='browse')
        for c in cols:
            tv.heading(c, text=c)
            tv.column(c, width=90 if c not in ('name', 'text') else 260, stretch=c in ('name', 'text', 'sim'))
        sb = ttk.Scrollbar(f, orient='vertical', command=tv.yview)
        tv.configure(yscrollcommand=sb.set)
        tv.grid(row=0, column=0, sticky='nsew')
        sb.grid(row=0, column=1, sticky='ns')
        f.rowconfigure(0, weight=1)
        f.columnconfigure(0, weight=1)
        bf = ttk.Frame(f)
        bf.grid(row=1, column=0, sticky='w', pady=4)
        ttk.Button(bf, text='Add', command=lambda: self.edit(key, None)).pack(side='left', padx=2)
        ttk.Button(bf, text='Edit', command=lambda: self.edit(key, self._sel(key))).pack(side='left', padx=2)
        ttk.Button(bf, text='Delete', command=lambda: self.delete(key)).pack(side='left', padx=2)
        tv.bind('<Double-1>', lambda e: self.edit(key, self._sel(key)))
        self.tables[key] = tv

    def _console(self):
        f = ttk.Frame(self.nb)
        self.nb.add(f, text='Console')
        top = ttk.Frame(f)
        top.pack(fill='x', pady=4)
        ttk.Label(top, text='ECU').pack(side='left')
        self.ecu_sel = ttk.Combobox(top, width=22, state='readonly')
        self.ecu_sel.pack(side='left', padx=4)
        ttk.Label(top, text='Request (hex)').pack(side='left')
        self.req = tk.StringVar(value='22 F1 90')
        e = ttk.Entry(top, textvariable=self.req, width=24)
        e.pack(side='left', padx=4)
        e.bind('<Return>', lambda ev: self.send())
        ttk.Button(top, text='Send', command=self.send).pack(side='left', padx=2)
        self.local = tk.BooleanVar(value=False)
        ttk.Checkbutton(top, text='built-in simulator (no dash)', variable=self.local).pack(side='left', padx=8)
        self.add_btn = ttk.Button(top, text='Add this identifier...', command=self.add_seen_did, state='disabled')
        self.add_btn.pack(side='left', padx=2)
        quick = ttk.Frame(f)
        quick.pack(fill='x')
        for text, req in (('Tester present', '3E 00'), ('VIN', '22 F1 90'), ('Part number', '22 F1 87'),
                          ('Software', '22 F1 89'), ('DTCs', '19 02 FF'), ('Extended session', '10 03'),
                          ('KWP session', '10 81'), ('KWP ID 80', '1A 80'),
                          ('KWP DTCs', '18 00 FF 00'), ('KWP data 01', '21 01'),
                          ('OBD VIN', '09 02'), ('CAL ID', '09 04'), ('CVN', '09 06')):
            ttk.Button(quick, text=text, command=lambda r=req: (self.req.set(r), self.send())).pack(side='left', padx=2)
        explore = ttk.Frame(f)
        explore.pack(fill='x', pady=2)
        ttk.Label(explore, text='Probe').pack(side='left')
        self.probe_sel = ttk.Combobox(explore, width=30, state='readonly', values=[p[0] for p in PROBES])
        self.probe_sel.current(0)
        self.probe_sel.pack(side='left', padx=4)
        self.probe_btn = ttk.Button(explore, text='Start probe', command=self.probe)
        self.probe_btn.pack(side='left', padx=2)
        ttk.Button(explore, text='Watch request...', command=self.watch).pack(side='left', padx=12)
        self.probe_job = None
        self.log = tk.Text(f, height=20, font=('monospace', 10))
        self.log.pack(fill='both', expand=True, pady=4)
        self.last_identifier = None

    # ---- database view
    def _rows(self, key):
        if key == 'ecus':
            return [(e.name, f'{e.tx:03X}', f'{e.rx:03X}', e.protocol,
                     ' '.join(f'{s:02X}' for s in e.services), e.kwp_dtc_req)
                    for e in self.db.ecus]
        if key == 'dids':
            return [(d.ecu, f'{d.did:04X}', d.name, d.type, f'{d.scale:g}', f'{d.offset:g}', d.unit, d.sim)
                    for d in self.db.dids]
        if key == 'kwp_ids':
            return [(d.ecu, f'{d.local_id:02X}', d.name, d.type, f'{d.scale:g}', f'{d.offset:g}', d.unit, d.sim)
                    for d in self.db.kwp_ids]
        if key == 'fields':
            return [(f.ecu, f.request.hex(' ').upper(), f.name, f.bit, f.bits, f.flags, f'{f.scale:.10g}',
                     f'{f.offset:.10g}', f.unit, f.sim) for f in self.db.fields]
        return [(d.ecu, diagdb.format_dtc_code(d.code), d.text, '' if d.status is None else f'{d.status:02X}')
                for d in self.db.dtcs]

    def refresh(self):
        for key, tv in self.tables.items():
            tv.delete(*tv.get_children())
            for i, r in enumerate(self._rows(key)):
                tv.insert('', 'end', iid=str(i), values=r)
        names = [e.name for e in self.db.ecus]
        self.ecu_sel['values'] = names
        if names and self.ecu_sel.get() not in names:
            self.ecu_sel.set(names[0])
        self.title(f'OBD_Dash tool - {os.path.basename(self.path) if self.path else "new database"}'
                   f'{" *" if self.dirty else ""}')

    def _sel(self, key):
        s = self.tables[key].selection()
        return int(s[0]) if s else None

    def _list(self, key):
        return _list_of(self.db, key)

    def edit(self, key, idx):
        lst = self._list(key)
        ecus = ['*'] + [e.name for e in self.db.ecus]
        if key == 'ecus':
            e = lst[idx] if idx is not None else diagdb.Ecu('', 0x7E0, 0x7E8)
            fields = [('Name', e.name, None), ('Request ID (tx, hex)', f'{e.tx:03X}', None),
                      ('Answer ID (rx, hex)', f'{e.rx:03X}', None), ('Protocol', e.protocol, ['uds', 'kwp', 'auto']),
                      ('Services (sim)', ' '.join(f'{s:02X}' for s in e.services), None),
                      ('KWP DTC request (hex)', e.kwp_dtc_req, None)]
        elif key == 'dids':
            e = lst[idx] if idx is not None else diagdb.Did('*', 0xF190, '', 'ascii')
            fields = [('ECU', e.ecu, ecus), ('DID (hex)', f'{e.did:04X}', None), ('Name', e.name, None),
                      ('Type', e.type, list(diagdb.TYPES)), ('Scale', f'{e.scale:g}', None),
                      ('Offset', f'{e.offset:g}', None), ('Unit', e.unit, None), ('Sim value', e.sim, None)]
        elif key == 'kwp_ids':
            e = lst[idx] if idx is not None else diagdb.KwpId('*', 0x80, '', 'ascii')
            fields = [('ECU', e.ecu, ecus), ('Local ID (hex, 1 byte)', f'{e.local_id:02X}', None),
                      ('Name', e.name, None), ('Type', e.type, list(diagdb.TYPES)),
                      ('Scale', f'{e.scale:g}', None), ('Offset', f'{e.offset:g}', None),
                      ('Unit', e.unit, None), ('Sim value', e.sim, None)]
        elif key == 'fields':
            e = lst[idx] if idx is not None else diagdb.Field(ecus[1] if len(ecus) > 1 else '*', b'\x21\x01', '', 0, 8)
            fields = [('ECU', e.ecu, ecus), ('Request (21 ll or 22 hh ll)', e.request.hex(' ').upper(), None),
                      ('Name', e.name, None), ('First bit (byte offset x 8 + bit, 0 = MSB)', str(e.bit), None),
                      ('Bits', str(e.bits), None), ('Flags (le, s, unverified)', e.flags, None),
                      ('Scale', f'{e.scale:.10g}', None), ('Offset', f'{e.offset:.10g}', None),
                      ('Unit', e.unit, None), ('Sim value', e.sim, None)]
        else:
            e = lst[idx] if idx is not None else diagdb.Dtc('*', 0x030100, '')
            fields = [('ECU', e.ecu, ecus), ('Code (P0301 / P0301-1C / 030100)', diagdb.format_dtc_code(e.code), None),
                      ('Text', e.text, None), ('Status (sim, hex, empty = text only)',
                                               '' if e.status is None else f'{e.status:02X}', None)]
        d = EditDialog(self, 'Edit' if idx is not None else 'Add', fields)
        if d.result is None:
            return
        try:
            line = ' | '.join(d.result)
            section = {'ecus': 'ecu', 'dids': 'did', 'kwp_ids': 'kwp_id', 'dtcs': 'dtc', 'fields': 'field'}[key]
            # parse the entry the same way as the file, against the current ECUs
            pre = diagdb.dump(diagdb.Db(ecus=[x for x in self.db.ecus if key != 'ecus' or x is not e]))
            new = diagdb.parse(pre + f'[{section}]\n{line}\n')
            item = _list_of(new, key)[-1]
        except diagdb.DbError as ex:
            messagebox.showerror('Not valid', str(ex), parent=self)
            return
        if idx is None:
            lst.append(item)
        else:
            old = lst[idx]
            lst[idx] = item
            if key == 'ecus' and old.name != item.name:        # rename references
                for x in self.db.dids + self.db.kwp_ids + self.db.dtcs + self.db.fields:
                    if x.ecu.lower() == old.name.lower():
                        x.ecu = item.name
        self.changed()

    def delete(self, key):
        idx = self._sel(key)
        if idx is None:
            return
        lst = self._list(key)
        sel = sorted(int(i) for i in self.tables[key].selection())
        if key != 'ecus' and len(sel) > 1:          # several rows: one question, then all
            if messagebox.askyesno('Delete', f'Delete the {len(sel)} selected entries?', parent=self):
                for i in reversed(sel):
                    del lst[i]
                self.changed()
            return
        if key == 'ecus':
            name = lst[idx].name
            used = [x for x in self.db.dids + self.db.kwp_ids + self.db.dtcs + self.db.fields
                    if x.ecu.lower() == name.lower()]
            if used and not messagebox.askyesno('Delete ECU', f'{len(used)} DID / KWP ID / DTC / field entries belong to {name}. '
                                                'Delete them too?', parent=self):
                return
            self.db.dids = [x for x in self.db.dids if x.ecu.lower() != name.lower()]
            self.db.kwp_ids = [x for x in self.db.kwp_ids if x.ecu.lower() != name.lower()]
            self.db.dtcs = [x for x in self.db.dtcs if x.ecu.lower() != name.lower()]
            self.db.fields = [x for x in self.db.fields if x.ecu.lower() != name.lower()]
        del lst[idx]
        self.changed()

    def changed(self):
        self.dirty = True
        self.sim = diagdb.Simulator(self.db)
        self.refresh()

    # ---- files
    def ask_open(self):
        if not self._discard_ok():
            return
        p = filedialog.askopenfilename(filetypes=[('Diagnostic database', '*.txt'), ('All files', '*')],
                                       initialdir=os.path.dirname(self.path or self.cfg.get('last') or '.'))
        if p:
            self.open_file(p)

    def open_file(self, p):
        try:
            self.db = diagdb.load(p)
        except (OSError, diagdb.DbError, ValueError) as e:
            messagebox.showerror('Open', f'{p}:\n{e}', parent=self)
            return
        self.path = p
        self.dirty = False
        self.sim = diagdb.Simulator(self.db)
        self.refresh()
        self.status.set(f'{p}: {len(self.db.ecus)} ECUs, {len(self.db.dids)} DIDs, {len(self.db.dtcs)} DTC texts. '
                        'Saving rewrites the file in the standard layout (comments are not kept).')
        self._save_cfg()

    def save(self):
        if not self.path:
            return self.save_as()
        try:
            text = diagdb.dump(self.db, header=[f'OBD_Dash diagnostic database {os.path.basename(self.path)}',
                                                'format: docs/diag_db.md, written by tools/obd_dash_tool.py'])
            diagdb.parse(text)                                  # must read back
            with open(self.path, 'w', encoding='utf-8') as f:
                f.write(text)
        except (OSError, diagdb.DbError) as e:
            messagebox.showerror('Save', str(e), parent=self)
            return False
        self.dirty = False
        self.refresh()
        self.status.set(f'saved {self.path}')
        self._save_cfg()
        return True

    def save_as(self):
        p = filedialog.asksaveasfilename(defaultextension='.txt', filetypes=[('Diagnostic database', '*.txt')])
        if not p:
            return False
        self.path = p
        return self.save()

    def _discard_ok(self):
        return not self.dirty or messagebox.askyesno('Unsaved changes', 'Discard the unsaved changes?', parent=self)

    def upload(self):
        if not self.path or (self.dirty and not self.save()):
            messagebox.showinfo('Upload', 'Save the database first.', parent=self)
            return
        name = os.path.basename(self.path)
        try:
            with open(self.path, 'rb') as f:
                Dash(self.ip.get(), self.pin.get()).upload(name, f.read())
        except (OSError, DashError) as e:
            messagebox.showerror('Upload', str(e), parent=self)
            return
        self._save_cfg()
        self.status.set(f'uploaded {name} to the dash (db/diag/). On the dash: open the Diag page again to load it.')

    def import_obdb(self):
        ImportDialog(self)

    def check_dash(self):
        try:
            st = Dash(self.ip.get(), self.pin.get()).status()
        except DashError as e:
            self.status.set(str(e))
            return
        self._save_cfg()
        sess = st.get('session')
        self.status.set(f'dash reachable: OBD {st.get("obd")}{", API LOCKED (restart the dash)" if st.get("locked") else ""}'
                        f'{", session " + sess + " kept open by the dash (10 01 ends it)" if sess else ""}'
                        f'{"" if st.get("obd") == "idle" else " - disconnect OBD on the dash to use the console"}')

    # ---- console
    def _say(self, text):
        self.log.insert('end', text + '\n')
        self.log.see('end')

    def send(self):
        ecu = self.db.ecu(self.ecu_sel.get()) if self.ecu_sel.get() else None
        if ecu is None:
            messagebox.showinfo('Console', 'Add an ECU first (ECUs tab), or open a database.', parent=self)
            return
        try:
            req = bytes.fromhex(self.req.get())
        except ValueError:
            messagebox.showerror('Console', 'Request: hex bytes, e.g. 22 F1 90', parent=self)
            return
        if not req:
            return
        self._say(f'> {ecu.name} {ecu.tx:03X}: {req.hex(" ").upper()}' + ('   (built-in simulator)' if self.local.get() else ''))
        rsp, err = self._request(ecu, req)
        if err:
            self._say(f'  {err}')
            self.add_btn.configure(state='disabled')
            return
        for line in describe(self.db, ecu, req, rsp):
            self._say('  ' + line)
        if rsp and rsp[0] == 0x50 and len(rsp) >= 2:
            self._say('  session open: ' + ('the dash keeps it alive (tester present every 2 s) until 10 01'
                                           if not self.local.get() else 'built-in simulator: expires 5 s after the last request')
                      if rsp[1] != 0x01 else '  back in the default session')
        if self.local.get():
            for ev in self.sim.events:
                self._say('  [simulator] ' + ev)
            self.sim.events.clear()
        self.last_identifier = None
        if rsp and rsp[0] == 0x62 and len(rsp) >= 3:
            self.last_identifier = ('uds', ecu, rsp[1] << 8 | rsp[2], rsp[3:])
        elif rsp and rsp[0] == 0x5A and len(rsp) >= 2:
            self.last_identifier = ('kwp', ecu, rsp[1], rsp[2:])
        self.add_btn.configure(state='normal' if self.last_identifier else 'disabled')

    def _request(self, ecu, req):
        """One request -> (answer bytes or None for no answer, error text or None).
        A negative answer comes back as 7F sid nrc."""
        if self.local.get():
            return self.sim.respond(ecu, req), None
        try:
            r = Dash(self.ip.get(), self.pin.get()).uds(ecu.tx, ecu.rx, req)
        except DashError as e:
            return None, str(e)
        if r.get('state') == 'done':
            return bytes.fromhex(r.get('data', '')), None
        if r.get('state') == 'negative':
            return bytes([0x7F, req[0], int(r.get('nrc', '0'), 16)]), None
        if r.get('state') == 'timeout':
            return None, None
        return None, f'{r.get("state")} {r.get("error", "")}'.rstrip()

    def _console_ecu(self, what):
        ecu = self.db.ecu(self.ecu_sel.get()) if self.ecu_sel.get() else None
        if ecu is None:
            messagebox.showinfo(what, 'Choose an ECU first (add one on the ECUs tab, or open a database).', parent=self)
        return ecu

    # ---- probe: which identifiers of a range answer
    def probe(self):
        if self.probe_job:
            self.probe_job['stop'] = True
            return
        ecu = self._console_ecu('Probe')
        if ecu is None:
            return
        name, prefix, first, last, width = PROBES[self.probe_sel.current()]
        self.probe_job = job = dict(ecu=ecu, prefix=prefix, width=width, ids=list(range(first, last + 1)),
                                    pos=0, found=[], refused={}, silent=0, stop=False, unsupported=0)
        self.probe_btn.configure(text='Stop probe')
        self._say(f'> probe {ecu.name}: {name} ({len(job["ids"])} requests)' +
                  ('   (built-in simulator)' if self.local.get() else ''))
        self.after(1, self._probe_step)

    def _probe_step(self):
        job = self.probe_job
        if job['stop'] or job['pos'] >= len(job['ids']):
            self._probe_done()
            return
        ident = job['ids'][job['pos']]
        job['pos'] += 1
        req = job['prefix'] + ident.to_bytes(job['width'], 'big')
        rsp, err = self._request(job['ecu'], req)
        if err:
            self._say(f'  {req.hex(" ").upper()}: {err} - probe stopped')
            self._probe_done()
            return
        if rsp is None:
            job['silent'] += 1
        elif rsp[0] == 0x7F and len(rsp) >= 3:
            job['refused'][rsp[2]] = job['refused'].get(rsp[2], 0) + 1
            if rsp[2] == 0x11:
                job['unsupported'] += 1
                if job['unsupported'] >= 3 and not job['found']:
                    self._say(f'  service {req[0]:02X} not supported by {job["ecu"].name} - probe stopped')
                    self._probe_done()
                    return
        else:
            data = rsp[data_header(req):]
            job['found'].append((req, len(data)))
            self._say(f'  {req.hex(" ").upper()}: {len(data)} data bytes  {data[:16].hex(" ").upper()}'
                      f'{" ..." if len(data) > 16 else ""}')
        if job['pos'] % 32 == 0:
            self.status.set(f'probe: {job["pos"]} / {len(job["ids"])}, {len(job["found"])} answered')
        self.after(5, self._probe_step)

    def _probe_done(self):
        job = self.probe_job
        self.probe_job = None
        self.probe_btn.configure(text='Start probe')
        refused = ', '.join(f'NRC {k:02X} {NRC.get(k, "")} x{v}' for k, v in sorted(job['refused'].items()))
        self._say(f'  probe done: {job["pos"]} asked, {len(job["found"])} answered'
                  f'{", " + str(job["silent"]) + " no answer" if job["silent"] else ""}'
                  f'{"; refused: " + refused if refused else ""}')
        if job['found']:
            self._say('  answering: ' + ', '.join(r.hex(' ').upper() for r, _ in job['found']))
        self.status.set('probe finished')

    # ---- watch: repeat one request, show which bytes change
    def watch(self):
        ecu = self._console_ecu('Watch')
        if ecu is None:
            return
        try:
            req = bytes.fromhex(self.req.get())
        except ValueError:
            req = b''
        if not req:
            messagebox.showerror('Watch', 'Type the request first (e.g. 21 01) in the Request field.', parent=self)
            return
        WatchWindow(self, ecu, req)

    def add_seen_did(self):
        if not self.last_identifier:
            return
        protocol, ecu, identifier, data = self.last_identifier
        printable = data and all(32 <= b < 127 or b in (0, 0xFF) for b in data)
        typ = 'ascii' if printable else {1: 'u8', 2: 'u16', 4: 'u32'}.get(len(data), 'hex')
        sim = data.rstrip(b' \x00\xff').decode('latin-1') if printable else (
            str(int.from_bytes(data, 'big')) if typ != 'hex' else data.hex(' ').upper())
        if protocol == 'kwp':
            self.nb.select(2)
            existing = self.db.kwp_id_for(ecu, identifier)
            if existing and existing.ecu.lower() == ecu.name.lower():
                messagebox.showinfo('Add KWP ID', f'{identifier:02X} is already in the database for {ecu.name}.', parent=self)
                return
            self.db.kwp_ids.append(diagdb.KwpId(ecu.name, identifier, f'KWP ID {identifier:02X}', typ, sim=sim))
            self.changed()
            self.edit('kwp_ids', len(self.db.kwp_ids) - 1)
        else:
            self.nb.select(1)
            existing = self.db.did_for(ecu, identifier)
            if existing and existing.ecu.lower() == ecu.name.lower():
                messagebox.showinfo('Add DID', f'{identifier:04X} is already in the database for {ecu.name}.', parent=self)
                return
            self.db.dids.append(diagdb.Did(ecu.name, identifier, f'DID {identifier:04X}', typ, sim=sim))
            self.changed()
            self.edit('dids', len(self.db.dids) - 1)

    def quit_app(self):
        if self._discard_ok():
            self._save_cfg()
            self.destroy()


# name, request prefix, first id, last id, id bytes
PROBES = (
    ('KWP 21 01..FE (live data blocks)', b'\x21', 0x01, 0xFE, 1),
    ('KWP 1A 80..9F (identification)', b'\x1A', 0x80, 0x9F, 1),
    ('UDS 22 0100..01FF (Hyundai/Kia live)', b'\x22', 0x0100, 0x01FF, 2),
    ('UDS 22 F180..F1FF (identification)', b'\x22', 0xF180, 0xF1FF, 2),
    ('UDS 22 F400..F4FF (OBD PIDs over UDS)', b'\x22', 0xF400, 0xF4FF, 2),
    ('OBD 09 00..0A (vehicle information)', b'\x09', 0x00, 0x0A, 1),
)


class WatchWindow(tk.Toplevel):
    """Repeats one request and shows every data byte: value, min, max, number of
    changes. Rows that changed in the last answer are orange, rows that changed
    before light blue: rev the engine, warm it up, and see which bytes follow."""

    PERIODS = ('0.2 s', '0.5 s', '1 s', '2 s')

    def __init__(self, app, ecu, req):
        super().__init__(app)
        self.app, self.ecu, self.req = app, ecu, req
        self.title(f'Watch {ecu.name}: {req.hex(" ").upper()}')
        self.geometry('640x620')
        top = ttk.Frame(self)
        top.pack(fill='x', padx=6, pady=4)
        self.run_btn = ttk.Button(top, text='Pause', command=self.toggle)
        self.run_btn.pack(side='left', padx=2)
        ttk.Button(top, text='Reset min / max', command=self.reset).pack(side='left', padx=2)
        ttk.Label(top, text='  every').pack(side='left')
        self.period = ttk.Combobox(top, width=6, state='readonly', values=self.PERIODS)
        self.period.current(1)
        self.period.pack(side='left', padx=2)
        self.info = tk.StringVar()
        ttk.Label(self, textvariable=self.info, anchor='w').pack(fill='x', padx=6)
        self.text = tk.Text(self, font=('monospace', 10))
        self.text.pack(fill='both', expand=True, padx=6, pady=4)
        self.text.tag_configure('now', background='#ffc070')
        self.text.tag_configure('before', background='#c8e4ff')
        self.running = True
        self.reset()
        self.protocol('WM_DELETE_WINDOW', self.close)
        self.after(1, self.step)

    def reset(self):
        self.prev = None
        self.lo, self.hi, self.changes = [], [], []
        self.count = self.missed = 0

    def toggle(self):
        self.running = not self.running
        self.run_btn.configure(text='Pause' if self.running else 'Run')

    def close(self):
        self.running = False
        self.destroy()

    def step(self):
        if not self.winfo_exists():
            return
        period = int(float(self.period.get().split()[0]) * 1000)
        if self.running:
            rsp, err = self.app._request(self.ecu, self.req)
            ok = rsp is not None and not err and rsp[0] == (self.req[0] + 0x40) & 0xFF
            if ok:
                self.show(rsp[data_header(self.req):])
            else:
                self.missed += 1
                why = err or ('no answer' if rsp is None else describe(None, self.ecu, self.req, rsp)[-1])
                self.info.set(f'{self.count} answers, {self.missed} failed - last: {why}')
        self.after(period, self.step)

    def show(self, data):
        n = len(data)
        if self.prev is None or len(self.prev) != n:
            self.lo, self.hi, self.changes = list(data), list(data), [0] * n
            self.prev = bytes(data)
        now = [data[i] != self.prev[i] for i in range(n)]
        for i in range(n):
            self.lo[i] = min(self.lo[i], data[i])
            self.hi[i] = max(self.hi[i], data[i])
            self.changes[i] += now[i]
        self.prev = bytes(data)
        self.count += 1
        y = self.text.yview()
        self.text.delete('1.0', 'end')
        self.text.insert('end', 'byte  hex  dec   min  max  changes   u16 (this+next)\n')
        for i in range(n):
            u16 = f'{data[i] << 8 | data[i + 1]:5d}' if i + 1 < n else ''
            line = f' {i:02X}   {data[i]:02X}  {data[i]:3d}   {self.lo[i]:3d}  {self.hi[i]:3d}  {self.changes[i]:6d}   {u16}\n'
            tag = 'now' if now[i] else 'before' if self.changes[i] else ()
            self.text.insert('end', line, tag)
        fl = field_lines(self.app.db, self.ecu, self.req[:data_header(self.req)], data) \
            if self.req[0] in (0x21, 0x22) else []
        if fl:
            self.text.insert('end', '\nfields from the database (byte.bit, ? = unverified):\n')
            for line in fl:
                self.text.insert('end', line.strip() + '\n')
        self.text.yview_moveto(y[0])
        moving = sum(1 for c in self.changes if c)
        self.info.set(f'{self.count} answers, {self.missed} failed, {n} data bytes, {moving} changing'
                      f' (orange = changed now, blue = changed before)')


class ImportDialog(tk.Toplevel):
    """Import from OBDb: model repo + year + engine profile -> a tree of blocks and
    signals (preselected by the profile) -> chosen ones become [field] entries."""

    def __init__(self, app):
        super().__init__(app)
        self.app = app
        self.title('Import from OBDb')
        self.geometry('900x640')
        top = ttk.Frame(self)
        top.pack(fill='x', padx=6, pady=4)
        ttk.Label(top, text='Model').pack(side='left')
        self.model = ttk.Combobox(top, width=28)
        self.model.set(app.cfg.get('obdb_model', 'Hyundai-i20'))
        self.model.pack(side='left', padx=4)
        ttk.Button(top, text='Model list', command=self.load_models).pack(side='left', padx=2)
        ttk.Label(top, text='  Year').pack(side='left')
        self.year = tk.StringVar(value=str(app.cfg.get('obdb_year', 2012)))
        ttk.Spinbox(top, from_=1996, to=2035, width=6, textvariable=self.year).pack(side='left', padx=4)
        ttk.Label(top, text='  Engine').pack(side='left')
        self.profile = ttk.Combobox(top, width=34, state='readonly', values=list(obdb_import.PROFILES))
        self.profile.set(app.cfg.get('obdb_profile', list(obdb_import.PROFILES)[0]))
        self.profile.pack(side='left', padx=4)
        ttk.Button(top, text='Load', command=self.load).pack(side='left', padx=6)
        self.info = tk.StringVar(value='Choose the model (OBDb repo name, Make-Model), the model year and the '
                                       'engine type, then Load.')
        ttk.Label(self, textvariable=self.info, anchor='w', wraplength=880).pack(fill='x', padx=6)
        tf = ttk.Frame(self)
        tf.pack(fill='both', expand=True, padx=6, pady=4)
        self.tree = ttk.Treeview(tf, columns=('bits', 'unit', 'note'), selectmode='extended')
        self.tree.heading('#0', text='block / signal (selected = imported)')
        for c, w in (('bits', 110), ('unit', 70), ('note', 160)):
            self.tree.heading(c, text=c)
            self.tree.column(c, width=w, stretch=False)
        self.tree.column('#0', width=520)
        sb = ttk.Scrollbar(tf, orient='vertical', command=self.tree.yview)
        self.tree.configure(yscrollcommand=sb.set)
        self.tree.pack(side='left', fill='both', expand=True)
        sb.pack(side='right', fill='y')
        self.tree.bind('<<TreeviewSelect>>', lambda e: self._count())
        bf = ttk.Frame(self)
        bf.pack(fill='x', padx=6, pady=4)
        ttk.Button(bf, text='Select all', command=lambda: self._select(lambda b, s: True)).pack(side='left', padx=2)
        ttk.Button(bf, text='Select by engine', command=lambda: self._select(self._keep_profile)).pack(side='left', padx=2)
        ttk.Button(bf, text='Select none', command=lambda: self._select(lambda b, s: False)).pack(side='left', padx=2)
        self.count = tk.StringVar()
        ttk.Label(bf, textvariable=self.count).pack(side='left', padx=12)
        ttk.Button(bf, text='Import selected', command=self.do_import).pack(side='right', padx=2)
        ttk.Label(self, text='OBDb data: CC BY-SA 4.0. The attribution goes into the file ("# source:"); '
                             'a file with imported entries stays under CC BY-SA 4.0.',
                  foreground='#666').pack(fill='x', padx=6, pady=2)
        self.blocks = []
        self.items = {}             # tree item id -> (block, signal)

    def load_models(self):
        try:
            models = obdb_import.list_models()
        except obdb_import.ObdbError as e:
            messagebox.showerror('OBDb', str(e), parent=self)
            return
        self.model['values'] = models
        typed = self.model.get().lower().split('-')[0]
        match = [m for m in models if m.lower().startswith(typed)]
        self.info.set(f'{len(models)} models in OBDb' + (f', {len(match)} starting with "{typed}": '
                      + ', '.join(match[:40]) if typed and match else ''))

    def _keep_profile(self, b, s):
        return not obdb_import.skipped_by_profile(s, self.profile.get())

    def load(self):
        repo = self.model.get().strip()
        try:
            year = int(self.year.get())
            self.blocks = obdb_import.blocks(obdb_import.fetch(repo), year)
        except ValueError:
            messagebox.showerror('OBDb', 'Year: a number, e.g. 2012', parent=self)
            return
        except obdb_import.ObdbError as e:
            messagebox.showerror('OBDb', str(e), parent=self)
            return
        self.tree.delete(*self.tree.get_children())
        self.items = {}
        for b in self.blocks:
            e = self.app.db.ecu_by_tx(b.tx)
            name = e.name if e else obdb_import.ECU_NAMES.get(b.tx, f'ECU {b.tx:03X}') + ' (new)'
            parent = self.tree.insert('', 'end', text=f'{b.title()}   {name}'
                                      f'{"   unverified" if b.unverified else ""}', open=False,
                                      values=(f'{len(b.signals)} signals', '', ''))
            for s in b.signals:
                iid = self.tree.insert(parent, 'end', text=s.name,
                                       values=(f'{s.bit // 8:02X}.{s.bit % 8} / {s.bits}', s.unit, s.note))
                self.items[iid] = (b, s)
        unv = sum(b.unverified for b in self.blocks)
        self.info.set(f'{repo} {year}: {len(self.blocks)} blocks (KWP 21 / UDS 22), {unv} unverified for this year. '
                      f'Open a block to see its signals; Ctrl/Shift-click to change the selection.')
        self.app.cfg.update(obdb_model=repo, obdb_year=year, obdb_profile=self.profile.get())
        self._select(self._keep_profile)

    def _select(self, keep):
        self.tree.selection_set([iid for iid, (b, s) in self.items.items() if keep(b, s)])
        self._count()

    def _count(self):
        n = sum(1 for i in self.tree.selection() if i in self.items)
        self.count.set(f'{n} of {len(self.items)} signals selected')

    def do_import(self):
        chosen = {id(self.items[i][1]) for i in self.tree.selection() if i in self.items}
        if not chosen:
            messagebox.showinfo('Import', 'Nothing selected.', parent=self)
            return
        try:
            report = obdb_import.merge(self.app.db, self.model.get().strip(), int(self.year.get()), self.blocks,
                                       lambda b, s: id(s) in chosen)
        except diagdb.DbError as e:
            messagebox.showerror('Import', str(e), parent=self)
            return
        self.app.changed()
        self.app._save_cfg()
        messagebox.showinfo('Imported', '\n'.join(report) + '\n\nSave the database and upload it to the dash.',
                            parent=self)
        self.destroy()


def _list_of(db, key):
    return {'ecus': db.ecus, 'dids': db.dids, 'kwp_ids': db.kwp_ids, 'dtcs': db.dtcs, 'fields': db.fields}[key]


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else None
    App(path).mainloop()


if __name__ == '__main__':
    main()
