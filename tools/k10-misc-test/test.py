#!/usr/bin/env python3
"""Pieces of the firmware cut out of its sources and run on this computer:
 - the raw flash service of AirCopy (app_flash_ctl): what a clone may not touch on the UV-K10 Pro;
 - "clear the log" of RF Log: the log's own sectors, not the stock data at the same logical address;
 - MyCall taken from the boot message of firmware 1.x."""
import ctypes, os, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../.."))
src = lambda f: open(f"{ROOT}/App/{f}").read()
def func(s, sig): i = s.index(sig); return s[i:s.index("\n}\n", i) + 3]
o, l, t = src("apps/app_overlay.c"), src("app/rxtx_log.c"), src("settings.c")
C = r"""
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#define ENABLE_K10
enum { APP_FLASH_INFO, APP_FLASH_READ, APP_FLASH_ERASE, APP_FLASH_PROGRAM, APP_FLASH_RESTART, APP_FLASH_DISARM_RESUME, APP_FLASH_SECTOR_FLAGS, APP_FLASH_OK = 0, APP_FLASH_ERROR = -1, APP_FLASH_SECTOR_APP = 1, APP_FLASH_SECTOR_PRESERVE = 2 };
#define APP_FLASH_SECTOR_SIZE 0x1000u
#define APP_FLASH_CHUNK_MAX 256u
#define PY25Q16_TOTAL_SIZE 0x400000u
#define PY25Q16_CALIBRATION_SECTOR_BASE 0x20000u
#define MB_APP_PATCH_SCRATCH_BASE 0x17000u
#define APP_FLASH_SCRATCH_BASE (MB_APP_PATCH_SCRATCH_BASE + 0xC0000u)
#define APP_POOL_LOW_BASE 0x200000u
#define APP_POOL_LOW_PAGES 256u
#define APP_POOL_HIGH_BASE 0x354000u
#define APP_POOL_HIGH_TOP 0x400000u
typedef struct { uint32_t size, bank_base, scratch_base; uint16_t sector_size, chunk_max; } app_flash_info_t;
static struct { bool app_running; uint32_t flash_owned[14]; } app_state = { true };
uint8_t touched[1024]; static uint8_t flash[0x400000];
static uint32_t PY25Q16_MapAddress(uint32_t a) { return a < 0x20000u ? a + 0xC0000u : a; }
static void PY25Q16_SectorErasePhysical(uint32_t a) { touched[a >> 12]++; memset(flash + a, 255, 4096); }
static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { touched[a >> 12]++; touched[(a + n - 1) >> 12]++; memcpy(flash + a, p, n); }
static void PY25Q16_ReadBufferPhysical(uint32_t a, void *p, uint32_t n) { memcpy(p, flash + a, n); }
static int32_t app_journal_disarm(void) { return 0; } static void NVIC_SystemReset(void) {}
#define SETTINGS_MY_CALL_LEN 10
#define SETTINGS_MY_CALL_ADDR 0xA190u
#define SETTINGS_BOOT_MESSAGE_LINE1_ADDR 0xA0C8u
static uint8_t cfg[0x10000]; int saved;
static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { memcpy(p, cfg + a, n); }
static void SETTINGS_SaveMyCall(const char *c) { saved++; memcpy(cfg + SETTINGS_MY_CALL_ADDR, c, 10); }
#define RXTX_LOG_FLASH_BASE 0x018000u
#define RXTX_LOG_FLASH_SECTOR_SIZE 0x1000u
#define RXTX_LOG_FLASH_SECTOR_COUNT 8u
static void RXTX_LOG_ResetActiveSession(void) {} static void RXTX_LOG_ResetLogCounters(void) {}
""" + "".join(func(o, "static " + f) for f in ("bool app_flash_range_ok(", "bool app_flash_own(", "bool app_flash_owned_sector(uint32_t address)\n", "int32_t app_flash_sector_flags(uint32_t address)\n", "bool app_flash_protected_touched(", "int32_t app_flash_ctl(uint8_t op, uint32_t address, void *buffer,\n                             uint16_t size)\n{")) \
  + func(l, "static void RXTX_LOG_Clear(void)\n{") + func(t, "void SETTINGS_K10_AdoptMyCall(void)\n{") + r"""
int ctl(int op, uint32_t a, void *p, int n) { return app_flash_ctl(op, a, p, n); } void clear_log(void) { memset(touched, 0, sizeof touched); RXTX_LOG_Clear(); }
void own(int page) { app_state.flash_owned[page / 32] |= 1u << page % 32; }
int adopt(const char *line, const char *call, char *out) { memset(cfg, 255, sizeof cfg); memcpy(cfg + 0xA0C8, line, 16); memcpy(cfg + 0xA190, call, 10); saved = 0; SETTINGS_K10_AdoptMyCall(); memcpy(out, cfg + 0xA190, 10); return saved; }
"""
d = tempfile.mkdtemp(); open(d + "/a.c", "w").write(C.replace("#ifdef APP_FLASH_RW", "#if 1"))
subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-o", d + "/a.so", d + "/a.c"]); F = ctypes.CDLL(d + "/a.so"); bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
KEEP = [*range(0, 0x30), 0xD0, 0xE0, 0x1FF]; SCRATCH = 0xD7
for p in (5, 300): F.own(p)
APP = [0x200 + 5, 0x3FF - (300 - 256)]
buf = ctypes.create_string_buffer(b"\x55" * 256, 256); T = (ctypes.c_uint8 * 1024).in_dll(F, "touched")
er = [s for s in range(1024) if F.ctl(2, s << 12, None, 0) == 0]
check(sorted(set(range(1024)) - set(er)) == sorted(KEEP + APP), "erased by a full clone: everything but the stock data, calibration, its mirror, the K10 data, the device info and the running app")
check(not any(T[s] for s in KEEP + APP), "  and those are not touched"); check(all(F.ctl(3, s << 12, buf, 64) for s in KEEP + APP), "  nor programmed")
check(F.ctl(3, 0x30000 - 0, buf, 64) == 0 and F.ctl(3, 0xD0000 - 32, buf, 64) != 0 and F.ctl(3, 0x1FF000 - 1, buf, 2) != 0, "  not from the sector before either")
check(all(F.ctl(6, s << 12, None, 0) & 2 for s in KEEP + [SCRATCH]) and not any(F.ctl(6, s << 12, None, 0) & 2 for s in range(1024) if s not in KEEP + [SCRATCH]), "both radios count them as equal: not sent")
i = (ctypes.c_uint32 * 4)(); check(F.ctl(0, 0, i, 16) == 0 and i[0] == 0x400000 and i[1] == 0xC0000 and i[2] == 0xD7000, "the workspace is 0x0D7000, channels and settings at 0x0C0000")
check(F.ctl(2, 0xD7000, None, 0) == 0, "  and may be erased")
F.clear_log(); check([s for s in range(1024) if T[s]] == list(range(0xD8, 0xE0)), "RF Log, clear: 0x0D8000-0x0DFFFF alone, the stock data at 0x018000 stays")
def adopt(line, call=b"\xff" * 10):
    o = ctypes.create_string_buffer(10); n = F.adopt(line.encode().ljust(16, b"\0") if isinstance(line, str) else line, call, o); return o.raw[:10].rstrip(b"\0\xff").decode() if n else None
