#!/usr/bin/env python3
"""How long the built-in receiver takes to find the position, with and without help. The app GNSS Bridge
(App/apps/gnssbridge) must be open on the radio, which has to see the sky.
  gnss_test.py PORT listen [SECONDS]
  gnss_test.py PORT run [--rounds 2] [--limit 180] [--out result.json]
run: lets it find the position and its satellites' orbits, then switches it off and on again: cold; with
position and time; with position, time and those orbits. The position stays on this computer."""
import argparse, json, struct, sys, time
def frame(cls, id_, payload=b""):
    assert len(payload) % 4 == 0
    s = (id_ << 24) + (cls << 16) + len(payload) + sum(struct.unpack(f"<{len(payload) // 4}I", payload))
    return b"\xba\xce" + struct.pack("<HBB", len(payload), cls, id_) + payload + struct.pack("<I", s & 0xFFFFFFFF)
def aid(lat, lon, alt, utc):
    """position good to 10 km, time to 2 s"""
    t = utc - 315964800 + 18                # GPS time: 18 leap seconds
    return frame(0x0B, 0x01, struct.pack("<4d4fIHBB", lat, lon, alt, t % 604800, 0, 1e4, 2.0, 0, 0, int(t // 604800), 0, 0x23))
class Stream:
    """takes the receiver's bytes apart: NMEA lines and CASBIN frames"""
    def __init__(self): self.b = bytearray()
    def feed(self, d):
        self.b += d; out = []
        while self.b:
            if self.b[0] == 0x24:
                i = self.b.find(b"\n")
                if i < 0:
                    if len(self.b) > 120: del self.b[0]; continue
                    break
                l = bytes(self.b[:i]).strip(); del self.b[:i + 1]
                if b"*" in l:
                    p, c = l[1:].rsplit(b"*", 1); x = 0
                    for v in p: x ^= v
                    try: ok = x == int(c, 16)
                    except ValueError: ok = False
                    if ok: out.append(("nmea", p.decode("ascii", "replace")))
            elif self.b[0] == 0xBA:
                if len(self.b) < 2: break
                if self.b[1] != 0xCE: del self.b[0]; continue
                if len(self.b) < 6: break
                n, c, i = struct.unpack_from("<HBB", self.b, 2)
                if n > 512 or n % 4: del self.b[0]; continue
                if len(self.b) < n + 10: break
                f = bytes(self.b[:n + 10])
                if frame(c, i, f[6:-4]) == f: out.append(("bin", (c, i, f[6:-4]))); del self.b[:n + 10]
                else: del self.b[0]
            else: del self.b[0]
        return out
class Bridge:
    def __init__(self, port):
        import serial
        self.s = serial.Serial(port, 115200, timeout=0.05); self.st = Stream()
    def power(self, on): self.s.write(b"\xf1" if on else b"\xf0"); self.s.flush()
    def send(self, d):
        for i in range(0, len(d), 32): p = d[i:i + 32]; self.s.write(bytes([len(p)]) + p); self.s.flush(); time.sleep(len(p) * 10 / 9600 + .005)
    def get(self): return self.st.feed(self.s.read(256))
def fix(l):
    """position and time out of a RMC sentence with a fix"""
    f = l.split(",")
    if f[0][2:] != "RMC" or len(f) < 10 or f[2] != "A": return None
    deg = lambda v, h: (int(float(v) / 100) + float(v) % 100 / 60) * (-1 if h in "SW" else 1)
    import calendar
    return deg(f[3], f[4]), deg(f[5], f[6]), calendar.timegm(time.strptime(f[9] + f[1][:6], "%d%m%y%H%M%S"))
def ttff(b, help_, limit):
    b.power(False); time.sleep(5); b.s.reset_input_buffer(); b.st = Stream(); b.power(True); t0 = time.time(); said = []
    first = None; sent = False
    while time.time() - t0 < limit:
        for k, v in b.get():
            if first is None: first = time.time() - t0
            if k == "bin" and v[0] == 5: said.append(("ack" if v[1] else "nack") + f" {v[2][0]:02x}-{v[2][1]:02x}")
            if k == "nmea" and (p := fix(v)): return time.time() - t0, p, said
        if first is not None and not sent:
            sent = True
            for f in help_(): b.send(f)
    return None, None, said
def orbits(b, seconds):
    """the orbits the receiver has, as it gives them: GPS 08-07, BeiDou 08-02"""
    got = {}
    for i in (0x07, 0x02): b.send(frame(6, 1, struct.pack("<BBH", 8, i, 1)))
    t = time.time(); other = set()
    while time.time() - t < seconds:
        for k, v in b.get():
            if k == "bin" and v[0] == 8: got[v[1], v[2]] = frame(*v)
            elif k == "bin": other.add((v[0], v[1], v[2][:4].hex()))
    for i in (0x07, 0x02): b.send(frame(6, 1, struct.pack("<BBH", 8, i, 0)))
    return list(got.values()), other
def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter); ap.add_argument("port"); ap.add_argument("do", choices=("listen", "run")); ap.add_argument("seconds", nargs="?", type=float, default=20)
    ap.add_argument("--rounds", type=int, default=2); ap.add_argument("--limit", type=float, default=180); ap.add_argument("--out"); a = ap.parse_args(); b = Bridge(a.port)
    if a.do == "listen":
        t = time.time()
        while time.time() - t < a.seconds:
            for k, v in b.get():
                if k == "nmea" and v[2:5] in ("RMC", "GGA", "GLL"): v = v[:5] + " status " + (v.split(",")[6 if v[2:5] == "GGA" else 2] or "-")      # no position on the screen
                print(k, v, flush=True)
        return
    t0 = time.time(); here = None; res = []
    while not here and time.time() - t0 < 600: here = next((p for k, v in b.get() if k == "nmea" and (p := fix(v))), None)
    if not here: sys.exit("no position in 10 minutes: closer to a window")
    print(f"position found, {time.time() - t0:.0f} s after the start of the test; collecting orbits", flush=True)
    lat, lon, utc = here; off = utc - time.time(); eph, other = orbits(b, 45); print(len(eph), "orbits;", "other answers:", sorted(other) or "none", flush=True)
    now = lambda: aid(lat, lon, 50.0, time.time() + off)
    for r in range(a.rounds):
        for name, h in (("cold", lambda: []), ("position+time", lambda: [now()]), ("with orbits", lambda: [now(), *eph])):
            if name == "with orbits" and not eph: continue
            t, _, said = ttff(b, h, a.limit); res.append(dict(round=r, help=name, seconds=t, said=said)); print(f"{name:14s} {'none in %d s' % a.limit if t is None else '%.1f s' % t}  {' '.join(said[:6])}", flush=True)
    if a.out: json.dump(res, open(a.out, "w"))
if __name__ == "__main__": main()
