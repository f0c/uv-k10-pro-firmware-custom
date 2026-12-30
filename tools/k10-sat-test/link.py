#!/usr/bin/env python3
"""The released phone app (Plus 1.2) -> the firmware -> Sat, on this computer. plus12.txt holds the frames its own
source makes for a pass, a Doppler step and the end of a pass; the firmware's handlers are cut out of App/app/uart.c.
    python3 link.py [directory for a screenshot]     (needs unicorn, pyelftools, a C compiler)"""
import os, re, struct, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..")); sys.dont_write_bytecode = True
sys.path[:0] = [ROOT + "/tools", ROOT + "/App/apps"]
import k10_sat as ks
KEY = bytes.fromhex("166c14e62e910d402135d5401303e980"); fr = {}
for l in open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "plus12.txt")):
    n, h = l.split(); b = bytes.fromhex(h); assert b[:2] == b"\xab\xcd" and b[-2:] == b"\xdc\xba"; raw = b[4:-2]; ok = []
    for d in (raw, bytes(x ^ KEY[i % 16] for i, x in enumerate(raw))):
        if struct.unpack_from("<H", d, 2)[0] <= len(d) - 4 and struct.unpack_from("<H", d)[0] in (0x07D4, 0x07D0, 0x07D2): ok.append(d)
    fr[n] = ok[0]
U = open(ROOT + "/App/app/uart.c").read()
f = U[U.index("static void k10_sat_pass("):U.index("/* 0x07D2: settings and channels")]
sw = U[U.index("void UART_K10_AppCommands(void)"):]; sw = sw[:sw.index("\n}\n") + 3]
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include "%s/App/apps/sat_pass.h"
static uint8_t nor[4096]; static int erased;
static void PY25Q16_SectorErasePhysical(uint32_t a) { if (a != SAT_PASS_BASE) puts("BAD"); memset(nor, 0xFF, 4096); erased++; }
static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { for (uint32_t i = 0; i < n; i++) nor[a - SAT_PASS_BASE + i] &= ((const uint8_t *)p)[i]; }
static uint8_t sat; static uint32_t due[2]; enum { APP_PHONE_NONE, APP_PHONE_SAT, APP_PHONE_SW }; static uint32_t tick10; static uint32_t SCHEDULER_GetTick10ms(void) { return tick10; } static bool siact; static bool K10_PROTO_SiActive(void) { return siact; } static uint8_t APP_PhoneWelcome(void) { return sat; } static uint32_t rd32(const uint8_t *p) { uint32_t v; memcpy(&v, p, 4); return v; } static void K10_PROTO_SatPass(uint32_t a, uint32_t l) { due[0] = a; due[1] = l; }
%s
enum { UART_PORT_BLE }; static struct { struct { uint16_t ID, Size; } Header; uint8_t d[250]; } BLE_Command; static bool avail; static int tuned, handled;
static void K10_BLE_ModalTick(void) {} static void K10_AUDIO_Service10ms(void) {} static bool UART_IsCommandAvailable(int p) { (void)p; return avail; } static uint8_t k10_app_state(void) { return sat ? 0 : 2; }
static void APP_PhoneTuned(void) { tuned++; }
static void UART_HandleCommand(int p) { (void)p; handled++; if (BLE_Command.Header.ID == 0x07D4) k10_sat_pass(BLE_Command.d, BLE_Command.Header.Size); }
%s
static int run(const uint8_t *b, int n, uint8_t s) { memcpy(&BLE_Command, b, n); sat = s; avail = true; handled = tuned = 0; UART_K10_AppCommands(); return handled * 10 + tuned; }
#define D(n, ...) static const uint8_t n[] = { __VA_ARGS__ };
%s
int main(void) {
    memset(nor, 0x55, 4096);
    int q[5]; q[0] = run(PAGE, sizeof PAGE, true) + (due[1] ? 1000 : 0); q[1] = run(TUNE, sizeof TUNE, true); q[2] = run(RELOAD, sizeof RELOAD, true); q[3] = run(TUNE, sizeof TUNE, false); q[4] = run(PAGE, sizeof PAGE, false);
    printf("%%d %%d %%d %%d %%d\n", q[0], q[1], q[2], q[3], q[4]);
    for (int i = 0; i < 128; i++) printf("%%02x", nor[i]);
    uint8_t x[128]; memcpy(x, PAGE, 128); x[3] = 0; x[2] = 60; int e = erased; run(x, 128, true); printf("\n%%d\n%%u %%u\n", erased - e, due[0], due[1]);
    /* SW Radio: its receiver off. Asked every 10 ms; the first handshake that is taken, in 10 ms after it opened / after it stopped */
    static const uint8_t HI[] = { 0xBC, 2, 0, 0 }; int a = -1, b = -1, on; tick10 = 90000;
    for (int i = 0; i < 1000 && a < 0; i++, tick10++) if (run(HI, 4, APP_PHONE_SW)) a = i;
    siact = true; on = run(HI, 4, APP_PHONE_SW); tick10++; siact = false;
    for (int i = 0; i < 1000 && b < 0; i++, tick10++) if (run(HI, 4, APP_PHONE_SW)) b = i;
    printf("%%d %%d %%d\n", a, on, b); }