for a, b in (("Q0TEST", "Q0TEST"), ("q0test", "Q0TEST"), ("Q0TEST-7", "Q0TEST"), ("  Q9ABC  mobile", "Q9ABC")): check(adopt(a) == b, f"boot message {a!r}: MyCall {b}")
for a in ("", "WELCOME", "F4HWN", "K10 PRO", "K10PRO", "UV-K10", "12345", "Q0", "HELLO 73", "Q0TESTING", "Q0TEST/P"): check(adopt(a) is None, f"boot message {a!r}: not a callsign")
check(adopt(b"\xff" * 16) is None and adopt("Q0TEST", b"\0" * 10) is None and adopt("Q0TEST", b"Q9ABC\0\0\0\0\0") is None, "blank, cleared by hand, or already set: left alone")
# a key or menu line opens the app that has its shortcut, and names it when it is missing
import glob, re
ids = {n: int(v, 0) for n, v in re.findall(r"#define (APP_SHORTCUT_\w+)\s+(0x\w+)u", src("apps/app_overlay.h"))}; act = src("app/action.c")
C2 = "#include <stdint.h>\n#include <string.h>\n" + func(src("ui/helper.c"), "const char *UI_NthString(") + "#define ENABLE_K10\n#define APP_FLAG_SHORTCUT_SHIFT 8u\n#define APP_FLAG_SHORTCUT_MASK 0x0F00u\n" + "".join(f"#define {n} {v}u\n" for n, v in ids.items()) \
   + re.search(r"#ifdef ENABLE_K10\n#define APP_SHORTCUT_COUNT.*?#endif\n", o, re.S).group(0) + o[o.index("#define SHORTCUT_POS(p)"):o.index("static int8_t app_shortcut_index")] \
   + func(o, "static int8_t app_shortcut_index(").replace("static ", "") + func(act, "static const char *app_of(").replace("static const", "const") + "int count(void) { return APP_SHORTCUT_COUNT; }\n"
