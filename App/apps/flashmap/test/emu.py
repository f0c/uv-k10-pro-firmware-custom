#!/usr/bin/env python3
"""The built K10 Flash Map in the screenshot emulator (../../app_screenshot.py), on the flash image
that tools/k10-pool-test/test.py leaves with FLASH_OUT=file: walks every card and opens some dumps.
    python emu.py flash.bin [directory for screenshots]"""
import os, re, struct, sys
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True
sys.path[:0] = [os.path.join(HERE, "../..")]
import app_screenshot as sc
from unicorn import UC_HOOK_CODE, UC_HOOK_MEM_READ, UC_HOOK_MEM_WRITE
FLASH = bytearray(open(sys.argv[1], "rb").read()); OUT = sys.argv[2] if len(sys.argv) > 2 else None
bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)

class Map(sc.Emu):
    def __init__(self, keys, shots):
        self.texts, self.spi = {}, []
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"),
                         dict(shots=shots, storage={0: bytes(FLASH)}, keys=keys))
        names = [n for n, _ in sc.api_fields()]
        for n in ("print_normal", "print_tiny", "print_inverse"):
            a = struct.unpack("<I", self.u.mem_read(sc.API + 4 + 4 * names.index(n), 4))[0] & ~1
            self.u.hook_add(UC_HOOK_CODE, self.text, begin=a, end=a)
        self.u.hook_add(UC_HOOK_MEM_READ, self.sr, begin=0x40003808, end=0x4000380F)
        self.u.hook_add(UC_HOOK_MEM_WRITE, self.wr, begin=0x4000380C, end=0x4000380F)
        self.u.hook_add(UC_HOOK_MEM_WRITE, self.cs, begin=0x50000028, end=0x5000002B)
    def storage_read(self, a, n):                # the firmware maps the low 128 KiB to bank 0
        if a < 0x20000: a += 0xC0000
        return bytes(FLASH[a:a + n])
    def cs(self, *a): self.spi = []
    def wr(self, u, acc, addr, size, v, d): self.spi.append(v & 255)
    def sr(self, u, acc, addr, size, v, d):
        if addr < 0x4000380C: u.mem_write(0x40003808, struct.pack("<I", 3)); return
        s = self.spi; r = 0xFF
        if s[0] == 0x0B and len(s) > 5: r = FLASH[(s[1] << 16 | s[2] << 8 | s[3]) + len(s) - 6]
        elif s[0] == 0x35: r = 0
        u.mem_write(0x4000380C, struct.pack("<I", r))
    def text(self, u, *a):
        p, b = self.r(0), b""
        while (c := u.mem_read(p, 1)[0]): b += bytes([c]); p += 1
        self.texts.setdefault(round(self.T // 1000), []).append(b.decode("latin1"))

K = sc.KEYS
def shot(name, keys, t=3200):
    e = Map(keys, [(name, t)]).run()
    if OUT: os.makedirs(OUT, exist_ok=True); sc.png(e.taken[0][2], os.path.join(OUT, f"flashmap-{name}.png"), scale=5)
    return " | ".join(x for v in e.texts.values() for x in v)
P = lambda t, k: (t, K[k], 90)
t = shot("top", []); check(all(x in t for x in ("STOCK DATA", "CALIBRATION", "0x000000-0x01FFFF", "0x020000-0x02FFFF")), "the first cards")
t = shot("dump0", [P(600, "MENU")]); check("0000%02X" % 0 in t and " ".join("%02X" % b for b in FLASH[:8]) in t, "the stock data dumped by its physical address")
t = shot("bank0", [P(600, "3"), P(1400, "MENU")]); check(" ".join("%02X" % b for b in FLASH[0xC0000:0xC0008]) in t, "config bank 0")
t = shot("apps", [P(600, "8")]); check("A01 " in t and re.search(r"0x200000 [23][0-9A-F]{5}-", t), "the first app and its pages")
t = shot("fixed", [P(600, "9")]); check("SAT TX PIC" in t and "0x300000-0x31FFFF" in t and "0x320000-0x32FFFF" in t, "the fixed blocks")
t = shot("end", [P(600, "0"), P(1200, "UP"), P(2000, "UP")], 4500); check("POOL 256-427" in t and "0x354000-0x3FFFFF" in t and "0x340000-0x353FFF" in t, "the top of the pool, the firmware assets")
pics = [s for s in range(96) if FLASH[0x200000 + s * 4096:][:4] == b"FAP1" and struct.unpack_from("<H", FLASH, 0x200000 + s * 4096 + 18)[0] & 0x2000]
if pics:
    s = pics[0]; keys = [P(600, "8")] + [P(1200 + 250 * i, "DOWN") for i in range(s)]
    e = Map(keys, [("pic", 1200 + 250 * s + 1500)]); e.t_end = 1200 + 250 * s + 8000; e.shots = [("pic", e.t_end - 100)]; e.run()
    if OUT: sc.png(e.taken[0][2], os.path.join(OUT, "flashmap-pic.png"), scale=5)
    t = " | ".join(x for v in e.texts.values() for x in v); check("Picture container" in t and "128 KB" in t and "PIC" in t, "a picture container")
sys.exit(bad > 0)
