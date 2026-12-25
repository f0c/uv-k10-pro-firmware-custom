#!/usr/bin/env python3
"""tools/k10_sat.py: the geometry against itself and the tables against a simulated radio. Needs sgp4."""
import contextlib, io, json, math, os, struct, sys, tempfile, time, zlib
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import k10_sat as ks
flash = bytearray(b"\xff" * 0x400000); clock = [0]
class Radio:
    ts = 7
    def __init__(self, port): pass
    def hello(self): return "sim"
    def command(self, m, d, r, t):
        if m == 0x02BC: clock[0] = struct.unpack_from("<I", d, 4)[0]; return b""
        if m == 0x07D4:
            assert len(d) == (28 if d[0] & 0x80 else 124); flash[ks.BASE:ks.BASE + 4096] = b"\xff" * 4096
            if not d[0] & 0x80: flash[ks.BASE:ks.BASE + 128] = struct.pack("<I", ks.MAGIC) + d
            return b"\0\0"
        a, n, _, ts = struct.unpack_from("<IHHI", d); assert ts == self.ts and m == 0x02C3
        return d[:4] + struct.pack("<HH", n, 0) + bytes(flash[a:a + n])
ks.Radio = Radio
def run(*a):
    o = io.StringIO(); sys.argv = ["k10_sat.py", "sim", *a]
    with contextlib.redirect_stdout(o): ks.main()
    return o.getvalue()
def check(ok, what):
    print("ok  " if ok else "FAIL", what); ok or sys.exit(1)
# an ISS-like orbit, epoch now
lt = time.gmtime(); day = lt.tm_yday + (time.time() % 86400) / 86400
tle = [f"1 25544U 98067A   {lt.tm_year % 100:02d}{day:012.8f}  .00010000  00000-0  18000-3 0  9990",
       "2 25544  51.6400 100.0000 0004000  90.0000 270.0000 15.50000000000010"]
now = int(time.time())
from sgp4.api import Satrec
s = Satrec.twoline2rv(*tle)
for k in range(5):                                      # straight above its ground point
    t = now + k * 1111; jd = t / 86400 + 2440587.5; _, r, v = s.sgp4(math.floor(jd), jd % 1)
    lon = (math.degrees(math.atan2(r[1], r[0]) - ks.gmst(jd)) + 180) % 360 - 180; p = math.hypot(r[0], r[1]); la = math.atan2(r[2], p)
    for _ in range(9):
        n = ks.RE / math.sqrt(1 - ks.F * (2 - ks.F) * math.sin(la) ** 2); la = math.atan2(r[2] + ks.F * (2 - ks.F) * n * math.sin(la), p)
    az, el, rr, _, h = ks.looker(tle, math.degrees(la), lon, 0)(t); check(el > 89.9 and 380 < h < 460, f"overhead: {el:.2f} deg, {h:.0f} km")
look = ks.looker(tle, 20., 30., 0); ps = list(ks.passes(look, now, now + 86400, 10)); check(3 <= len(ps) <= 8, f"{len(ps)} passes a day above 10 deg")
for aos, n in ps: check(look(aos)[1] > 0 >= look(aos - 1)[1] and look(aos + n - 1)[1] > 0 >= look(aos + n)[1] and 200 < n < 700, f"AOS and LOS to the second, {n} s")
# range rate = the change of the distance (by the law of cosines from height and elevation it must agree)
aos, n = max(ps, key=lambda x: x[1]); g = [look(aos + i) for i in range(n)]
rate = sum(x[2] for x in g) - (g[0][2] + g[-1][2]) / 2
def dist(el, h): s = 6371 * math.sin(math.radians(el)); return math.sqrt(s * s + h * (2 * 6371 + h)) - s
check(g[0][2] < -5 and g[-1][2] > 5 and abs(rate - (g[-1][3] - g[0][3])) < 1 and abs(g[0][3] - dist(g[0][1], g[0][4])) < 40, "the range rate adds up to the distance")
with tempfile.TemporaryDirectory() as d:
    f = d + "/s.json"; json.dump([dict(name="ISS", tle=tle, down=437.8, up=145.99)], open(f, "w"))
    o = run("set", f, "--lat", "20", "--lon", "30")
aos = ps[0][0]; b = bytes(flash[ks.BASE:ks.BASE + 128]); h = ks.H.unpack_from(b, 4)
check("ISS" in o and "T 145.9900" in o and h[3] == aos and h[4] == aos + ps[0][1] and abs(clock[0] - now) < 60, "the next pass sent, the clock set")
check("DEMO" in run("demo") and "no pass" in run("clear"), "demo, clear")