d2 = tempfile.mkdtemp(); open(d2 + "/s.c", "w").write(C2); subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-o", d2 + "/s.so", d2 + "/s.c"]); G = ctypes.CDLL(d2 + "/s.so")
G.app_shortcut_index.restype = ctypes.c_int8; G.app_of.restype = ctypes.c_char_p
at = {n: G.app_shortcut_index(v) for n, v in ids.items()}
check(len(ids) >= 14 and len(set(at.values())) == len(ids) and all(0 <= p < G.count() for p in at.values()) and G.app_shortcut_index(0) == -1, f"every shortcut has its place: {len(ids)}" + "".join(f", {n} not" for n, p in at.items() if p < 0))
used = set(re.findall(r"ACTION_LaunchApp\((APP_SHORTCUT_\w+)\)", act)); named = {}
for f in glob.glob(ROOT + "/App/apps/*/build.sh"):
    b = open(f).read(); m = re.search(r"--shortcut (\w+)", b)
    if m: named.setdefault("APP_SHORTCUT_" + m[1].upper(), set()).add(re.search(r'^APP_NAME="([^"]+)"', b, re.M)[1])
wrong = [(n, G.app_of(ids[n]).decode()) for n in sorted(used) if G.app_of(ids[n]).decode() not in named.get(n, ())]
check(len(used) >= 12 and not wrong, f"{len(used)} apps asked for by their own names" + (f", not {wrong}" if wrong else ""))
# side key 3: its own path in app.c, a slice every 10 ms
a = src("app/app.c"); block = a[a.index("    /* K10 Side Key 3 (stock"):a.index("    /* gFlagPrepareTX is otherwise only acted on")]
C3 = r"""
#include <stdbool.h>
#include <stdint.h>
enum { DISPLAY_MAIN, DISPLAY_MENU, DISPLAY_INVALID, FUNCTION_FOREGROUND, FUNCTION_TRANSMIT, BEEP_NONE = 0, BEEP_500HZ_60MS_DOUBLE_BEEP_OPTIONAL, SET_LCK_ACTIONS = 1 };
bool down, gWakeUp, popup, cal, gWasFKeyPressed, gUpdateStatus, gUpdateDisplay, gRequestSaveSettings, gFlagReconfigureVfos; int gScreenToDisplay, gCurrentFunction, gBeepToPlay, gKeypadLocked, gSetting_set_lck, gRequestSaveChannel, gRequestDisplayScreen = DISPLAY_INVALID;
struct { bool KEY_LOCK; int TX_VFO; } gEeprom; struct { int CHANNEL_SAVE; } v, *gTxVfo = &v; int shorts, longs, gnss, lights;
static bool KEYBOARD_K10BeaconDown(void) { return down; } static bool K10_APRS_PopupOn(void) { return popup && gScreenToDisplay == DISPLAY_MAIN; } static void K10_APRS_PopupClose(void) { popup = false; }
static bool K10_PROTO_CalTxActive(void) { return cal; } static void K10_PROTO_StopTx(void) { cal = false; } static void BACKLIGHT_TurnOn(void) { lights++; } static void HideFKeyIcon(void) { gWasFKeyPressed = false; }
static void ACTION_Gnss(void) { gnss++; } static void ACTION_K10Side3(bool l) { if (l) longs++; else shorts++; } static void AUDIO_PlayBeep(int b) {} static void SETTINGS_SaveSettings(void) {} static void SETTINGS_SaveChannel(int a, int b, void *c, int d) {}
static void RADIO_SelectVfos(void) {} static void RADIO_SetupRegisters(bool b) {} static void GUI_SelectNextDisplay(int d) {}
void slice(void) {
""" + block + "}\n"
open(d2 + "/k.c", "w").write(C3); subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-o", d2 + "/k.so", d2 + "/k.c"]); K = ctypes.CDLL(d2 + "/k.so")
kb, ki = (lambda n, t=ctypes.c_bool: t.in_dll(K, n)), (lambda n: ctypes.c_int.in_dll(K, n).value)
def press(n):                                # held n slices, then let go
    was = [ki(x) for x in ("shorts", "longs", "gnss")]; kb("down").value = True
    for _ in range(n): K.slice()
    kb("down").value = False
    for _ in range(3): K.slice()
    return tuple(ki(x) - w for x, w in zip(("shorts", "longs", "gnss"), was))
