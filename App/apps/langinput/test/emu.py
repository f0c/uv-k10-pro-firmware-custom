#!/usr/bin/env python3
"""Lang Input in the screenshot emulator, with the firmware's own language functions and a small pack.
    python emu.py [directory for screenshots]"""
import os, random, struct, sys
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True; sys.path[:0] = [os.path.join(HERE, "../.."), os.path.join(ROOT, "tools")]
import app_screenshot as sc, k10_lang as L
from unicorn import UC_HOOK_CODE
OUT = sys.argv[1] if len(sys.argv) > 1 else None; bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
R = random.Random(5); abc = "福州中继台频道一二三é"
G = lambda n: {c: tuple(R.randrange(1, 1 << n) if k < (5 if c == "é" else n) else 0 for k in range(n)) for c in abc}
PACK = L.pack("zh", 1, [("TEXT", L.pack_text({"app/Input": "中台", "ime/38": "福州é", "ime/9": "中继台频道一", "ime/9*": "二三"})), ("GL12", L.pack_glyphs(G(12), 12)), ("GL08", L.pack_glyphs(G(8), 8))])
class App(sc.Emu):
    def __init__(self, name, keys, pack=PACK):
        self.name, self.got, self.flash = name, None, pack
        ks = [(500. + 200 * i, sc.KEYS[k], 100.) for i, k in enumerate(keys.split())]
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"), dict(shots=[("end", 700 + 200 * len(ks))], keys=ks))
        if pack:            # as K10_LANG_Check leaves it
            at = L.Pack(pack).at; self.u.mem_write(self.fw["gText"], struct.pack("<I", L.BASE + at["TEXT"][0])); self.u.mem_write(self.fw["gGlyphs"], struct.pack("<II", L.BASE + at["GL12"][0], L.BASE + at["GL08"][0]))
        a = self.fw["PY25Q16_ReadBufferPhysical"] & ~1; self.u.mem_write(a, b"\x70\x47"); self.u.hook_add(UC_HOOK_CODE, self.rd, begin=a, end=a + 1)
        self.run()
    def rd(self, u, *_): at, p, n = self.r(0) - L.BASE, self.r(1), self.r(2); u.mem_write(p, self.flash[at:at + n].ljust(n, b"\xff"))
    def on_stub(self, u, addr, size, data):
        if self.stubs.get(addr) == "k10_aprs" and self.r(0) & 0xFF == 23:
            n = self.r(2) & 0xFFFF
            if self.name is None: self.ret(-1)
            elif n: self.got = bytes(u.mem_read(self.r(1), n)).decode(); self.ret(n)
            else: u.mem_write(self.r(1), self.name.encode().ljust(10).ljust(16, b"\0")); self.ret(10)
        else: super().on_stub(u, addr, size, data)
def t(name, keys, want, out, what, **k):
    a = App(name, keys, **k); check(a.got == want and a.returned == out, f"{what}: {a.got!r}"); return a
t("", "3 8 MENU 3 8 DOWN MENU MENU", "福州", True, "two characters, the second the next candidate")
t("R ", "9 DOWN DOWN DOWN DOWN DOWN DOWN MENU MENU", "R二", True, "past the last one: the next page, after what was there")
t("", "9 STAR DOWN DOWN DOWN UP UP MENU MENU", "一", True, "no page after the last; back to the page before")
t("", "9 9 EXIT MENU MENU", "中", True, "EXIT: the last key goes")
t("福é", "EXIT EXIT 3 8 MENU MENU", "福", True, "  then the characters, whole")
t("", "3 8 MENU 3 8 MENU 3 8 MENU 3 8 MENU 3 8 MENU 3 8 MENU EXIT EXIT MENU", "福福福福福", True, "15 bytes, no more")
t("", "EXIT", None, True, "nothing typed: out, unchanged"); t(None, "3 8 MENU EXIT EXIT", None, True, "opened from Apps")
a = t("AB", "3 8 MENU", None, False, "no pack: nothing to choose, still there", pack=b"")
a = App("福州", "9 DOWN")
def area(fb, l, x0, x1): return bytes(fb[l][x0:x1])
S = L.Screen(L.Pack(PACK)); S.text("福州", 0, 0, 1); S.text("中继台频道一", 0, 0, 4)
fb = [bytes(a.u.mem_read(a.fb + 128 * l, 128)) for l in range(7)]
check(fb[1][:24] == bytes(S.fb[2][:24]) and fb[4][:12] == bytes(S.fb[5][:12]) and fb[4][24:72] == bytes(S.fb[5][24:72]) and fb[4][12:24] == bytes(v ^ 0xFE for v in S.fb[5][12:24]), "drawn by the firmware, the candidate marked")
if OUT: os.makedirs(OUT, exist_ok=True); sc.png(a.taken[-1][2], os.path.join(OUT, "langinput.png"), scale=5)
print("failed:" if bad else "all passed", bad or ""); sys.exit(bad > 0)
