#!/usr/bin/env python3
"""The settings the UV-K10 Pro's apps share, over USB (command 0x07EA, firmware 2.0): the callsign
(MyCall), the APRS station (kept by the app APRS) and the messages of CW Mem.

  k10_appcfg.py PORT show
  k10_appcfg.py PORT set call=N0CALL ssid=7 path=1 symbol='/>' lat=0.0 lon=0.0 comment='Hello'
  k10_appcfg.py PORT set cw7='CQ CQ' cw8=... cw9=...

path: 0 direct, 1 WIDE1-1, 2 WIDE1-1,WIDE2-1, 3 ARISS, 4 WIDE2-2, 5 WIDE1-1,WIDE2-2. Every app that sends
a callsign reads MyCall.
Needs pyserial.
"""
import os, struct, sys
HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True
os.environ.setdefault("APP_EXTRA_CFLAGS", "-DAPP_K10")
sys.path.insert(0, os.path.join(HERE, "..", "App", "apps"))
import install_app as ia
import pack_app as pa
from aprs_symbols_20 import CODES
P = lambda n: pa.cdefine("aprs_profile.h", "APRS_PROFILE_" + n)
CMT_MAX, DIGITS = (pa.cdefine("aprs_profile.h", "APRS_" + n) for n in ("COMMENT_MAX", "POS_DIGITS"))
CW = lambda n: pa.cdefine("cwmem/cwmem_user.h", "MEMU_" + n)
CALL = 10                                          # SETTINGS_MY_CALL_LEN
TARGETS = {"call": (b"", 0, CALL, 0), "aprs": (b"APRS", pa.cdefine("aprs_profile.h", "APRS_STORE_ASSET_OFFSET"), P("LEN"), P("MAGIC")), "cwmem": (b"CW Mem", 0, CW("LEN"), CW("MAGIC"))}

def descriptor(what):
    name, off, n, magic = TARGETS[what]
    return struct.pack("<I16sHBBI", pa.cdefine("app_config_proxy.h", "APP_CONFIG_PROXY_MAGIC"), name, off, n, 0, magic)
def request(write, what, ts, data=b""):
    return struct.pack("<BBI", write, len(data), ts) + descriptor(what) + data

def aprs_decode(b):
    d = b[P("POS"):P("POS") + DIGITS]; hemi = b[P("HEMI")]; r = b[P("ROUTE")]
    n = lambda *x: int("".join(str(v) for v in x))
    lat, lon = n(*d[:2]) + n(*d[2:6]) / 6000, n(*d[6:9]) + n(*d[9:13]) / 6000
    return dict(ssid=r & 15, path=r >> 4, symbol=CODES[b[P("SYMBOL")]], lat=-lat if hemi & 1 else lat, lon=-lon if hemi & 2 else lon,
                comment=b[P("COMMENT"):P("COMMENT") + b[P("COMMENT_LEN")]].decode("ascii", "replace"))
def aprs_encode(old, p):
    """old with the fields of p; the overlay of the symbol stays."""
    ssid, path = int(p["ssid"]), int(p["path"]); lat, lon = float(p["lat"]), float(p["lon"]); c = p["comment"].encode("ascii")
    if not (0 <= ssid <= 15 and 0 <= path <= 5 and abs(lat) <= 90 and abs(lon) <= 180): raise ValueError("ssid 0-15, path 0-5, lat +-90, lon +-180")
    if p["symbol"] not in CODES: raise ValueError("symbol: one of " + " ".join(CODES))
    if len(c) > CMT_MAX or any(x < 32 or x > 126 for x in c): raise ValueError(f"comment: {CMT_MAX} ASCII characters at most")
    b = bytearray(old); b[P("ROUTE")] = path << 4 | ssid; b[P("SYMBOL")] = CODES.index(p["symbol"]); b[P("HEMI")] = b[P("HEMI")] & 0xFC | (lat < 0) | (lon < 0) << 1
    h, o = round(abs(lat) * 6000), round(abs(lon) * 6000)
    b[P("POS"):P("POS") + DIGITS] = bytes(int(x) for x in f"{h // 6000:02}{h % 6000:04}{o // 6000:03}{o % 6000:04}")
    b[P("COMMENT_LEN")] = len(c); b[P("COMMENT"):P("COMMENT") + CMT_MAX] = c.ljust(CMT_MAX)
    return bytes(b)
def cw_decode(b):
    at, n = CW("MSG"), CW("MSG_STRIDE")
    return {f"cw{7 + i}": b[at + i * n:at + i * n + n].split(b"\0")[0].decode("ascii", "replace") for i in range(CW("MSG_COUNT"))}
def cw_encode(old, p):
    at, n, b = CW("MSG"), CW("MSG_STRIDE"), bytearray(old)
    for i in range(CW("MSG_COUNT")):
        m = p[f"cw{7 + i}"].upper().encode("ascii")
        if len(m) >= n: raise ValueError(f"a CW message has {n - 1} characters at most")
        b[at + i * n:at + i * n + n] = m.ljust(n, b"\0")
    return bytes(b)

def transfer(r, what, data=None):
    d = r.command(0x07EA, request(data is not None, what, r.ts, data or b""), 0x07EB, 5.0)
    if d[0] == 2 and what != "call": raise SystemExit(f"{TARGETS[what][0].decode()} is not installed, or is of another version")
    if d[0]: raise SystemExit("refused: " + ia.status_text(d[0]))
    return d[2:2 + d[1]]
def main():
    if len(sys.argv) < 3 or sys.argv[2] not in ("show", "set"): raise SystemExit(__doc__)
    r = ia.Radio(sys.argv[1]); print(r.hello())
    want = dict(a.split("=", 1) for a in sys.argv[3:])
    unknown = set(want) - {"call", "ssid", "path", "symbol", "lat", "lon", "comment", "cw7", "cw8", "cw9"}
    if unknown: raise SystemExit("unknown: " + " ".join(sorted(unknown)))
    groups = {"call": {"call"}, "aprs": {"ssid", "path", "symbol", "lat", "lon", "comment"}, "cwmem": {"cw7", "cw8", "cw9"}}
    for what, keys in groups.items():
        mine = {k: v for k, v in want.items() if k in keys}
        if sys.argv[2] == "set" and not mine: continue
        try: old = transfer(r, what)
        except SystemExit as e:
            if sys.argv[2] == "set": raise
            print(e); continue
        if what == "call":
            if mine: old = transfer(r, what, mine["call"].upper().encode("ascii").ljust(CALL, b"\0")[:CALL])
            print("call =", old.split(b"\0")[0].decode("ascii", "replace") or "(empty)"); continue
        dec, enc = (aprs_decode, aprs_encode) if what == "aprs" else (cw_decode, cw_encode)
        if mine:
            try: old = transfer(r, what, enc(old, {**dec(old), **mine}))
            except ValueError as e: raise SystemExit(e)
        for k, v in dec(old).items():
            print(k, "=", f"{v:.5f}" if isinstance(v, float) else v)
if __name__ == "__main__":
    main()
