#!/usr/bin/env python3
"""Language packs (App/k10_lang.c, the printing in ui/helper.c, channel names, the edit box): the firmware's
code on this computer, against packs made here and the reader and drawing of tools/k10_lang.py. No font needed."""
import ctypes, os, random, re, struct, subprocess, sys, tempfile, zlib
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../.."))
sys.path.insert(0, ROOT + "/tools"); sys.dont_write_bytecode = True
import k10_lang as L
src = lambda f: open(f"{ROOT}/App/{f}").read()
def func(s, sig): i = s.index(sig); return s[i:s.index("\n}\n", i) + 3]
h, st, me, ac, lang = src("ui/helper.c"), src("settings.c"), src("app/menu.c"), src("app/action.c"), src("k10_lang.c")
C = r"""
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#define ENABLE_K10
#define ENABLE_K10_LANG
#define LCD_WIDTH 128u
#define FONT_SMALL_WIDTH 6u
#define FONT_SMALL_PITCH 6u
#define MB_OK 0
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#define FW_ASSETS_Read(s, d, n) memcpy(d, s, n)
uint8_t flash[0x400000], frame[8 + 7 * 128 + 8]; int reads;
#define gFrameBuffer ((uint8_t (*)[128])(frame + 8))
uint8_t gFontSmallK10[95][5], big[94][14];
static void FONT_DrawBigGlyph(uint8_t g, uint8_t *t, uint8_t *b) { memcpy(t, big[g], 7); memcpy(b, big[g] + 7, 7); }
static void PY25Q16_ReadBufferPhysical(uint32_t a, void *p, uint32_t n) { reads++; if (a + n <= sizeof flash) memcpy(p, flash + a, n); }
static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { PY25Q16_ReadBufferPhysical(a, p, n); }
static void PY25Q16_WriteBuffer(uint32_t a, const void *p, uint32_t n, bool x) { memcpy(flash + a, p, n); }
static int MB_ExternalFlashCrc32(uint32_t a, uint32_t n, uint32_t *c) { uint32_t r = ~0u; while (n--) { r ^= flash[a++]; for (int i = 0; i < 8; i++) r = r >> 1 ^ (r & 1 ? 0xEDB88320u : 0); } *c = ~r; return 0; }
static bool RADIO_CheckValidChannel(uint16_t c, bool x, int y) { return c != 999; }
void UI_PrintStringBuffer(const char *pString, uint8_t *buffer, const uint8_t *font);
""" + "\n".join(l for l in re.sub(r'#include [^\n]*', "", src("k10_lang.h") + lang).split("\n")) + "".join(
    func(h, s) for s in ("void UI_PrintStringBuffer(", )) + "void UI_PrintString" + func(h, "(const char *pString, uint8_t Start, uint8_t End, uint8_t Line, uint8_t Width)\n#endif\n{").replace("#endif\n", "", 1) \
  + func(h, "void UI_PrintStringSmall(const char") + func(st, "static void FetchName(") + func(st, "void SETTINGS_FetchChannelName(char").split("#else")[0] + func(st, "void SETTINGS_FetchChannelNameLong(") + func(st, "void SETTINGS_SaveChannelName(") \
  + "char edit[17]; int edit_index;\n" + func(me, "static bool edit_put(") + "int put(const char *c, int n) { return edit_put(c, n); }\nstatic char *gInputText; void input(int on) { gInputText = on ? edit : 0; }\n" + func(ac, "int ACTION_AppText(")
