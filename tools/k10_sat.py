#!/usr/bin/env python3
"""A pass for the UV-K10 Pro's Sat app (App/apps/sat_pass.h) over USB, without the phone app that sends it as a rule.

  k10_sat.py PORT show | clear
  k10_sat.py PORT set sats.json --lat 0.0 --lon 0.0 [--alt 0] [--min-el 10] [--hours 24]
  k10_sat.py PORT list sats.json --lat 0.0 --lon 0.0 [--hours 72]    # the next 8 passes, to take along (Sat, SSTV)
  k10_sat.py PORT demo                     # an invented pass in 2 minutes, to try the screen

sats.json: [{"name": "ISS", "tle": ["1 25544U ...", "2 25544 ..."], "down": 437.800, "up": 145.990}]
MHz; leave "up" out for a pass to listen to, add "sstv": true when it sends pictures. The TLE are yours to fetch and must be recent. The next
pass above --min-el goes to the radio, on its main screen. The CTCSS comes from the phone only.
Nothing is sent anywhere but to the radio. Needs pyserial; set needs sgp4 (pip install sgp4).
"""
import argparse, json, math, os, struct, sys, time, zlib
HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True
os.environ.setdefault("APP_EXTRA_CFLAGS", "-DAPP_K10")
sys.path.insert(0, os.path.join(HERE, "..", "App", "apps"))
import pack_app as pa
# ---- the radio over USB: the K5 frames (as App/apps/install_app.py upstream)
OBFUS = bytes.fromhex("166c14e62e910d402135d5401303e980")
MSG_DEV_INFO, MSG_DEV_INFO_RESP = 0x0514, 0x0515
def crc16(data: bytes) -> int:
    crc = 0
    for b in data:
        crc ^= b << 8
        for _ in range(8):
            crc = ((crc << 1) ^ 0x1021) if crc & 0x8000 else crc << 1
            crc &= 0xFFFF
    return crc


def xor(data: bytes) -> bytes:
    return bytes(b ^ OBFUS[i % 16] for i, b in enumerate(data))


def stock(msg_id: int) -> bool:
    """the commands of the stock K10 protocol: plain, with another CRC"""
    return 0x02BC <= msg_id <= 0x02E1 or 0x07C0 <= msg_id <= 0x07E0


def crc8408(data: bytes) -> int:
    crc = 0xFFFF
    for b in data:
        crc ^= b
        for _ in range(8): crc = crc >> 1 ^ 0x8408 if crc & 1 else crc >> 1
    return ~crc & 0xFFFF


def make_packet(msg_id: int, data: bytes) -> bytes:
    body = struct.pack("<HH", msg_id, len(data)) + data
    if len(body) & 1:
        body += b"\x00"                 # padded to a whole half-word, as UV-Studio does
    if stock(msg_id):
        return struct.pack("<HH", 0xCDAB, len(body)) + body + struct.pack("<H", crc8408(body)) + b"\xdc\xba"
    body += struct.pack("<H", crc16(body))
    return struct.pack("<HH", 0xCDAB, len(body) - 2) + xor(body) + b"\xdc\xba"


def fetch(buf: bytearray, plain=False):
    """Next (msg_id, data) frame in buf, consumed; None while incomplete."""
    while True:
        start = buf.find(b"\xab\xcd")
        if start < 0:
            del buf[:-1 if buf.endswith(b"\xab") else len(buf)]
            return None
        del buf[:start]
        if len(buf) < 8:
            return None
        size = buf[2] | buf[3] << 8
        if len(buf) < size + 8:
            return None
        if buf[size + 6:size + 8] != b"\xdc\xba":
            del buf[:2]                 # a false start: look further
            continue
        body = bytes(buf[4:size + 4]) if plain else xor(bytes(buf[4:size + 4]))  # the device's CRC is a marker, not checked
        del buf[:size + 8]
        if len(body) < 4:
            continue
        msg_id, length = struct.unpack_from("<HH", body)
        return msg_id, body[4:4 + length]