""" % (ROOT, f, sw, "\n".join("D(%s, %s)" % (n, ",".join(map(str, b[:4 + struct.unpack_from("<H", b, 2)[0]]))) for n, b in fr.items()))
# the shortwave stations of Plus (K10Si4732ChannelStore, 128 B a write, in order) while SW Radio is open
wr = U[U.index("        if (APP_OverlayRunning()) {\n            /* the phone's shortwave"):U.index("        memcpy(r + 4, b + 4, 4);\n        k10_reply(Port, 0x02C6")]
W = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#define K10_SI_CH_ADDR 0x330000u
static uint8_t nor[0x3000]; static bool app, sw; static bool APP_OverlayRunning(void) { return app; }
static void PY25Q16_SectorErasePhysical(uint32_t a) { memset(nor + (a - 0x32F000), 0xFF, 4096); }
static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { for (uint32_t i = 0; i < n; i++) nor[a - 0x32F000 + i] &= ((const uint8_t *)p)[i]; }
static void PY25Q16_WriteBufferPhys(uint32_t a, const void *p, uint32_t n) { memcpy(nor + (a - 0x32F000), p, n); }
static bool w(uint32_t addr, const uint8_t *b, uint16_t n) { %s return false; }      /* true: no answer */
static int list(int n, int again) { uint8_t p[8 + 64 * 32 + 16]; int len = 8 + n * 32, bad = 0; for (int i = 0; i < len; i++) p[16 + i] = (uint8_t)(i * 7 + n);
    for (int o = 0; o < len; o += 128) for (int k = 0; k <= again; k++) bad += w(K10_SI_CH_ADDR + o, p + o, len - o < 128 ? len - o : 128);
    return !bad && !memcmp(nor + 0x1000, p + 16, len); }
int main(void) { memset(nor, 0x5A, sizeof nor); uint8_t z[200] = { 0 }; app = true;
    printf("%%d%%d%%d ", list(64, 0), list(3, 1), list(40, 0)); printf("%%d%%d%%d ", w(0x32FF80, z, 128), w(0x330F81, z, 128), w(0x331000, z, 16)); int k = 1; for (int i = 0; i < 0x1000; i++) k &= nor[i] == 0x5A && nor[0x2000 + i] == 0x5A; app = false; printf("%%d %%d\n", k, list(5, 0)); }
""" % wr
with tempfile.TemporaryDirectory() as d:
    open(d + "/t.c", "w").write(C); subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", "-o", d + "/t", d + "/t.c"], check=True, env={k: v for k, v in os.environ.items() if k not in ("CC", "LIBRARY_PATH")})
    o = subprocess.run([d + "/t"], capture_output=True, text=True, check=True).stdout.split("\n")
with tempfile.TemporaryDirectory() as d:
    open(d + "/w.c", "w").write(W); subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", "-o", d + "/w", d + "/w.c"], check=True, env={k: v for k, v in os.environ.items() if k not in ("CC", "LIBRARY_PATH")})
    stations = subprocess.run([d + "/w"], capture_output=True, text=True, check=True).stdout.strip()
bad = 0
def ck(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
ck(o[0] == "10 11 11 0 10", "under Sat the pass, the tuning and the reload are taken; under another app the pass only")
ck(stations == "111 111 1 1", "the stations of Plus are written with SW Radio open, sent twice too, and nothing beside them")
ck("    case 0x02C5:    /* write flash: its stations */\n    case 0x07D6:    /* the Si4732: SW Radio only */\n        if (APP_PhoneWelcome() == APP_PHONE_SW)" in U.replace("    case 0x02DB:    /* the stock app's signal and tuning */\n    case 0x02E0:\n", ""), "  and with SW Radio only")
page = bytes.fromhex(o[1]); ck(struct.unpack_from("<I", page)[0] == ks.MAGIC and page[4:] == fr["PAGE"][4:128], "the pass is in flash as Plus 1.2 sent it")
ck(o[3] == "1800000000 1800000600", "Sat is to open for it, unless it runs already")
ck(o[2] == "0", "a cut-off pass leaves the old one")
a, on, b = map(int, o[4].split()); ck(on == 10 and 490 <= a <= 510 and 490 <= b <= 510, f"SW Radio with its receiver off: the main screen's commands wait, but after {b / 100:.0f} s the phone is answered")
sys.argv = ["emu"] + sys.argv[1:]; src = open(ROOT + "/App/apps/sat/test/emu.py").read()
g = {"__file__": ROOT + "/App/apps/sat/test/emu.py", "__name__": "emu"}; exec(compile(src[:src.index("aos, geo, demo =")], "emu", "exec"), g)
rx, tx = struct.unpack_from("<II", fr["TUNE"], 4); T0 = g["T0"]
e = g["Sat"](None, T0 + 100, 14, phone=[(3, page[4:]), (7, (rx, tx))], shots=[("plus12", 11)]).run().shot()
first = next(x for x in e.tunes if x[5]); ck(first[0] <= T0 + 105 and abs(first[1] - 437_800_000) < 11000 and e.sound, f"Sat open, Plus 1.2 sends the pass: heard after {first[0] - T0 - 103} s")
ck(e.byphone and e.vfo == (rx, tx), "then Plus 1.2 tunes: its frequencies stay")
print("FAILED" if bad else "all passed"); sys.exit(bad > 0)