d = tempfile.mkdtemp(); open(d + "/a.c", "w").write(C)
subprocess.check_call(["cc", "-std=gnu11", "-w", "-g", "-funsigned-char", "-fsanitize=undefined", "-fsanitize-undefined-trap-on-error", "-shared", "-fPIC", "-o", d + "/a.so", d + "/a.c"])
F = ctypes.CDLL(d + "/a.so"); F.K10_LANG_Text.restype = ctypes.c_char_p; F.K10_LANG_Width.restype = ctypes.c_uint8
flash = (ctypes.c_uint8 * 0x400000).in_dll(F, "flash"); frame = (ctypes.c_uint8 * (16 + 7 * 128)).in_dll(F, "frame")
L.Screen.ascii("A", 8); small = L.Screen.fonts[3]
ctypes.memmove(ctypes.byref(ctypes.c_uint8.in_dll(F, "gFontSmallK10")), b"".join(bytes(r) for r in small), 5 * len(small))
ctypes.memmove(ctypes.byref(ctypes.c_uint8.in_dll(F, "big")), b"".join(bytes(sum(L.Screen.ascii(chr(33 + i), 8), [])) for i in range(94)), 94 * 14)
bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
R = random.Random(7)
def glyphs(chars, size):      # letters narrow, the rest on the grid
    return {c: tuple(R.randrange(1, 1 << size) if k < (5 if ord(c) < 0x2E80 else size) else 0 for k in range(size)) for c in chars}
def make(tag, texts, chars, pages={}):
    return L.pack(tag, 3, [("TEXT", L.pack_text({**texts, **{"ime/" + k: v for k, v in pages.items()}})), ("XXXX", b"new one"), ("GL12", L.pack_glyphs(glyphs(chars, 12), 12)), ("GL08", L.pack_glyphs(glyphs(chars, 8), 8)), ("INFO", b"test")])
def install(data, n=None): flash[L.BASE:L.BASE + L.SIZE] = [255] * L.SIZE; flash[L.BASE:L.BASE + len(data)] = data; F.K10_LANG_Check(1)
CL = {c: L.key(c + "/") for c in ("menu", "cat", "val", "msg", "app", "ime", "name")}
hdr = src("k10_lang.h") + src("apps/app_api.h")
check(all(int(v, 16) == L.key(n) for v, n in re.findall(r'define \w+\s+0x(\w+)u\s+/\* "(\w+/)"', hdr)) and len(re.findall(r'define \w+\s+0x(\w+)u\s+/\* "(\w+/)"', hdr)) == 7, "the class keys in k10_lang.h and app_api.h")
def text(c, t, size=64):
    b = ctypes.create_string_buffer(b"\xaa" * 80, 80); r = F.K10_LANG_Text(ctypes.c_uint32(CL[c]), t.encode(), b, size)
    assert b.raw[size:] == b"\xaa" * (80 - size); return r.decode("utf-8", "replace")
en = L.english(); check(len({L.key(f"{c}/{t}") for c, t in en}) == len(en) > 200, f"{len(en)} English texts, each with its own key")
check({"SURE?", "WAIT!", "items", "MENU", "Press EXIT", "INSTALL APP", "BEACON SENT", "UNLOCK KEYBOARD"} <= {t for c, t in en if c == "msg"}, "  the messages are among them")
# what the tool says must be in the firmware is what the firmware looks up: every literal it has
samples = {"zh": "中文菜单功率信道扫描确定取消", "ja": "日本語メニュー設定ひらがな", "de": "äöüßÄÖÜ", "ru": "МенюМощностьКаналыабвгд", "ko": "한국어메뉴설정"}
for tag, s in samples.items():
    tx = {f"{c}/{t}": "".join(R.choice(s) for _ in range(R.randint(1, 4))) for c, t in en}
    install(make(tag, tx, set(s))); P = L.Pack(bytes(flash[L.BASE:L.BASE + L.SIZE]))
    check(P.ok and P.tag == tag and all(text(c, t) == tx[f"{c}/{t}"] == P.text(c, t) for c, t in en) and text("menu", "Nope") == "Nope" and text("cat", "Step") == "Step", f"{tag}: every translation, English for what is not there")
    same = over = 0
    for i in range(400):
        t = "".join(R.choice(s + "Ab9 .~é" + "龘") for _ in range(R.randint(0, 22)))
        pitch, x, line = R.choice((6, 8, 8, 10)), R.choice((0, 0, 9, 50, 66)), R.randint(0, 5); end = R.choice((0, 127, 118))
        ctypes.memset(frame, 0, len(frame))
        (F.UI_PrintString(t.encode(), x, end, line, pitch) if pitch >= 8 else F.UI_PrintStringSmall(t.encode(), x, end, line, None))
        S = L.Screen(P); S.text(t, x, end, line, pitch); got, want = bytes(frame[8:8 + 7 * 128]), b"".join(bytes(r) for r in S.fb[1:])
        # the last ASCII letter of a line may reach one column over the edge, as it always did
        g = bytearray(got); w = bytearray(want)
        for p in range(7): g[p * 128] = w[p * 128] = 0
        same += g == w; over += any(frame[:8]) or any(frame[8 + 7 * 128 + 1:])
    check(same == 400 and not over, f"  400 texts drawn as in the tool's preview ({same}), none outside the screen")
