#!/usr/bin/env python3
"""Clock in the screenshot emulator (../../app_screenshot.py): what it shows and what it sets.
    python emu.py [directory for screenshots]"""
import calendar, os, struct, sys, time
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True; sys.path[:0] = [os.path.join(HERE, "../..")]
import app_screenshot as sc
OUT = sys.argv[1] if len(sys.argv) > 1 else None; bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
def utc(s): return calendar.timegm(time.strptime(s, "%Y-%m-%d %H:%M:%S"))
class Clock(sc.Emu):
    def __init__(self, at, zone, keys="", shots=(), ms=None):
        self.base, self.zone, self.sets = at, zone, []
        ks = [(1000. + 300 * i, sc.KEYS[k], 120.) for i, k in enumerate(keys.split())]
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"), dict(shots=list(shots) + [("end", ms or 1500 + 300 * len(ks))], keys=ks))
    def on_stub(self, u, addr, size, data):
        if self.stubs.get(addr) == "k10_aprs" and self.r(0) & 0xFF == 7:
            p, n = self.r(1), self.r(2) & 0xFFFF
            if n == 0xFFFF: v = struct.unpack("<I", u.mem_read(p, 4))[0]; self.sets.append(v); self.base = v - int(self.T / 1000)
            else: assert n == 8
            u.mem_write(p, struct.pack("<II", self.base + int(self.T / 1000) if self.base else 0, self.zone & 0xFFFFFFFF)); self.ret(1)
        else: super().on_stub(u, addr, size, data)
    def go(self):
        self.run()
        if OUT:
            os.makedirs(OUT, exist_ok=True)
            for l, t, r in self.taken: l != "end" and sc.png(r, os.path.join(OUT, f"clock-{l}.png"), scale=5)
        return self
    def rows(self, l): return next(r for n, t, r in self.taken if n == l)
T0 = utc("2026-12-27 15:59:30")
e = Clock(T0, 8 * 3600, shots=[("time", 500), ("next", 1500)], ms=2000).go(); check(e.rows("time") != e.rows("next"), "it runs")
f = Clock(T0 + 86400, 8 * 3600, shots=[("day", 500)], ms=1000).go(); check(f.rows("day")[8:40] == e.rows("time")[8:40] and f.rows("day")[48:56] != e.rows("time")[48:56], "another day: only the date changes")
check(Clock(0, 0, shots=[("notset", 500)], ms=1000).go().rows("notset") != e.rows("time"), "not set: said so")
for z, name in ((8, "UTC+8"), (-3.5, "UTC-3:30"), (0, "UTC")):
    for typed in ("202612271830", "202402290000", "209912312359", "202701010005"):
        e = Clock(T0, int(z * 3600), "MENU " + " ".join(typed) + " MENU EXIT").go(); w = utc(f"{typed[:4]}-{typed[4:6]}-{typed[6:8]} {typed[8:10]}:{typed[10:]}:00") - int(z * 3600)
        check(e.sets == [w] and e.returned, f"{typed} in {name}")
for typed in ("202602300000", "202702290000", "202613010000", "202612272400", "202612271260", "202312312359", "202604310000", "202600100000"):
    e = Clock(T0, 0, "MENU " + " ".join(typed) + " MENU", shots=[("bad", 5500)] if typed == "202602300000" else [], ms=5700).go(); check(not e.sets, typed + ": no such time, refused")
e = Clock(T0, 8 * 3600, "MENU " + "DOWN " * 9 + "UP 0 7 3 0 MENU").go(); check(e.sets == [utc("2026-12-26 23:30:00")], "right nine times, left once, four digits: 07:30, the date stays")
e = Clock(T0, 8 * 3600, "MENU " + "DOWN " * 11 + "7 MENU").go(); check(e.sets == [T0 // 60 * 60 - 120], "one digit changed: the rest stays, seconds 0")
e = Clock(T0, 8 * 3600, "MENU 1 EXIT EXIT").go(); check(not e.sets and e.returned, "EXIT: nothing set; again: out")
sys.exit(bad > 0)
