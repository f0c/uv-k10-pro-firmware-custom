#!/usr/bin/env python3
"""A radio with firmware 2.0 on stdin/stdout for the tests of the phone apps: u16 length, command, body -> the same.
The app pool and the firmware slots are the firmware's own functions (its tools/k10-pool-test and
tools/k10-slot-test, compiled for this computer).      radio.py FIRMWARE_REPO"""
import ctypes, os, struct, sys
sys.dont_write_bytecode = True
FW = os.path.abspath(sys.argv[1]); out = os.fdopen(os.dup(1), "wb"); os.dup2(2, 1)
def load(name, stop):
    f = f"{FW}/tools/{name}/test.py"; ns = {"__file__": f}; exec(compile(open(f).read().split(stop)[0], f, "exec"), ns); return ns
P = load("k10-pool-test", "\nn_ok = 0\n"); S = load("k10-slot-test", "\nctypes.memset(ext")
sim, F = P["Radio"](""), S["F"]; F.MB_ValidateSlot.argtypes = [ctypes.c_uint8, ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint32)]
ctypes.memset(S["ext"], 255, 0x400000); ctypes.memset(P["flash"], 255, 0x400000)
main = S["image"](3); ctypes.memmove(S["inn"], main.ljust(0x1E000, b"\xff"), 0x1E000); F.boot()
session, dead, cfg = 0x4B313050, None, {}
def run(i, d):
    global dead
    if dead is not None and i not in (1, 2):
        dead -= 1
        if dead < 0: return None
    s = d[0] if d else 0
    ts = {0x0732: 2, 0x0734: 8, 0x0760: 8, 0x0722: 2, 0x0724: 8, 0x072A: 2}.get(i)
    if ts is not None and struct.unpack_from("<I", d, ts)[0] != session: return bytes([s, 8, 0, 0])
    if i == 0x0730: st, h = sim.info(s); return bytes([s, st]) + h + b"\xff"
    if i == 0x0732: return bytes([s, sim.erase(s, d[1])])
    if i == 0x0734: o, k = struct.unpack_from("<IH", d, 2); return bytes([s, sim.write(s, o, d[12:12 + k])])
    if i == 0x0736: return bytes([s, sim.validate(s)])
    if i == 0x0760: o, k = struct.unpack_from("<IH", d, 2); return struct.pack("<BBHI", s, 0, k, o) + sim.read(s, o, k)
    if i == 0x0720: b = ctypes.create_string_buffer(64); st = F.MB_SlotInfo(s, b); return bytes([s, st]) + b.raw
    if i == 0x0722: return bytes([s, F.MB_SlotErase(s)])
    if i == 0x0724: o, k = struct.unpack_from("<IH", d, 2); return bytes([s, F.MB_SlotWrite(s, o, d[12:12 + k], k)])
    if i == 0x0726: c = ctypes.c_uint32(0); st = F.MB_ValidateSlot(s, None, ctypes.byref(c)); return struct.pack("<IBB", c.value, s, st)
    if i == 0x072A:
        r = F.MB_HostCommand(s, d[1]); a = bytes([s, r, F.MB_GetRunningSlot(), F.MB_GetActiveBank()]); S["tick"](); return a
    if i == 0x07EA:
        name = d[10:26].split(b"\0")[0]; off, n = struct.unpack_from("<HB", d, 26); data = d[34:]
        if d[0]: cfg[name] = data
        return bytes([0, n]) + cfg.get(name, bytes(n)) if name else b"\x02\0"
    # for the test only: 1 cut the link after n commands, 2 restart, 3 is the pool sound, 4 what is running inside
    if i == 1: dead = None if s == 255 else s; return b"\0\0"
    if i == 2: F.boot(); return b"\0\0"
    if i == 3:
        own = set()
        for q, (h, pages) in P["ia"].scan(sim).items():
            pic = struct.unpack_from("<H", h, 18)[0] & 0x2000
            if pages is None or len(pages) != P["ia"].needs(h) or not (pic or P["L"].launch(q) == 0) or own & {q, *pages}: return b"\1\0"
            own |= {q, *pages}
        return b"\0\0"
    if i == 4: return b"\0\0" + bytes(S["inn"][:64])
inp = sys.stdin.buffer
while True:
    h = inp.read(4)
    if len(h) < 4: break
    n, i = struct.unpack("<HH", h); r = run(i, inp.read(n))
    if i == 1 and inp: pass
    out.write(struct.pack("<H", 0xFFFF) if r is None else struct.pack("<H", len(r)) + r); out.flush()
