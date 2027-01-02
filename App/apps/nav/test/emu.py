#!/usr/bin/env python3
"""NAV in the screenshot emulator (../../app_screenshot.py), with a model of APP_K10_TRACK and its flash.
    python emu.py [directory for screenshots]"""
import math, os, struct, sys
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True; sys.path.insert(0, os.path.join(HERE, "../.."))
import app_screenshot as sc
OUT = sys.argv[1] if len(sys.argv) > 1 else None; bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
LAT, LON = 30_000_000, 120_000_000; COS = math.cos(math.radians(30))
def off(e, n): return LAT + round(n / .11132), LON + round(e / .11132 / COS)
def pt(e, n, tag=0xA5, utc=1798600000): return struct.pack("<IiihBB", utc, *off(e, n), 10, 30, tag)
def wp(e, n, name, state=0xA5): return struct.pack("<B3xIii16s", state, 1798600000, *off(e, n), name.encode())
class Nav(sc.Emu):
    def __init__(self, keys=(), shots=(), points=(), wps=(), live=None, head=None, cfg=b"\xff" * 16, ms=None):
        self.flash = bytearray(b"\xff" * 0xF000); self.said = []; self.kept = []
        for i, w in enumerate(wps): self.flash[i * 32:i * 32 + 32] = w
        start = 0 if head is None else head - len(points)
        for i, p in enumerate(points): a = 0x1000 + (start + i) % 3584 * 16; self.flash[a:a + 16] = p
        self.live = dict(lat=LAT, lon=LON, head=len(points) if head is None else head, kmh=0, course=0, alt=12, on=1, fix=1, ok=1); self.live.update(live or {}); self.on = self.live["on"]
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"), dict(shots=list(shots) or [("end", ms or 1500)], cfg=cfg, keys=[(t, sc.KEYS[k], d) for t, k, d in keys]))
    def on_stub(self, u, addr, size, data):
        n = self.stubs.get(addr)
        if n == "sys_storage_read":
            a, p, l = self.r(0), self.r(1), self.r(2); assert 0x331000 <= a and a + l <= 0x340000, hex(a); u.mem_write(p, bytes(self.flash[a - 0x331000:a - 0x331000 + l])); self.T += .02; self.ret(0)
        elif n == "k10_aprs" and self.r(0) & 0xFF == 21:
            p, k = self.r(1), self.r(2) & 0xFFFF; op, arg = k & 0xFF, k >> 8; self.said.append((op, arg)) if op else None; v = self.live; r = 1
            if op == 0: u.mem_write(p, struct.pack("<iiHHHhBB", v["lat"], v["lon"], v["head"], v["kmh"], v["course"], v["alt"], self.on, v["fix"])); r = v["ok"]
            elif op == 1: self.on = arg
            elif op == 3:
                r = next((i for i in range(128) if self.flash[i * 32] == 255), -1)
                if r >= 0: self.flash[r * 32:r * 32 + 32] = b"\xa5" + bytes(u.mem_read(p, 32))[1:]
            elif op == 4: self.flash[arg * 32] = 0
            self.ret(r & 0xFFFFFFFF)
        elif n == "k10_aprs" and self.r(0) & 0xFF == 7: u.mem_write(self.r(1), struct.pack("<iI", self.live.get("utc", 1798611785), 28800)); self.ret(1)
        elif n == "cfg_save": self.kept.append(bytes(u.mem_read(self.r(0), self.r(1) & 255))[2:])
        else: super().on_stub(u, addr, size, data)
    def shot(self, name):
        rows = next(r for l, t, r in self.taken if l == name)
        if OUT: os.makedirs(OUT, exist_ok=True); sc.png(rows, os.path.join(OUT, name + ".png"), scale=5)
        return rows
    def wps(self): return [(bytes(self.flash[i * 32:i * 32 + 1])[0], bytes(self.flash[i * 32 + 16:i * 32 + 32]).rstrip(b"\0").decode()) for i in range(128) if self.flash[i * 32] != 255]