# cut, in place, damaged
install(make("zh", {"msg/A": "中文菜单", "msg/long": "x" * 40}, set("中文")))
check([text("msg", "A", n) for n in (4, 5, 6, 7, 8)] == ["中", "中", "中", "中文", "中文"], "a text is cut between characters")
b = ctypes.create_string_buffer(b"A", 20); F.K10_LANG_Text(ctypes.c_uint32(CL["msg"]), b, b, 20); check(b.value.decode() == "中文菜单", "translated in place")
good = make("zh", {"msg/A": "中"}, set("中"))
def english_after(data): install(data); return text("msg", "A") == "A"
check(not english_after(good), "a good pack"); check(english_after(b""), "no pack: English")
n = 0
for i in list(range(0, 32)) + R.sample(range(32, len(good)), 200):
    w = bytearray(good); w[i] ^= 1 << R.randrange(8); n += english_after(w) or i in (5, 6, 7)
check(n == 232, "a bit wrong anywhere (but the minor and the pack version): English")
check(english_after(good[:200] + b"\xff" * 300), "half a pack: English"); huge = bytearray(good); huge[8:12] = struct.pack("<I", 0xFFFFFF00); check(english_after(huge), "an impossible length: English")
install(good[:40] + b"\0\0" + good[42:]); F.K10_LANG_Check(0); flash[L.BASE:L.BASE + 4] = b"none"; F.K10_LANG_Check(0); check(text("msg", "A") == "A", "at the start: the header alone is looked at, none: English"); install(good); F.K10_LANG_Check(0); check(text("msg", "A") == "中", "  a good one")
# written by the host: header last
install(good); new_ = make("zh", {"msg/A": "文"}, set("文")); ok = True
def host(at, data): flash[L.BASE + at:L.BASE + at + len(data)] = data; F.K10_LANG_Written(L.BASE + at, len(data))
host(0, b"\xff" * 32); ok &= text("msg", "A") == "A"
for i in range(32, len(new_), 128): host(i, new_[i:i + 128]); ok &= text("msg", "A") == "A"
host(0, new_[:32]); check(ok and text("msg", "A") == "文", "written by the host: English meanwhile, the new pack with its header")
F.K10_LANG_Written(0x200000, 128); F.K10_LANG_Written(L.BASE - 128, 128); check(text("msg", "A") == "文", "  other writes do not matter")
host(0, b"\xff" * 32); check(text("msg", "A") == "A", "  header erased: English")
# channel names
def raw(c, b): flash[0x4000 + c * 16:0x4010 + c * 16] = b.ljust(16, b"\0")
def name(c, long=True):
    b = ctypes.create_string_buffer(b"\xaa" * 20, 20); (F.SETTINGS_FetchChannelNameLong if long else F.SETTINGS_FetchChannelName)(b, c); assert b.raw[16 if long else 11:] == b"\xaa" * (4 if long else 9); return b.value.decode("utf-8", "replace")
