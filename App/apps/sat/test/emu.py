#!/usr/bin/env python3
"""The built Sat app in the screenshot emulator (../../app_screenshot.py, the K10 firmware's own
drawing code): a pass as the firmware keeps it (sat_pass.h), the clock run through AOS, the pass and LOS,
with and without a phone that tunes; checks what is tuned, heard and sent.    python emu.py [directory for screenshots]"""
import os, struct, sys
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True
sys.path[:0] = [os.path.join(HERE, "../.."), os.path.join(ROOT, "tools")]
import app_screenshot as sc
_fields = sc.api_fields; sc.api_fields = lambda: [f for f in _fields() if f[0] != "endif"]   # the K10 part of the table
import k10_sat as ks
OUT = sys.argv[1] if len(sys.argv) > 1 else None
T0 = 1800000000; bad = 0; LIST = 0x321000
import re; WIN = 0x20000280 + 0x1000 - int(re.search(r"^LEAF_WIN_SIZE=(0x\w+)", open(os.path.join(HERE, "../build.sh")).read(), re.M)[1], 16)
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)

def store(p): return (struct.pack("<I", ks.MAGIC) + p if p else b"").ljust(ks.BYTES, b"\xff")
class Sat(sc.Emu):
    def __init__(self, page, start, seconds, keys=(), shots=(), sql=True, clock=True, tx_state=0, phone=(), taken=()):
        self.start, self.clock, self.txs = start, clock, tx_state
        self.tunes, self.path, self.tx, self.up, self.sound = [], [], None, [], False
        self.phone, self.byphone, self.vfo = list(phone), False, (145_000_000, 145_000_000)     # (s, page | (rx, tx))
        self.satpage, self.af, self.afs = store(page), 0, 0
        self.list = b"".join(store(p) for p in taken).ljust(8 * ks.BYTES, b"\xff")      # sat_list.h
        shots = [(n, t * 1000.) for n, t in shots] or [("end", seconds * 1000.)]
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"),
                         dict(shots=shots, rssi=lambda *a: -95, keys=[(t * 1000., sc.KEYS[k], d * 1000.) for t, k, d in keys]))
        self.t_end = seconds * 1000. + 50; self.open = sql
        self.leaves = [open(os.path.join(HERE, "..", f"leaf{i}.bin"), "rb").read() for i in range(3)]; self.leaf = None
        self.LIM = 0; self.said = []
    def tick(self, ms):                       # run to t_end, not to the last screenshot
        end, self.T = self.T, self.T + ms
        while self.shots and self.T >= self.shots[0][1]:
            label, t = self.shots.pop(0); self.taken.append((label, t, [r[:] for r in self.lcd.rows()]))
        while self.phone and self.T >= self.phone[0][0] * 1000:
            x = self.phone.pop(0)[1]
            if x is None or isinstance(x, bytes): self.satpage = store(x)
            else: self.vfo, self.byphone = x, True
        if self.T >= self.t_end: self.u.emu_stop()
    def utc(self): return self.start + int(self.T / 1000) if self.clock else 0
    def on_stub(self, u, addr, size, data):
        n = self.stubs.get(addr)
        if n == "asset_read": o, l = self.r(0), self.r(2); self.said.append(self.assets[o:o + l].split(b"\0")[0].decode())
        if n == "k10_aprs": u.mem_write(self.r(1), struct.pack("<II", self.utc(), 8 * 3600)); self.ret(self.clock)
        elif n == "leaf_load":
            i = self.r(0)
            if i != self.leaf: u.mem_write(WIN, self.leaves[i]); u.ctl_remove_cache(WIN, WIN + 0x800); self.leaf = i; self.tick(2)
            self.ret(1)
        elif n == "k10_tune":
            rx, tx, tone, am, op = struct.unpack("<IIHBB", bytes(u.mem_read(self.r(0), 12))); self.ret(1)
            if rx:
                self.byphone = self.byphone and op           # as app_k10_tune
                self.tunes.append((self.utc(), rx, tx, tone, am, op))
                if not self.byphone: self.vfo = (rx, tx)
            else: self.hello = True
        elif n in ("rx_freq", "tx_freq"): self.ret(self.vfo[n == "tx_freq"] // 10)
        elif n == "sys_storage_read" and self.r(0) == ks.BASE: u.mem_write(self.r(1), self.satpage[:self.r(2)]); self.ret(0)
        elif n == "sys_storage_read" and 0 <= self.r(0) - LIST < 8 * ks.BYTES: o = self.r(0) - LIST; u.mem_write(self.r(1), self.list[o:o + self.r(2)]); self.ret(0)
        elif n == "audio_path": self.sound = bool(self.r(0)); self.path.append((self.T, self.sound))
        elif n == "tx_state": self.ret(self.txs)
        elif n == "tx_set_params": self.tx = self.T; self.up.append([self.utc(), self.vfo[1], self.sound]); self.tick(20)
        elif n == "tx_end": self.up.append([self.utc(), "end", round(self.T - self.tx)]); self.tx = None
        elif n == "bk_read" and self.r(0) == 0x47: self.ret(0x6042 | self.af << 8)
        elif n == "set_af": self.af = self.r(0) & 15; self.afs += 1
        elif n == "bk_read" and self.r(0) == 0x0C: self.ret(2 if self.open else 0)
        elif n == "bk_write" and self.r(0) == 0x39:
            super().on_stub(u, addr, size, data); self.up.append([self.utc(), self.tuned() * 10, self.tx is not None])
        else: super().on_stub(u, addr, size, data)
    def shot(self):
        for l, t, rows in self.taken:
            if OUT: sc.png(rows, os.path.join(OUT, f"sat-{l}.png"), scale=5)
        return self

os.makedirs(OUT, exist_ok=True) if OUT else None
aos, geo, demo = ks.demo(T0 - 120)             # AOS = T0, 600 s, R 437.800, T 145.990
want = lambda i: 437_800_000 * (1 - geo[i][2] / ks.C)
up = lambda i: 145_990_000 * (1 + geo[i][2] / ks.C)
rx_only = ks.page("LISTEN", T0, geo, 145.8)

e = Sat(demo, T0 - 754, 30, shots=[("aos", 20)]).run().shot()
check(e.hello and e.tunes and all(t[1:3] == (437_800_000, 145_990_000) for t in e.tunes) and not e.sound and not any(t[5] for t in e.tunes), "long before AOS: the nominal frequency, silent, nothing to the phone")
e = Sat(demo, T0 - 65, 100, shots=[("start", 64)]).run()
check(e.sound and 34000 < next(t for t, s in e.path if s) < 36500 and all(x[5] for x in e.tunes if x[0] >= T0 - 29) and not any(x[5] for x in e.tunes if x[0] < T0 - 31), "heard from 30 s before AOS, on the phone too")
worst = 0
for t in range(0, 600, 75):
    e = Sat(demo, T0 + t, 22).run(); worst = max([worst] + [abs(x[1] - want(x[0] - T0)) for x in e.tunes if x[0] - T0 < 600]); assert e.tunes
check(worst < 700, f"without a phone: the Doppler from the distances, {worst:.0f} Hz off at worst through the whole pass")
e = Sat(demo, T0 + 285, 30, shots=[("pass", 6), ("tx", 14)], keys=[(10, "PTT", 8)]).run().shot()
s = [x for x in e.up if x[1] != "end"]; end = [x for x in e.up if x[1] == "end"]
check(len(end) == 1 and 7900 <= end[0][2] <= 8200 and s[0][2] is False, "PTT: sends while held, speaker off")
check(len(s) >= 8 and all(abs(x[1] - up(x[0] - T0)) < 250 for x in s), "the uplink follows its Doppler, on the way up and while talking")
check(e.sound and e.tunes[-1][0] >= T0 + 313, "receiving again afterwards")
# the phone tunes: the voice transponder chosen on it, for a page that says receive only
v = lambda i: (round(437_550_000 * (1 - geo[i][2] / ks.C)) // 10 * 10, round(145_990_000 * (1 + geo[i][2] / ks.C)) // 10 * 10)
ph = [(1 + k, v(101 + k)) for k in range(0, 20, 3)]
e = Sat(rx_only, T0 + 100, 24, phone=ph, keys=[(9, "PTT", 6)], shots=[("phone", 6)]).run().shot()
s = [x for x in e.up if x[1] != "end"]
check(e.byphone and e.sound and len(s) >= 6 and all(abs(x[1] - v(x[0] - T0)[1]) < 120 for x in s), "the phone tunes, another transponder: heard, PTT on its uplink, Doppler while talking")
e = Sat(demo, T0 + 100, 12).run(); check(e.afs == 1 and e.af == 1 and e.sound, "the audio path is set once, not every second")
e = Sat(demo, T0 + 100, 10, phone=[(1, (145_800_000, 145_800_000))], keys=[(4, "PTT", 1)]).run(); check(not e.up and e.sound, "a receive-only one chosen on the phone: PTT refused")
e = Sat(demo, T0 + 100, 8, keys=[(3, "3", .3)], shots=[("mute", 5)]).run().shot(); check(not e.sound and e.tunes[-1][5], "3 mutes the speaker, the phone goes on receiving")
e = Sat(rx_only, T0 + 100, 6, keys=[(3, "PTT", 1)], shots=[("locked", 4)]).run().shot(); check(not e.up and e.sound, "receive only: PTT refused, audio goes on")
e = Sat(demo, T0 + 100, 6, keys=[(3, "PTT", 1)], tx_state=1).run(); check(not e.up, "TX lock refuses PTT")
why = lambda *a, **k: [s for s in dict.fromkeys(Sat(*a, keys=[(3, "PTT", 1)], shots=[(k.pop("shot", "why"), 4)], **k).run().shot().said) if s in ("NOT IN PASS", "NOT TUNED", "NO UPLINK", "TX LOCKED", "BAT LOW", "VOLT HIGH")]
got = [why(demo, T0 - 500, 6), why(None, T0 + 100, 6), why(rx_only, T0 + 100, 6)] + [why(demo, T0 + 100, 6, tx_state=t, shot=f"why{t}") for t in (1, 2, 3, 0)]
check(got == [["NOT IN PASS"]] * 2 + [["NO UPLINK"], ["TX LOCKED"], ["BAT LOW"], ["VOLT HIGH"], []], f"PTT refused: the screen says why {got}")
e = Sat(demo, T0 + 100, 8, keys=[(3, "1", .3)], sql=False).run(); check(e.path[0][1] and not e.sound, "1: squelched while there is no carrier")
e = Sat(demo, T0 + 590, 50).run(); check(e.tunes[-1][1] == 437_800_000 and not e.sound and not e.tunes[-1][5] and e.tunes[-1][0] >= T0 + 629, "30 s after LOS: silent, nothing to the phone")
e = Sat(None, T0 + 100, 10, phone=[(4, demo)], shots=[("none", 3)]).run().shot(); check(e.tunes and e.sound and T0 + 104 <= e.tunes[0][0] <= T0 + 106, "Sat open without a pass, then the phone sends one: shown and heard within 2 s")
e = Sat(demo[:1] + b"\3" + demo[2:], T0, 5).run(); check(not e.tunes and not e.sound, "a page without its points is not taken")
e = Sat(demo[:2] + struct.pack("<H", 670) + demo[4:], T0 + 100, 6).run(); f = Sat(demo, T0 + 100, 6).run(); check(e.tunes and all(t[3] == 670 for t in e.tunes) and all(t[3] == 0 for t in f.tunes), "the CTCSS of the uplink comes with the pass")
e = Sat(demo, T0, 5, shots=[("clock", 3)], clock=False).run().shot(); check(not e.tunes, "no clock: nothing tuned")
e = Sat(demo, T0 + 100, 5, keys=[(3, "EXIT", 1)]).run(); check(e.returned and not e.sound, "EXIT leaves, audio off")
e = Sat(demo, T0 + 100, 10, phone=[(4, None)]).run(); check(e.returned and not e.sound and e.T < 7000, "the pass taken back on the phone: Sat closes")
# the passes taken along (sat_list.h): no phone
def at(name, aos, mhz, flags=0): p = bytearray(ks.page(name, aos, geo, mhz)); p[0] |= flags; return bytes(p)
four = [at("OLD", T0 - 5000, 145.9), at("ONE", T0, 145.88, 16), at("TWO", T0 + 4000, 437.625, 16), at("THREE", T0 + 90000, 145.825)]
e = Sat(None, T0 + 100, 8, taken=four, shots=[("taken", 6)]).run().shot()
check(e.sound and abs(e.tunes[-1][1] - 145_880_000 * (1 - geo[e.tunes[-1][0] - T0][2] / ks.C)) < 300, "no phone: the pass of the list that runs is taken, with its Doppler")
e = Sat(None, T0 + 590, 60, taken=four).run(); check(abs(e.tunes[-1][1] - 437_625_000) < 20 and not e.sound and e.tunes[-1][0] > T0 + 630, "it is over: the next one of the list")
e = Sat(None, T0 + 100, 14, taken=four, keys=[(3, "UP", .2)], shots=[("list", 6)]).run().shot(); check(e.sound, "the list is shown while the pass goes on")
e = Sat(None, T0 + 100, 14, taken=four, keys=[(3, "DOWN", .2), (4, "DOWN", .2), (5, "MENU", .2)], shots=[("chosen", 12)]).run().shot(); check(abs(e.tunes[-1][1] - 437_625_000) < 20 and not e.sound, "another one chosen by hand: waits for it")
e = Sat(None, T0 + 100, 14, taken=four, keys=[(3, "DOWN", .2), (4, "UP", .2), (5, "MENU", .2)]).run(); check(e.sound and abs(e.tunes[-1][1] - 145_880_000) < 5000, "one that is over cannot be chosen")
e = Sat(None, T0 + 100, 14, taken=four, keys=[(3, "DOWN", .2), (4, "EXIT", .2)]).run(); check(e.sound and not e.returned, "EXIT closes the list only")
e = Sat(None, T0 + 100, 14, taken=four, phone=[(5, demo)]).run(); check(abs(e.tunes[-1][1] - want(e.tunes[-1][0] - T0)) < 700, "the phone sends a pass: it comes first")
e = Sat(demo, T0 + 100, 14, taken=four).run(); check(all(abs(x[1] - want(x[0] - T0)) < 700 for x in e.tunes), "a pass of the phone is there: the list waits")
late = at("LATER", T0 + 30000, 437.8)
e = Sat(late, T0 + 100, 14, taken=four, shots=[("later", 10)]).run().shot(); check(e.sound and abs(e.tunes[-1][1] - 145_880_000 * (1 - geo[e.tunes[-1][0] - T0][2] / ks.C)) < 300, "a later pass left by the phone: the one of the list that runs is taken all the same")
e = Sat(late, T0 - 100, 80, taken=four).run(); check(e.sound and abs(e.tunes[-1][1] - 145_880_000) < 5000, "... and heard from 30 s before its AOS")
e = Sat(at("SOON", T0 + 160, 437.8), T0 + 100, 14, taken=four).run(); check(abs(e.tunes[-1][1] - 437_800_000) < 20, "the phone opened Sat for its own a minute ahead: that is kept")
e = Sat(None, T0 + 100, 20, taken=four, phone=[(5, late)]).run(); check(abs(e.tunes[-1][1] - 437_800_000) < 20 and not e.sound, "a later one the phone sends meanwhile is kept")
e = Sat(None, T0 + 100, 40, taken=four, keys=[(3, "DOWN", .2), (4, "DOWN", .2), (5, "MENU", .2)]).run(); check(abs(e.tunes[-1][1] - 437_625_000) < 20, "chosen by hand it stays, though another one runs")
e = Sat(None, T0 + 100, 6, keys=[(2, "UP", .2)], shots=[("nolist", 5)]).run().shot(); check(not e.tunes, "an empty list")
sys.exit(bad > 0)