lit = lambda r, x, y: r[8 + y][x]
near = lambda r, x, y: any(lit(r, x + a, y + b) for a in (-1, 0, 1) for b in (-1, 0, 1) if 0 <= x + a < 128 and 0 <= y + b < 56)
SQ = [pt(-200, -150, 0xA6), pt(-200, 100), pt(150, 100), pt(150, -150)]
e = Nav(points=SQ, wps=[wp(300, 200, "HOME"), wp(100, 0, "GONE", 0)], shots=[("nav-map", 900)]).run(); r = e.shot("nav-map")
X = lambda m: 64 + round(m / 10 * 19 / 13); Y = lambda m: 28 - round(m / 10)
check(all(near(r, X(a), Y(b)) for a, b in ((-200, -140), (-200, 0), (-200, 100), (0, 100), (150, 100), (150, 0), (150, -150))) and not lit(r, X(-100), Y(0)), "the track, 10 m a row, points joined")
check(near(r, X(300), Y(200)) and near(r, 64, 28) and lit(r, 61, 28), "the waypoint, and here in the middle")
r2 = Nav(points=SQ[:2] + [pt(150, 100, 0xA6), pt(150, -150)], live=dict(on=0), shots=[("nav-gap", 900)]).run().shot("nav-gap"); check(not near(r2, X(0), Y(100)) and near(r2, X(150), Y(0)), "a new start is not joined; without recording no line to here")
r3 = Nav(points=[pt(-5000, 0, 0xA6)] * 3000 + SQ, head=300, shots=[("nav-ring", 1400)]).run().shot("nav-ring"); check(all(near(r3, X(a), Y(b)) for a, b in ((-200, 0), (0, 100), (150, 0))), "round the end of the ring")
e = Nav(points=SQ, keys=[(1000, "8", 100), (1500, "8", 100), (2000, "2", 100), (3000, "EXIT", 100)], shots=[("nav-20", 1400), ("nav-50", 1900), ("nav-20b", 2400), ("x", 4000)]).run()
check(near(e.shot("nav-20"), 64 - 10 * 19 // 13, 28) and e.shot("nav-50") != e.shot("nav-20") == e.shot("nav-20b") and e.returned, "8 and 2: the scale")
# ---- the way
W = [wp(300, 400, "HOME"), wp(0, -2000, "X", 0), wp(-12000, 0, "TOWER 7")]
e = Nav(wps=W, live=dict(kmh=36, course=90), keys=[(1000, "DOWN", 100), (2000, "2", 100), (3000, "2", 100), (4000, "8", 100)], shots=[("nav-way", 1800), ("nav-far", 2800), ("nav-round", 3800), ("nav-back", 4800)]).run()
a, b, c, d = (e.shot(n) for n in ("nav-way", "nav-far", "nav-round", "nav-back")); check(a == c and b == d and a != b, "2 and 8 go through the waypoints, the deleted one left out, round the end")
texts = e.texts if hasattr(e, "texts") else None
def tip(r, t):                      # the arrow points there on the screen (degrees, up = 0)
    x, y = 95 + 22 * 19 / 13 * math.sin(math.radians(t)), 29 - 22 * math.cos(math.radians(t)); return any(lit(r, round(x) + i, round(y) + j) for i in range(-2, 3) for j in range(-2, 3) if 0 <= round(x) + i < 128 and 0 <= round(y) + j < 56)
check(tip(a, 37 - 90) and not tip(a, 37 + 90) and tip(b, 180), "the arrow turns with the course")
s = Nav(wps=W, keys=[(1000, "DOWN", 100)], shots=[("nav-stand", 1800)]).run().shot("nav-stand"); check(tip(s, 37), "standing: north is up")
# ---- marking, deleting, recording
e = Nav(wps=[wp(1, 1, "A")], keys=[(1000, "MENU", 100), (2000, "DOWN", 100), (3000, "0", 1500), (5500, "STAR", 100), (6500, "STAR", 100), (7500, "EXIT", 100)], shots=[("nav-marked", 2800), ("nav-off", 6200), ("x", 9000)]).run()
check(e.wps() == [(0xA5, "A"), (0, "14:23:05")] and struct.unpack_from("<ii", e.flash, 40) == (LAT, LON), "MENU marks this place, named after the time; 0 held deletes it")
check([x for x in e.said if x[0] == 1] == [(1, 0), (1, 1)] and e.returned, "* stops and starts recording")
check(e.kept == [b"\0", b"\1", b"\xff"], "  kept at once for a radio switched off in the app, and done with on the way out")
for c, want in ((1, [(1, 1)]), (0, [(1, 0)]), (255, [])): e = Nav(cfg=bytes([3, 0, c]) + b"\xff" * 13, live=dict(on=0), shots=[("nav-norec", 900)]).run(); check([x for x in e.said if x[0] == 1] == want, f"switched off in the app with {c}: {want}")
e.shot("nav-norec")
e = Nav(wps=[wp(1, 1, "A")], keys=[(1000, "DOWN", 100), (2000, "0", 500)], ms=4000).run(); check(e.wps() == [(0xA5, "A")], "a short 0 deletes nothing")
e = Nav(live=dict(utc=0), keys=[(1000, "MENU", 100)], shots=[("x", 1800)]).run(); check(e.wps() == [(0xA5, "WP")], f"the clock not set: {e.wps()}")
e = Nav(wps=[wp(1, 1, "A")] * 128, keys=[(1000, "MENU", 100)], shots=[("nav-full", 1800)]).run(); check(e.said == [(3, 0)] and e.shot("nav-full"), "no room for more")
e = Nav(live=dict(ok=0, fix=0), keys=[(1000, "MENU", 100), (2000, "DOWN", 100)], shots=[("nav-nopos", 900), ("nav-nowp", 2800)]).run(); check(not e.said and e.shot("nav-nopos") != e.shot("nav-nowp"), "no position: nothing to mark")
e = Nav(points=[pt(30 * math.sin(i / 5) * 10, 20 * math.cos(i / 7) * 10) for i in range(3583)], shots=[("nav-whole", 2500)]).run(); e.shot("nav-whole")
print("all passed" if not bad else "FAILED"); sys.exit(bad > 0)
