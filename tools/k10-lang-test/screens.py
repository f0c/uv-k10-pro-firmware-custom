#!/usr/bin/env python3
"""The built firmware (build/K10/f4hwn.k10.elf) in an emulator: its menu, status bar and channel name editor
with a language pack in the flash, worked with its own key handler.
    python screens.py [PACK.k10lang] [directory for pictures]     needs unicorn; without a pack one is made here"""
import os, random, struct, sys, zlib
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../..")
sys.dont_write_bytecode = True; sys.path[:0] = [os.path.join(ROOT, "App/apps"), os.path.join(ROOT, "tools")]
import app_screenshot as sc, k10_lang as L
from unicorn import *
from unicorn.arm_const import *
args = [a for a in sys.argv[1:] if not a.endswith(".k10lang")]; OUT = args[0] if args else None
packs = [a for a in sys.argv[1:] if a.endswith(".k10lang")]; bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
class Radio:
    def __init__(self, pack=b""):
        self.flash = bytearray(b"\xff" * 0x400000); self.flash[L.BASE:L.BASE + len(pack)] = pack
        u = self.u = Uc(UC_ARCH_ARM, UC_MODE_THUMB | UC_MODE_MCLASS)
        for a, n in ((sc.FLASH, sc.FLASH_SZ), (sc.RAM, sc.RAM_SZ), (0x40000000, 0x30000), (0x50000000, 0x2000), (0xE0000000, 0x100000), (0x1FFF0000, 0x10000), (0x30000000, 0x1000), (0, 0x1000)): u.mem_map(a, n)
        segs, self.fw, _ = sc.load_segments(u, os.path.join(ROOT, "build/K10/f4hwn.k10.elf"))
        for a, d in segs: u.mem_write(a, d)
        self.input = None                   # what the input app gives back
        stub = {"PY25Q16_ReadBufferPhysical": self.rd, "PY25Q16_ReadBuffer": self.rdl, "PY25Q16_WriteBuffer": self.wr, "MB_ExternalFlashCrc32": self.crc,
                "APP_LaunchOverlayShortcut": self.app, "RADIO_CheckValidChannel": lambda: 1, **dict.fromkeys(("ST7565_BlitFullScreen", "ST7565_BlitStatusLine", "ST7565_BlitLine", "BACKLIGHT_TurnOn", "APP_WaitKeyRelease"), lambda: 0)}
        stub.update((n, lambda: 0) for n in self.fw if n.startswith(("SPI_WriteByte", "ST7565_Blit", "ST7565_WriteByte")))
        self.stub = {}
        for n, f in stub.items():
            if n in self.fw: a = self.fw[n] & ~1; u.mem_write(a, b"\x70\x47"); self.stub[a] = f; u.hook_add(UC_HOOK_CODE, self.hook, begin=a, end=a + 1)
            elif n.startswith(("PY", "MB", "APP_L")): sys.exit(n + ": not in the firmware under this name")
        self.call("K10_LANG_Check", 0)
    def hook(self, u, a, n, _):
        v = self.stub[a]()
        if v is not None: u.reg_write(UC_ARM_REG_R0, v & 0xFFFFFFFF)
    def r(self, i): return self.u.reg_read((UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3)[i])
    def rd(self): self.u.mem_write(self.r(1), bytes(self.flash[self.r(0):self.r(0) + self.r(2)]))
    def rdl(self): a = self.r(0); a += 0xC0000 if a < 0x20000 else 0; self.u.mem_write(self.r(1), bytes(self.flash[a:a + self.r(2)]))
    def wr(self): a = self.r(0); a += 0xC0000 if a < 0x20000 else 0; self.flash[a:a + self.r(2)] = self.u.mem_read(self.r(1), self.r(2))
    def crc(self): self.u.mem_write(self.r(2), struct.pack("<I", zlib.crc32(self.flash[self.r(0):self.r(0) + self.r(1)]))); return 0
    def app(self):
        self.asked = self.r(0) & 255
        if self.input is None: return 2             # APP_ERR_MAGIC: none installed
        p = struct.unpack("<I", self.u.mem_read(self.fw["gInputText"], 4))[0]; self.given = bytes(self.u.mem_read(p, 16)).split(b"\0")[0]
        self.u.mem_write(p, self.input.encode().ljust(10)[:15].ljust(16, b"\0")); return 0
    def call(self, name, *a):
        u = self.u; u.mem_write(0x30000000, b"\x00\xbf\x00\xbf"); u.reg_write(UC_ARM_REG_SP, sc.RAM + sc.RAM_SZ - 16); u.reg_write(UC_ARM_REG_LR, 0x30000001)
        for r, v in zip((UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3), a): u.reg_write(r, v)
        u.emu_start(self.fw[name] | 1, 0x30000000, count=20000000); pc = u.reg_read(UC_ARM_REG_PC); assert pc == 0x30000000, f"{name} stuck at {pc:#x}, in " + max((a, n) for n, a in self.fw.items() if sc.FLASH <= a <= pc)[1]
        return u.reg_read(UC_ARM_REG_R0)
    def set(self, n, v, f="<B"): self.u.mem_write(self.fw[n], struct.pack(f, v))
    def get(self, n, f="<B"): return struct.unpack(f, self.u.mem_read(self.fw[n], struct.calcsize(f)))[0]
    def screen(self):
        self.call("UI_DisplayMenu"); self.call("UI_DisplayStatus")
        return bytes(self.u.mem_read(self.fw["gStatusLine"], 128)) + bytes(self.u.mem_read(self.fw["gFrameBuffer"], 128 * 7))
    def key(self, k, held=False):
        code = sc.KEYS[k]; self.call("MENU_ProcessKeys", code, 1, 0)
        if held: self.call("MENU_ProcessKeys", code, 1, 1)
        self.call("MENU_ProcessKeys", code, 0, int(held))
    def text(self): return bytes(self.u.mem_read(self.fw["edit"], 17)).split(b"\0")[0].decode()