for b, want in ((b"REPEATER 1", "REPEATER 1"), (b"REPEATER 1JUNK56", "REPEATER 1"), (b"ABC       ", "ABC"), (b"\xff" * 16, ""), (b"AB\xff\xff", "AB"), (b"", ""), (b"AB\0\xe4\xb8\xad", "AB")):
    raw(3, b); check(name(3) == name(3, False) == want, f"channel name {b!r}: {want!r}, as before")
for t, short in (("中文中文中", "中文中"), ("福州中继1", "福州中"), ("Köln DB0XX", "Köln DB0X"), ("A中", "A中"), ("Канал 7", "Канал")):
    F.SETTINGS_SaveChannelName(3, t.encode()); check(name(3) == t and name(3, False) == short, f"  {t}: {name(3)}, in 10 bytes {name(3, False)}")
F.SETTINGS_SaveChannelName(3, "ABCDEFGHIJKL".encode()); check(name(3) == "ABCDEFGHIJ" and not any(flash[0x4000 + 58:0x4000 + 64]), "  ASCII: 10 characters"); check(name(999) == "", "  no channel")
F.SETTINGS_SaveChannelName(3, "中文中文中文".encode()); check(name(3) == "中文中文中", "  cut between characters")
# the edit box
edit = (ctypes.c_char * 17).in_dll(F, "edit"); at = ctypes.c_int.in_dll(F, "edit_index")
def typed(start, steps):
    edit.value = start.encode().ljust(10); at.value = 0; r = []
    for s in steps:
        c = s.encode(); r.append(bool(F.put(c, len(c)))); assert 10 <= len(edit.value) <= 15; edit.value.decode()
        if r[-1]: at.value += len(c)
    return edit.value.decode(), r
check(typed("", "ABC") == ("ABC       ", [True] * 3), "edit box: ASCII"); check(typed("", "中文中文中") == ("中文中文中", [True] * 5), "  five characters of three bytes fill it")
check(typed("中文中文中", "AB")[0] == "AB中文中", "  one over another, of another size"); check(typed("ABCDEFGHIJ", "中") == ("中BCDEFGHIJ", [True]) and typed("ABCDEFGHIJ", "中文中")[1] == [True, True, False], "  no room: refused, nothing lost")
F.input(0); b = ctypes.create_string_buffer(16); check(F.ACTION_AppText(b, 0) == -1, "text for an app: none asked for")
F.input(1); edit.value = b"AB        "; check(F.ACTION_AppText(b, 0) == 10 and b.value == b"AB        ", "  given"); t = "中文中文中文".encode()
check(F.ACTION_AppText(t, len(t)) == 15 and edit.value.decode() == "中文中文中" and F.ACTION_AppText(b"Z", 1) == 10 and edit.value == b"Z         ", "  and taken back, cut and padded")
# the preview is made, if Pillow is there
try: import PIL
except ImportError: PIL = None
if PIL:
    import types; open(d + "/p.k10lang", "wb").write(make("zh", {"menu/Step": "中文", "cat/Scan": "中", "msg/MENU": "文"}, set("中文"))); L.preview(types.SimpleNamespace(file=d + "/p.k10lang", out=d + "/p.png")); check(os.path.getsize(d + "/p.png") > 5000, "the tool: preview")
# the tool: what it refuses
check(all(L.fits(*x) for x in (("menu", "Step", "一二三四五"), ("cat", "Scan", "一二三四五六"), ("val", "ON", "一二三四五六七"), ("msg", "BUSY", "一二三四五六七八"), ("menu", "Step", "Schrittweite"))), "the tool: too wide")
check(not any(L.fits(*x) for x in (("menu", "Step", "一二三四"), ("cat", "Scan", "扫描"), ("val", "ON", "开"), ("msg", "UPDATE FIRMWARE", "请升级固件"))), "  and what fits")
print("failed:" if bad else "all passed", bad or ""); sys.exit(bool(bad))