class Radio:
    def __init__(self, port: str):
        import serial                   # pyserial
        self.ser = serial.Serial(port, 38400, timeout=0.02)
        self.rx = bytearray()
        self.ts = 0

    def command(self, msg_id: int, data: bytes, resp_id: int, timeout: float) -> bytes:
        self.ser.reset_input_buffer()
        self.rx.clear()
        self.ser.write(make_packet(msg_id, data))
        self.ser.flush()
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            self.rx += self.ser.read(256)
            while (msg := fetch(self.rx, stock(msg_id))) is not None:
                if msg[0] == resp_id:
                    return msg[1]
        raise TimeoutError(f"no reply 0x{resp_id:04x} to 0x{msg_id:04x}")

    def hello(self) -> str:
        self.ts = int(time.time())       # also sets the clock of the UV-K10 Pro
        data = self.command(MSG_DEV_INFO, struct.pack("<I", self.ts), MSG_DEV_INFO_RESP, 5.0)
        return data[:16].split(b"\x00")[0].decode("ascii", "replace")

BASE, MAGIC, POINTS, BYTES, RXONLY, CLEAR = (pa.cdefine("sat_pass.h", "SAT_PASS_" + n) for n in ("BASE", "MAGIC", "POINTS", "BYTES", "RXONLY", "CLEAR"))
LIST, LIST_MAX, SSTV = (pa.cdefine("sat_list.h", n) for n in ("SAT_LIST_BASE", "SAT_LIST_MAX", "SAT_PASS_SSTV"))
MAX_N = 5399
H = struct.Struct("<BBHIIII8s")
C, RE, F, W = 299792.458, 6378.137, 1 / 298.257223563, 7.2921159e-5      # km/s, km, -, rad/s

def page(name, aos, geo, down, up=None):
    """geo: per second (azimuth, elevation in degrees, range rate in km/s, range in km) -> the command's data"""
    out = H.pack(0 if up else RXONLY, POINTS, 0, aos, aos + len(geo), round(down * 1e5), round((up or 0) * 1e5), name.upper().encode("ascii", "ignore")[:8])
    for i in range(POINTS):
        az, el, _, km = geo[min(len(geo) - 1, round(len(geo) * i / (POINTS - 1)))]
        r = max(0, min(120, (90 - el) * 120 / 90)); a = math.radians(az)
        out += struct.pack("<bbH", round(r * math.sin(a)), round(r * math.cos(a)), round(km))
    return out

# ---- where the satellite is seen from the ground: SGP4 (TEME), turned by the sidereal time
def gmst(jd):
    t = (jd - 2451545.0) / 36525
    return math.radians((280.46061837 + 360.98564736629 * (jd - 2451545.0) + .000387933 * t * t) % 360)
def looker(tle, lat, lon, alt):
    from sgp4.api import Satrec
    s = Satrec.twoline2rv(*tle); la, lo = math.radians(lat), math.radians(lon)
    n = RE / math.sqrt(1 - F * (2 - F) * math.sin(la) ** 2)
    o = ((n + alt / 1000) * math.cos(la) * math.cos(lo), (n + alt / 1000) * math.cos(la) * math.sin(lo), (n * (1 - F) ** 2 + alt / 1000) * math.sin(la))
    def look(t):                                # Unix time -> azimuth, elevation, range rate, range, height
        jd = t / 86400 + 2440587.5; e, r, v = s.sgp4(math.floor(jd), jd % 1)
        if e: raise SystemExit(f"these elements do not work: SGP4 error {e}")
        g = gmst(jd); c, k = math.cos(g), math.sin(g)
        x, y, z = c * r[0] + k * r[1], c * r[1] - k * r[0], r[2]
        vx, vy, vz = c * v[0] + k * v[1] + W * y, c * v[1] - k * v[0] - W * x, v[2]
        dx, dy, dz = x - o[0], y - o[1], z - o[2]; d = math.sqrt(dx * dx + dy * dy + dz * dz)
        north = -math.sin(la) * (math.cos(lo) * dx + math.sin(lo) * dy) + math.cos(la) * dz
        east = math.cos(lo) * dy - math.sin(lo) * dx
        up = math.cos(la) * (math.cos(lo) * dx + math.sin(lo) * dy) + math.sin(la) * dz
        return math.degrees(math.atan2(east, north)) % 360, math.degrees(math.asin(max(-1, min(1, up / d)))), (dx * vx + dy * vy + dz * vz) / d, d, math.sqrt(x * x + y * y + z * z) - 6371
    return look
def passes(look, t0, t1, min_el):
    """(aos, seconds above the horizon) of every pass that gets to min_el and is not over at t0"""
    t, up = t0 - 1500, None
    while t < t1 or up:
        if look(t)[1] > 0:
            if up is None:
                up = t
                while look(up - 1)[1] > 0 and t - up < 30: up -= 1
            t += 30
            continue
        if up:
            end = t - 30
            while look(end)[1] > 0: end += 1
            if end > t0 and end - up >= 2 and max(look(x)[1] for x in range(up, end, 5)) >= min_el: yield up, min(end - up, MAX_N)
            up = None
        t += 30
