#!/usr/bin/env python3
"""The firmware's own APRS demodulator (k10_aprs_rx.c) on this computer: a frame heard again must be
reported again. The radio samples only while the squelch is open, so between two receptions no time
passes for the demodulator; ARX_Reset() marks the gap. Within one reception a frame counts once."""
import os, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
C = r"""
#include <stdio.h>
#include <math.h>
#include <string.h>
#include "app/k10_aprs_rx.h"
static double ph; static int hz = 1200, bits = 0; static uint16_t blk[64]; static int nb; static double tt;
static void smp(double v) { blk[nb++] = (uint16_t)(2048 + 900 * v); if (nb == 64) { ARX_Block(blk, 64); nb = 0; } }
static void raw(int b) { if (!b) hz = hz == 1200 ? 2200 : 1200; tt += 11.0; while (tt >= 1) { tt -= 1; ph += 2 * M_PI * hz / 13200.0; smp(sin(ph)); } }
static void bit(int b) { raw(b); if (b) { if (++bits == 5) { raw(0); bits = 0; } } else bits = 0; }
static void flag(void) { for (int i = 0; i < 8; i++) raw(0x7E >> i & 1); bits = 0; }
static void noise(int n) { static unsigned r = 1; while (n--) { r = r * 1103515245u + 12345u; smp(((r >> 16) % 2000) / 1000.0 - 1); } }
static void send(const char *info) {
    uint8_t f[200]; int n = 0; const char *a = "APZK5 N0CALL "; (void)a;
    const char *ad[2] = { "APZK5 ", "N0CALL" };
    for (int k = 0; k < 2; k++) { for (int i = 0; i < 6; i++) f[n++] = (uint8_t)(ad[k][i] << 1); f[n++] = (uint8_t)(0x60 | (k == 1)); }
    f[n++] = 3; f[n++] = 0xF0; for (; *info; info++) f[n++] = (uint8_t)*info;
    unsigned c = 0xFFFF; for (int i = 0; i < n; i++) { c ^= f[i]; for (int j = 0; j < 8; j++) c = c & 1 ? c >> 1 ^ 0x8408 : c >> 1; } c = ~c & 0xFFFF;
    f[n++] = (uint8_t)c; f[n++] = (uint8_t)(c >> 8);
    for (int i = 0; i < 40; i++) flag();
    for (int i = 0; i < n; i++) for (int j = 0; j < 8; j++) bit(f[i] >> j & 1);
    flag(); flag();
}
static int take(void) { int r = ARX_Pending() != 0; ARX_Release(); return r; }
static int bad; static void ck(int got, int want, const char *m) { printf("%s %s: %d of %d\n", got == want ? "ok  " : "FAIL", m, got, want); bad += got != want; }
int main(void) {
    int n = 0;
    for (int i = 0; i < 6; i++) { ARX_Reset(); noise(600); send("!4903.50N/07201.75W-test"); noise(600); n += take(); }
    ck(n, 6, "the same frame, a new reception each time");
    ARX_Reset(); n = 0; for (int i = 0; i < 4; i++) { send("!4903.50N/07201.75W-open"); noise(14000); n += take(); }
    ck(n, 4, "the same frame, squelch held open, more than 1 s apart");
    ARX_Reset(); send("!4903.50N/07201.75W-once"); n = take(); noise(3000); n += take(); ck(n, 1, "once per reception");
    puts(bad ? "FAILED" : "all passed"); return bad != 0;
}
"""
with tempfile.TemporaryDirectory() as t:
    open(t + "/t.c", "w").write(C); open(t + "/stack_usage.h", "w").write("#define APP_LENT\n")
    src = sys.argv[1] if len(sys.argv) > 1 else ROOT + "/App/app/k10_aprs_rx.c"
    p = subprocess.run(["cc", "-std=gnu11", "-w", "-DENABLE_K10", "-DAPP_LENT=", "-fsanitize=address,undefined", "-I", t, "-I", ROOT + "/App", t + "/t.c", src, "-lm", "-o", t + "/t"], capture_output=True, text=True)
    if p.returncode: sys.exit(p.stderr[:3000])
    _main = subprocess.run([t + "/t"]).returncode
# ---- to the phone: 0x02E1 with the whole frame (App/app/uart.c), the stock length up to 128 bytes
import os, re, subprocess, tempfile
_R = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."); _u = open(os.path.join(_R, "App/app/uart.c")).read()
_f = re.search(r"void UART_K10_ForwardAprs\(.*?\n\}\n", _u, re.S)[0]; _d = re.search(r"#define APRS_FWD_MAX.*\nstatic uint8_t sReply.*", _u)
_c = """#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include <stdio.h>
#define UART_PORT_BLE 2
static bool K10_BLE_IsEnabled(void) { return true; } static bool K10_BLE_Linked(void) { return true; } static uint8_t got[400]; static int len;
static void k10_reply(uint32_t p, uint16_t id, uint8_t *r, uint16_t n) { memcpy(got, r, n + 4u); len = id == 0x02E1 ? n : -1; }
""" + (_d[0] if _d else "") + "\n" + _f + """
int main(void) { uint8_t *f = (uint8_t[232]){ 0 }; for (int i = 0; i < 232; i++) f[i] = (uint8_t)(i * 7 + 1); int bad = 0;
  for (int n = 16; n <= 232; n++) { UART_K10_ForwardAprs(f, (uint16_t)n); int w = n > 160 ? 160 : n; bad += len != (n > 128 ? w + 4 : 0x84) || (got[4] | got[5] << 8) != w || memcmp(got + 8, f, w) || len + 4 + 8 > 182; for (int i = w; i < 128; i++) bad += got[8 + i] != 0; }
  printf("%s frames to the phone: whole up to 160 bytes, as before up to 128, one notification\\n", bad ? "FAIL" : "ok  "); return bad != 0; }"""
with tempfile.TemporaryDirectory() as _t:
    open(_t + "/f.c", "w").write(_c); subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", _t + "/f.c", "-o", _t + "/f"], check=True, env={k: v for k, v in os.environ.items() if k not in ("CC", "LIBRARY_PATH")}); _bad = subprocess.run([_t + "/f"]).returncode
sys.exit(_bad or _main)
