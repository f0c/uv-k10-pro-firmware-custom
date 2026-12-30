#!/usr/bin/env python3
"""RF Log in the screenshot emulator (../../app_screenshot.py), on a log as the firmware writes it
(App/app/k10_rflog.c), one of the firmware before (rxtx_log.c) and both in one ring.
    python emu.py [directory for screenshots]"""
import calendar, os, struct, sys, time
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True; sys.path[:0] = [os.path.join(HERE, "../..")]
import app_screenshot as sc
OUT = sys.argv[1] if len(sys.argv) > 1 else None; bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
T0 = calendar.timegm((2026, 12, 30, 4, 5, 0)); ZONE = 8 * 3600
def new(seq, freq, utc, secs=5, ch=0xFFFF, flags=0, level=101, bank=0): return struct.pack("<IIHHBBBBI11xB", freq, utc, secs, ch, flags | bank + 1 << 5, level, 0, 1, seq, 0xA5)
def old(seq, freq, secs=5, ch=0xFFFF, flags=0, level=7): return struct.pack("<IIHHBBBBI", freq, seq, secs, ch, flags | 0x20, level, 120, 255, seq) + b"\xff" * 10 + b"\0\xa5"
def ring(recs, first=0):
    b = bytearray(b"\xff" * 32768)
    for i, r in enumerate(recs): s = (first + i) % 1024; b[s * 32:s * 32 + 32] = r
    return b
class Log(sc.Emu):
    def __init__(self, log, keys="", on=True, shots=(), bank=0, ms=None):
        self.log, self.on, self.bank, self.cleared, self.texts, self.seen = log, on, bank, 0, [], []
        ks = [(600. + 300 * i, sc.KEYS[k.split(":")[0]], float(k.split(":")[1]) if ":" in k else 120.) for i, k in enumerate(keys.split())]
        self.at = 550. + 300 * len(ks)
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"), dict(shots=[("end", ms or 900 + 300 * len(ks))], keys=ks))
    def on_stub(self, u, addr, size, data):
        n = self.stubs.get(addr)
        if n == "sys_storage_read":
            a, p, l = self.r(0), self.r(1), self.r(2)
            if 0x18000 <= a and a + l <= 0x20000: d = bytes(self.log[a - 0x18000:a - 0x18000 + l])
            elif a == 0xA18E: d = bytes([8 if self.on else 0, 0xA8])
            elif 0x4000 <= a < 0x8000: c = (a - 0x4000) // 16; d = (b"CALLING   " if c == 11 else b"\xff" * 10)[:l]
            else: raise AssertionError(hex(a))
            u.mem_write(p, d); self.ret(0)
        elif n == "k10_aprs":
            op = self.r(0) & 0xFF
            if op == 7: u.mem_write(self.r(1), struct.pack("<II", T0, ZONE)); self.ret(1)
            else:
                assert op == 20
                if self.r(2) & 0xFFFF: self.cleared += 1; self.log = ring([])
                self.ret(self.bank)
        else: super().on_stub(u, addr, size, data)
    def go(self, name=None):
        self.run()
        if OUT and name: os.makedirs(OUT, exist_ok=True); sc.png(self.taken[-1][2], os.path.join(OUT, f"rflog-{name}.png"), scale=5)
        self.image = self.taken[-1][2]; return self
def rows(e, a=8, b=64): return [r[2:124] for r in e.image[a:b]]
some = [new(0, 14464000, T0 - 86400 * 3), new(1, 43850000, T0 - 7200, 75, 11, 4, 88), new(2, 14500000, T0 - 600, 4, 0xFFFF, 1, 6), new(3, 14464000, T0 - 60, 3, level=52), new(4, 43700000, 0, 9, 12, 0, 145)]
e = Log(ring(some)).go("time"); check(any(any(r) for r in rows(e)), "opens on the newest, with the time")
views = [Log(ring(some), "STAR " * k).go(n) for k, n in enumerate(("time", "date", "len", "s", "dbm"))]; check(len({str(v.image) for v in views}) == 5 and str(Log(ring(some), "STAR " * 5).go().image) == str(views[0].image), "*: time, date, duration, S meter, dBm, and round again")
check(str(Log(ring(some[::-1][::-1], 1022)).go().image) == str(views[0].image), "the ring wraps between two of them: the same picture")
a, b = Log(ring(some), "MENU").go("rx"), Log(ring(some), "MENU MENU").go("tx"); check(str(a.image) != str(b.image) != str(views[0].image) and sum(map(sum, rows(b))) < sum(map(sum, rows(a))), "MENU: received, sent")
check(str(Log(ring(some), bank=1).go("bank").image) != str(views[0].image), "the settings of another firmware are in use: no name, the frequency")
off = Log(ring(some), on=False).go("off"); check(rows(off) == rows(views[0]) and off.image[:8] != views[0].image[:8], "RfLog off: said so, the log is shown all the same")
many = [new(i, 14400000 + i, T0 - 60 * (3000 - i)) for i in range(3000 - 950, 3000)]
e = Log(ring(many, 100)).go("many"); f = Log(ring(many, 100), "F DOWN", ms=3500).go("oldest"); check(rows(e) != rows(f), "950 records: the newest page, F and right the oldest")
g = Log(ring(many, 100), "F DOWN F UP", ms=5000).go(); check(rows(g) == rows(e), "F and left: back"); h = Log(ring(many, 100), "DOWN:1500", ms=2400).go(); check(rows(h) != rows(e) != rows(f), "held: scrolls")
legacy = [old(0, 0, 0, flags=8, level=255)] + [old(1 + i, 14400000 + i, flags=i & 1) for i in range(4)]
e = Log(ring(legacy)).go("old"); check(any(any(r) for r in rows(e)), "a log of the firmware before: shown, without a time"); m = Log(ring(legacy + [new(5, 14464000, T0)])).go("both"); check(rows(m, 16, 56)[:39] and rows(m, 8, 16) != rows(e, 8, 16), "both in one ring")
u = [Log(ring([new(0, 14464000, T0, level=255)]), "STAR " * k).go(f"level{k}") for k in (3, 4)]; check(rows(u[0], 8, 16) == rows(u[1], 8, 16) and any(map(any, rows(u[0]))), "a level that was not measured: -- in both views")
a, b, c = (Log(ring([new(0, 14464000, x)]), "STAR").go() for x in (0, 300, T0)); check(rows(a) == rows(b) != rows(c), "logged before the clock was set: no date")
e = Log(ring([])).go("none"); check(not e.cleared, "an empty log")
e = Log(ring(some), "MENU:900 STAR STAR STAR", ms=2400).go(); check(not e.cleared, "MENU held, then another key: not cleared")
class Two(Log):
    def key_now(self): return sc.KEYS["MENU"] if 600 <= self.T < 1600 or 1900 <= self.T < 2900 else sc.KEY_INVALID
e = Two(ring(some), ms=4500).go("cleared"); check(e.cleared == 1, "MENU held twice: cleared"); e = Log(ring(some), "EXIT").go(); check(e.returned, "EXIT")
sys.exit(bad > 0)