check(press(20) == (1, 0, 0) and press(120) == (0, 1, 0) and press(300) == (0, 1, 0), "side key 3: short, long, very long: one action each")
kb("gWasFKeyPressed").value = True; check(press(20) == (0, 0, 1), "F + side key 3: GNSS")
for n in (20, 120, 300):
    kb("gWakeUp").value = True; l = ki("lights"); one = press(n); lit = ki("lights") > l; kb("gWakeUp").value = False
    kb("popup").value = True; two = press(n); gone = not kb("popup").value
    check(one == two == (0, 0, 0) and lit and gone and press(20) == (1, 0, 0), f"  held {n * 10} ms in deep sleep, over the popup: only ends it; the next press acts")
# the name of the menu's category in the status line: upper case, every character in the 3x5 font
m = src("ui/menu.c"); names = re.findall(r'\[CAT_\w+\]\s*= "([^"]+)"', m); st = src("ui/status.c"); loop = st[st.index("        for (; text[n] != '\\0'; n++)"):st.index("        // Clear through the last pixel of the three-letter")]
open(d2 + "/u.c", "w").write("#include <stdint.h>\nvoid up(char *text) { uint8_t n = 0;\n" + loop + "}\n"); subprocess.check_call(["cc", "-w", "-shared", "-fPIC", "-o", d2 + "/u.so", d2 + "/u.c"]); Uc = ctypes.CDLL(d2 + "/u.so")
def upper(x): b = ctypes.create_string_buffer(x.encode()); Uc.up(b); return b.value.decode("latin-1")
check(len(names) >= 12 and all(upper(x) == x.upper() for x in names), f"menu categories in the status line: {', '.join(upper(x) for x in names)}")
# the names of the key actions: the menu's own macro, in the order of the numbers; the CHIRP driver knows them all
mn, hs = src("ui/menu.c"), src("settings.h"); opts = {n: int(v) for n, v in re.findall(r"(ACTION_OPT_\w+)\s*=\s*(\d+),?\s", hs[hs.index("enum ACTION_OPT_t"):hs.index("#else\n    ACTION_OPT_APRS ")])}
macro = mn[mn.index("#define ACTIONS_K10(X)"):mn.index("#else\n#define ACTIONS_K10(X)")] + "\n" + mn[mn.index("#define SIDEFUNCTION_NAMES(X)"):mn.index("#if defined(ENABLE_K10) && !defined(ENABLE_FEAT_F4HWN_FW_ASSETS)\n/* one after")]
open(d2 + "/n.c", "w").write("#include <string.h>\n#include <stdint.h>\n" + macro + '\n#define X(a, n) n "\\0"\nstatic const char all[] = SIDEFUNCTION_NAMES(X);\n' + func(src("ui/helper.c"), "const char *UI_NthString(") + "const char *side(int i) { return UI_NthString(all, i); }\n")
subprocess.check_call(["cc", "-w", "-shared", "-fPIC", "-o", d2 + "/n.so", d2 + "/n.c"]); N = ctypes.CDLL(d2 + "/n.so"); N.side.restype = ctypes.c_char_p; sides = [N.side(i).decode() for i in range(len(opts))]
drv = open(ROOT + "/tools/chirp/k10-pro-ble.chirp.py").read(); known = {int(x) for x in re.findall(r'^    \("[^"]+", (\d+)\),$', drv[drv.index("K10_KEYACTIONS = ["):drv.index("K10_KEYACTION_IDS")], re.M)}
check(sorted(opts.values()) == list(range(31)) and sides[0] == "NONE" and sides[11] == "MODE" and sides[24:] == ["TONE CALL", "SPECTRUM", "GNSS", "BLE", "APRS", "APRS LOG", "APPS"] and {18, 25, 26, 27, 28, 29, 30} <= known, f"key actions: 31 names in order, the last {sides[-1]}")
# squelch on F + 1: saved once, when it stays
slice5 = a[a.index("    if (gK10SaveDue && gCurrentFunction"):]; slice5 = slice5[:slice5.index("#endif")]; mm = src("app/main.c"); case = mm[mm.index("            gEeprom.SQUELCH_LEVEL = (gEeprom.SQUELCH_LEVEL + 1) % 10;"):mm.index("        } else {                                   /* frequency step */")]
open(d2 + "/q.c", "w").write("#include <stdint.h>\nenum { FUNCTION_TRANSMIT = 1, VFO_CONFIGURE = 1 }; uint8_t gK10SaveDue; int gCurrentFunction, saves, saved, gSquelchLevelOriginal, gVfoConfigureMode; struct { uint8_t SQUELCH_LEVEL; } gEeprom; static void SETTINGS_SaveSettings(void) { saves++; saved = gEeprom.SQUELCH_LEVEL; }\nvoid key(void) {\n" + case + "}\nvoid tick(void) {\n" + slice5 + "}\n")
subprocess.check_call(["cc", "-w", "-shared", "-fPIC", "-o", d2 + "/q.so", d2 + "/q.c"]); Q = ctypes.CDLL(d2 + "/q.so"); q = lambda n: ctypes.c_int.in_dll(Q, n)
for _ in range(5): Q.key(); Q.tick()
now = q("saves").value; q("gCurrentFunction").value = 1; [Q.tick() for _ in range(20)]; tx = q("saves").value; q("gCurrentFunction").value = 0; [Q.tick() for _ in range(20)]
check((now, tx, q("saves").value, q("saved").value) == (0, 0, 1, 5), "F + 1 five times: saved once, the last level, not while transmitting")
# the display settings byte, with GNSS on and off: what is saved comes back (issue 4)
S2 = "#include <stdint.h>\n#include <stdbool.h>\n#define ENABLE_K10\n#define ENABLE_FEAT_F4HWN_INV\n#define ENABLE_FEAT_F4HWN_CTR\nstatic int gSetting_set_inv, gSetting_set_met, gSetting_set_gui, gSetting_k10_gps, gSetting_set_ctr;\n" \
   "int load(int b) { uint8_t Data[8] = { 0, 0, 0, 0, 0, b };\n" + re.sub(r"#ifdef ENABLE_K10\n        /\* K10: Data\[0\].*?#endif\n|#ifdef ENABLE_FEAT_F4HWN_SET_FNT.*?#endif\n", "", t[t.index("        const uint8_t display_settings = Data[5];"):t.index("        gSetting_set_tmr = Data[4] & 0x01;")], flags=re.S) \
   + "return gSetting_set_inv | gSetting_set_met << 1 | gSetting_set_gui << 2 | gSetting_k10_gps << 3 | gSetting_set_ctr << 4; }\n" \
   "int save(int v) { uint8_t State[8]; int tmp; gSetting_set_inv = v & 1; gSetting_set_met = v >> 1 & 1; gSetting_set_gui = v >> 2 & 1; gSetting_k10_gps = v >> 3 & 1; gSetting_set_ctr = v >> 4;\n" \
   + t[t.index("    tmp =   (gSetting_set_inv << 0) |"):t.index("#ifdef ENABLE_K10\n    State[0] = gEeprom.KEY_3")] + t[t.index("    State[5] = ((tmp << 4)"):t.index("    State[6] = ((gSetting_set_tot")] + "return State[5]; }\n"
open(d + "/s.c", "w").write(S2); subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-o", d + "/s.so", d + "/s.c"]); Z = ctypes.CDLL(d + "/s.so")
off = [v for v in range(16, 256) if Z.load(Z.save(v)) != v]
check(len(off) <= 2 and all(v >> 4 == 15 and Z.load(Z.save(v)) == v - 16 for v in off), f"GNSS, SetMet, SetGui, SetInv and SetCtr survive the power switch, in every combination ({len(off)} lose one step of contrast)")
check(Z.load(0xFF) == Z.load(0xEF) == 10 << 4 | 8, "never written: the defaults")
sys.exit(bad > 0)