def demo(t):
    """overhead at 60 degrees from the south-west to the north-east, 420 km, 10 min; frequencies as an ISS pass"""
    g = []
    r, h, inc = 6371.0, 420.0, 600
    al = math.acos(r / (r + h) * math.cos(0)); side = math.radians(2.1)         # half the arc; the track passes beside
    w = al / 300
    def at(i):
        a = w * (i - 300); X = (r + h) * math.sin(a) * math.cos(side); Y = (r + h) * math.sin(side); Z = (r + h) * math.cos(a) * math.cos(side) - r
        return X, Y, Z, math.sqrt(X * X + Y * Y + Z * Z)
    for i in range(inc):
        X, Y, Z, d = at(i); g.append(((math.degrees(math.atan2(Y, X)) + 45) % 360, math.degrees(math.asin(Z / d)), at(i + .5)[3] - at(i - .5)[3], d))
    return int(t) + 120, g, page("DEMO", int(t) + 120, g, 437.800, 145.990)

def read(radio, a, n):
    r = radio.command(0x02C3, struct.pack("<IHHI", a, n, 0, radio.ts), 0x02C4, 3.0)
    return r[-n:]

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("port"); sub = ap.add_subparsers(dest="cmd", required=True)
    for c in ("show", "clear", "demo"): sub.add_parser(c)
    for c in ("set", "list"):
      p = sub.add_parser(c); p.add_argument("sats")
      for a, d in (("--lat", None), ("--lon", None), ("--alt", 0), ("--min-el", 10), ("--hours", 24)): p.add_argument(a, type=float, default=d, required=d is None)
    a = ap.parse_args()
    new = bytes([CLEAR]) + bytes(H.size - 1) if a.cmd == "clear" else None
    if a.cmd == "demo": new = demo(time.time())[2]
    if a.cmd in ("set", "list"):
        now = int(time.time()); found = []
        for s in json.load(open(a.sats)):
            look = looker(s["tle"], a.lat, a.lon, a.alt)
            found += [(aos, n, s, look) for aos, n in passes(look, now, now + int(a.hours * 3600), a.min_el)]
        if not found: sys.exit("no pass in this time; the radio is as it was")
        made = []
        for aos, n, s, look in sorted(found, key=lambda x: x[0])[:LIST_MAX if a.cmd == "list" else 1]:
            p = bytearray(page(s["name"], aos, [look(aos + i)[:4] for i in range(n)], s["down"], s.get("up"))); p[0] |= SSTV if s.get("sstv") else 0
            made.append(bytes(p))
        if a.cmd == "set": new = made[0]
    radio = Radio(a.port); print(f"radio: {radio.hello()}")
    radio.command(0x02BC, struct.pack("<II", radio.ts, int(time.time())), 0x02BD, 3.0)      # the app runs by the radio's clock
    if new: radio.command(0x07D4, new, 0x07D5, 3.0)
    if a.cmd == "list":
        d = b"".join(struct.pack("<I", MAGIC) + p for p in made).ljust(LIST_MAX * BYTES, b"\xff")
        for o in range(0, len(d), 128): radio.command(0x02C5, struct.pack("<IHHI", LIST + o, 128, 0, radio.ts) + d[o:o + 128], 0x02C6, 3.0)
        if b"".join(read(radio, LIST + o, 128) for o in range(0, len(d), 128)) != d: sys.exit("it does not read back as written")
        for p in made: print(p[20:28].split(bytes(1))[0].decode(), time.strftime("%m-%d %H:%M", time.localtime(struct.unpack_from("<I", p, 4)[0])))
        return
    b = read(radio, BASE, BYTES)
    if struct.unpack_from("<I", b)[0] != MAGIC: print("no pass"); return
    fl, n, _, aos, los, d, u, name = H.unpack_from(b, 4)
    print(f"{name.split(bytes(1))[0].decode():8s} {time.strftime('%m-%d %H:%M:%S', time.localtime(aos))}  {(los - aos) // 60}:{(los - aos) % 60:02d}  "
          f"R {d / 1e5:.4f}  " + (f"T {u / 1e5:.4f}" if u else "receive only"))
if __name__ == "__main__":
    main()