shots = []
def shot(r): s = r.screen(); shots.append(s); return s
def drawn(P, t, x, end, line, pitch): s = L.Screen(P); s.text(t, x, end, line, pitch); return [bytes(b) for b in s.fb]
def name(P, t, w):                  # the current name of the list: inverted with a CJK pack
    s = L.Screen(P); s.text(t, P.large, 0, 2, 8)
    if P.large: s.fb[3][:w] = bytes(v ^ 0xFE for v in s.fb[3][:w]); s.fb[4][:w] = bytes(v ^ 0xFF for v in s.fb[4][:w])
    return [bytes(b) for b in s.fb]
def has(got, want, lines, x0, x1): return all(got[(l + 1) * 128 + x0:(l + 1) * 128 + x1] == want[l + 1][x0:x1] for l in lines)

if "K10_LANG_Check" not in sc.load_segments(Uc(UC_ARCH_ARM, UC_MODE_THUMB | UC_MODE_MCLASS), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"))[1]: print("built without ENABLE_K10_LANG: nothing to test"); sys.exit(0)
en = L.english(); R = random.Random(3)
if packs: data = open(packs[0], "rb").read()
else:
    abc = "菜单名字功率信道扫描确定"; G = lambda n: {c: tuple(R.randrange(1, 1 << n) for _ in range(n)) for c in abc}
    data = L.pack("zh", 1, [("TEXT", L.pack_text({f"{c}/{t}": "".join(R.choice(abc) for _ in range(3)) for c, t in en})), ("GL12", L.pack_glyphs(G(12), 12)), ("GL08", L.pack_glyphs(G(8), 8))])
P = L.Pack(data); assert P.ok
menus = L.re.findall(r"MENU_ITEM\(" + L.STR, L.preprocess(L.source("ui/menu_list.def"), L.flags())); cats = [t for c, t in en if c == "cat"]
r, e = Radio(data), Radio()
for x in (r, e): x.set("gScreenToDisplay", 1); x.set("gF_LOCK", 1); x.set("gMenuLevel", 0); x.call("UI_MENU_BuildCategoryScreen")
n = r.get("gMenuListCount"); ok = st = 0
for i in range(n):
    r.set("gMenuCursor", i); e.set("gMenuCursor", i); s = shot(r); e.screen(); t = cats[r.u.mem_read(r.fw["gCatOrder"] + i, 1)[0]]
    ok += has(s, name(P, P.text("cat", t), 64), (2, 3), 0, 60)
check(n == len(cats) and ok == n, f"{ok} of {n} categories in the pack's language")
for x in (r, e): x.set("gMenuLevel", 1); x.set("gMenuCategory", len(cats) - 1); x.call("UI_MENU_BuildView"); x.set("gIsInSubMenu", 0)
for i in range(len(cats)):
    for x in (r, e): x.set("gMenuCategory", i); x.set("gMenuLevel", 1); x.call("UI_DisplayStatus")
    t = P.text("cat", cats[i]); got = bytes(r.u.mem_read(r.fw["gStatusLine"], 35))
    if P.large: st += got == bytes(e.u.mem_read(e.fw["gStatusLine"], 35)) and any(got)
    elif L.wide(t): st += (lambda w: got == bytes(v ^ 255 for v in drawn(P, t, 1, 0, -1, 6)[0][:w]) + bytes(35 - w))(min(35, 1 + L.width(t, 6, {c: P.glyph(c, 8) for c in t if ord(c) > 127})))
    else: st += any(got)
check(st == len(cats), f"{st} of {len(cats)} in the status bar"); r.set("gMenuCategory", len(cats) - 1)
n = r.get("gMenuListCount"); ok = eng = 0; E = L.Pack(data); E.large = 0; where = {}
for i in range(n):
    t = menus[r.u.mem_read(r.fw["gMenuIndices"] + i, 1)[0]]; where[t] = i
    for x in (r, e): x.set("gMenuCursor", i); x.set("gSubMenuSelection", 0, "<I")
    ok += has(shot(r), name(P, P.text("menu", t), 48), (2, 3), 0, 48); eng += has(e.screen(), name(E, t, 48), (2, 3), 0, 48)
check(n > 60 and ok == n, f"{ok} of {n} menus in the pack's language"); check(eng == n, "  without a pack in English")
# the channel name editor
CH = 0xC4000
for x, what in ((e, "no pack, no input app"), (r, "pack and input app")):
    x.flash[CH:CH + 16] = b"OLD".ljust(16, b"\0"); x.set("gMenuCursor", where["ChName"]); x.set("gSubMenuSelection", 0, "<I"); x.set("edit_index", -1, "<i")
    x.key("MENU"); x.key("MENU"); check(x.text() == "OLD       " and x.get("edit_index", "<i") == 0, what + ": ChName opens the name")
    x.key("2"); x.key("MENU"); x.key("UP"); x.screen(); check(x.text()[0] in "aA" and x.text()[1] != "L", "  letters and up/down: " + x.text())
    x.input = None if x is e else "福州中继1"; x.key("F"); x.key("F"); shot(x)
    if x is e: check(x.asked == 10 and x.get("edit_is_uppercase") == 0 and x.get("edit_index", "<i") == 1, "  F twice: capitals, small again, the cursor stays")
    else:
        check(x.given.decode() == "a" + x.given.decode()[1:] and x.text() == "福州中继1" and x.get("edit_index", "<i") == 0, "  F twice: the app, " + x.text())
        x.key("MENU"); x.key("MENU"); check(x.get("edit_index", "<i") == 6, "  MENU goes on by characters"); x.key("EXIT"); check(x.get("edit_index", "<i") == 3, "  EXIT back by characters")
        x.key("STAR"); check(x.text() == "福-中继1", "  a character of another size in its place: " + x.text()); shot(x)
    want = x.text().rstrip(); x.key("MENU", held=True); check(x.get("gAskForConfirmation") == 1, "  MENU held: SURE?"); shot(x)
    x.key("MENU"); shot(x); x.call("MENU_AcceptSetting") if x.get("gFlagAcceptSetting") else None      # as app.c does
    check(bytes(x.flash[CH:CH + 16]).rstrip(b" \0") == want.encode() and not x.flash[CH + 15], "  MENU: stored, " + want)
if OUT:
    from PIL import Image
    os.makedirs(OUT, exist_ok=True); c = 8; im = Image.new("1", (c * 136 + 8, (len(shots) + c - 1) // c * 72 + 8))
    for i, s in enumerate(shots):
        o = Image.new("1", (128, 64), 1); px = o.load()
        for p in range(8):
            for x in range(128):
                for y in range(8): px[x, p * 8 + y] = not s[p * 128 + x] >> y & 1
        im.paste(o, (8 + i % c * 136, 8 + i // c * 72))
    im.resize((im.width * 2, im.height * 2)).save(os.path.join(OUT, "screens.png"))
print("failed:" if bad else "all passed", bad or ""); sys.exit(bool(bad))
