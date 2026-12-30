#!/usr/bin/env python3
"""The position and the clock while an overlay app runs and after it: App/app/k10_gps.c and the clock's tick, on this computer."""
import os, re, subprocess, sys, tempfile
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
def src(p): return open(os.path.join(ROOT, p)).read()
import re
nohdr = lambda p: "\n".join(l for l in src(p).split("\n") if not l.startswith("#include"))
H = src("App/apps/app_api.h"); api = H[H.index("enum { APP_K10_TRACK_LIVE"):H.index("} app_k10_live_t;") + 17]
A = src("App/app/k10_aprs.c"); cos = A[A.index("int32_t K10_APRS_CosQ15("):]; cos = cos[:cos.index("\n}\n") + 3]
hdr = lambda p: "\n".join(l for l in src(p).split("\n") if not l.startswith("#"))
gps = hdr("App/app/k10_gps.h") + hdr("App/app/k10_track.h") + api + cos + nohdr("App/app/k10_gps.c") + r"""
enum { FUNCTION_FOREGROUND, FUNCTION_TRANSMIT }; static int gCurrentFunction; static bool gRequestSaveSettings; static uint8_t opt = 0x12, fl[0xF000]; static int wrote, erased;
#define APRS_OPT_TRACK 0x10u
static uint8_t SETTINGS_FetchAprsOptions(void) { return opt; } static void SETTINGS_SaveAprsOptions(uint8_t o) { opt = o; }
static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { memcpy(p, fl + (a - 0x331000), n); } static void PY25Q16_SectorErasePhysical(uint32_t a) { memset(fl + (a - 0x331000), 255, 4096); erased++; }
static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { for (uint32_t i = 0; i < n; i++) { uint8_t *b = fl + (a - 0x331000) + i; if ((*b & ((const uint8_t *)p)[i]) != ((const uint8_t *)p)[i]) printf("FAIL  written twice\n"); *b &= ((const uint8_t *)p)[i]; } wrote++; }
""" + nohdr("App/app/k10_track.c")
clock = src("App/app/k10_clock.c"); at = clock.index("void K10_Clock_Tick500ms(void)")
clock = clock[at:clock.index("    if (gK10TzIdx > 52)", at)] + "}\n"
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#define APP_GNSS_LINE_MAX 84u
#define DMA1 0
#define LL_DMA_CHANNEL_2 2
static uint8_t UART_DMA_Buffer[256], wr; static uint32_t tick, rtc; static bool gSetting_k10_gps = true, gUpdateStatus;
static uint32_t LL_DMA_GetDataLength(int d, int c) { return 256u - wr; } static uint32_t SCHEDULER_GetTick10ms(void) { return tick; }
static void K10_GpsPower(bool on) {} static void UART_SetBaudRate(int b) {} static void UART_Send(const void *p, uint32_t k) {}
static uint32_t K10_Clock_Utc(void) { return rtc; } static int sets; static void K10_Clock_SetUtc(uint32_t t) { rtc = t; sets++; }
""" + gps + clock + r"""
static int bad; static void ck(bool ok, const char *w) { printf("%s  %s\n", ok ? "PASS" : "FAIL", w); bad += !ok; }
static void rmc(int s, char v, const char *la, const char *ns) {
    char b[120], o[130]; sprintf(b, "GNRMC,10%02d%02d.000,%c,%s,%s,12000.0000,E,0,0,301226,,", s / 60, s % 60, v, la, ns);
    uint8_t c = 0; for (char *p = b; *p; p++) c ^= *p; int n = sprintf(o, "$%s*%02X\r\n", b, c); for (int i = 0; i < n; i++) UART_DMA_Buffer[wr++] = o[i]; }
static int32_t la, lo; static bool nr(int32_t a, int32_t b) { return a - b <= 2 && b - a <= 2; }
int main(void) {
    uint32_t t0; K10_GPS_Service10ms(); rmc(0, 'A', "3000.0000", "N"); K10_GPS_Service10ms(); ck(K10_GPS_Epoch(&t0) && K10_GPS_AppPos(&la, &lo) && la == 30 * 360000 && lo == 120 * 360000, "position and time from RMC"); rtc = t0;
    for (int i = 1; i <= 600; i++) { rmc(i, 'A', "3010.0000", "N"); rtc++; tick += 100; K10_GPS_AppPoll(); }
    ck(K10_GPS_AppPos(&la, &lo) && nr(la, 30 * 360000 + 60000), "an app that polls the keys: the position goes on");
    K10_Clock_Tick500ms(); ck(!sets, "after it the clock is left alone");
    for (int i = 601; i <= 1200; i++) { rmc(i, 'A', "3020.0000", "S"); rtc++; tick += 100; }                /* polls nothing */
    K10_Clock_Tick500ms(); ck(!sets && rtc == t0 + 1200, "an app that polls nothing: no old time into the clock");
    ck(!K10_GPS_HasFix(), "a fix without a sentence for 5 s is none");
    rmc(1201, 'V', "", ""); rtc++; K10_GPS_Service10ms(); K10_Clock_Tick500ms(); ck(!sets && !K10_GPS_HasFix(), "nor when the fix is lost meanwhile");
    rmc(1202, 'A', "3020.0000", "S"); K10_GPS_Service10ms(); rtc += 100; K10_Clock_Tick500ms(); ck(sets == 1 && rtc == t0 + 1202, "a fresh time still sets it");
    ck(K10_GPS_AppPos(&la, &lo) && nr(la, -(30 * 360000 + 120000)), "south");
    char b[84]; rmc(1203, 'A', "3020.0000", "S"); K10_GPS_Line(b, false); rmc(1204, 'A', "3030.0000", "S"); K10_GPS_AppPoll(); ck(K10_GPS_Line(b, false) > 0 && strstr(b, "3030.0000"), "the GNSS app gets its sentences itself");
    strcpy(gLine, "$GNRMC,,,1234567890123,NNNN"); memset(&gGps, 0, sizeof(gGps)); memset(gGps.lon, 0x55, sizeof(gGps.lon)); axis(gGps.lat, 3, sizeof(gGps.lat)); ck(strlen(gGps.lat) == 12 && gGps.lon[0] == 0x55, "fields too long stay in their place");
    /* ---- the track: 40 km/h north, a right turn, then standing */
    memset(fl, 255, sizeof fl); K10_GPS_Service10ms(); K10_TRACK_Init(); K10_TRACK_Tick500ms(); ck(sOn && sHead == 0, "recording as it was set");
    memset(&gGps, 0, sizeof gGps); uint32_t t = 1300; double y = 0, x = 0; app_k10_pt_t q[8]; opt = 0x12;
    #define GO(sec, vy, vx, kn, co) for (int i = 0; i < (sec); i++, t++) { y += vy; x += vx; tick += 100; char b[120], o[130]; double A = 3000.0 + y / 1855.3, O = 12000.0 + x / 1606.7; sprintf(b, "GNGGA,1,%09.4f,N,%010.4f,E,1,9,1,-7.9,M,,M,,", A, O); uint8_t c = 0; for (char *p = b; *p; p++) c ^= *p; int n = sprintf(o, "$%s*%02X\r\n", b, c); for (int k = 0; k < n; k++) UART_DMA_Buffer[wr++] = o[k]; K10_GPS_AppPoll(); \
        sprintf(b, "GNRMC,%02d%02d%02d.000,A,%09.4f,N,%010.4f,E,%d.5,%d.0,301226,,", 10 + t / 3600, t / 60 % 60, t % 60, A, O, kn, co); c = 0; for (char *p = b; *p; p++) c ^= *p; n = sprintf(o, "$%s*%02X\r\n", b, c); for (int k = 0; k < n; k++) UART_DMA_Buffer[wr++] = o[k]; K10_GPS_AppPoll(); }
    GO(90, 11.1, 0, 21, 0); const int a1 = wrote; memcpy(q, fl + 0x1000, sizeof q); printf("      1 km straight: %d points; %d,%d alt %d %d km/h\n", a1, q[1].lat, q[1].lon, q[1].alt, q[1].kmh);
    ck(a1 >= 9 && a1 <= 12 && q[0].tag == 0xA6 && q[1].tag == 0xA5 && q[1].alt == -7 && q[1].kmh == 38 && nr(q[0].lat, 30000100), "every 100 m, with height and speed");
    GO(6, 0, 11.1, 21, 90); ck(wrote == a1 + 1, "a turn: at once"); for (int w = 0; w < 100; w++) { GO(6, 1.5, 0, 0, 0); GO(6, -1.5, 0, 0, 0); } const int a2 = wrote; ck(a2 <= a1 + 3, "standing for 20 minutes, the fix wandering by 9 m: hardly a point"); GO(1200, 0, 0, 0, 0); ck(wrote == a2, "standing still: nothing");
    ck(sLast.lat == q[0].lat ? 0 : 1, "goes on"); tick += 100000; t += 1000; GO(3, 0, 11, 21, 90); { app_k10_pt_t w; PY25Q16_ReadBuffer(at(sHead - 1), &w, 16); ck(w.tag == 0xA6, "after a gap a new piece"); }
    GO(17000, 11.1, 0, 21, 0); wr = wr; ck(erased >= 1, "goes round sector by sector"); const uint16_t h = sHead; K10_TRACK_Init(); ck(sHead == h, "found again after power-on");
    for (int k = 0; k < 3; k++) { for (uint32_t i = sHead; ; ) { uint32_t u = 5000 + i; if (!((i + 1) & 255)) { app_k10_pt_t w = { u, 1, 1, 0, 0, 0xA5 }; PY25Q16_WriteBufferPhysical(at(i), &w, 16); sHead = (i + 1) % TK_SLOTS; erase(sHead >> 8); break; } app_k10_pt_t w = { u, 1, 1, 0, 0, 0xA5 }; PY25Q16_WriteBufferPhysical(at(i), &w, 16); i++; } } const uint16_t h2 = sHead; K10_TRACK_Init(); ck(sHead == h2 && !(h2 & 255), "at the border of two sectors too");
    app_k10_live_t v; ck(K10_TRACK_App(&v, 0) == 1 && v.on && v.fix && v.head == h2 && v.kmh == 38, "what the app gets"); app_k10_wp_t w = { 0 }; strcpy(w.name, "A"); ck(K10_TRACK_App(&w, 3) == 0 && K10_TRACK_App(&w, 3) == 1 && K10_TRACK_App(0, 4 | 0 << 8) == 1 && fl[0] == 0 && fl[32] == 0xA5 && K10_TRACK_App(&w, 3) == 2, "waypoints: marked, one deleted, its place not used again"); for (int k = 3; k < 128; k++) K10_TRACK_App(&w, 3); ck(K10_TRACK_App(&w, 3) == -1, "full");
    K10_TRACK_App(0, 1); ck(!sOn && opt == 0x12, "switched off under the app: the flash waits"); K10_TRACK_Tick500ms(); ck(opt == 2, "then kept"); { const int n = wrote; GO(60, 11.1, 0, 21, 0); ck(wrote == n, "off: nothing"); } gSetting_k10_gps = false; K10_TRACK_App(0, 1 | 1 << 8); ck(sOn && gSetting_k10_gps && gRequestSaveSettings, "on switches GNSS on"); K10_TRACK_Tick500ms(); ck(opt == 0x12, "kept"); K10_TRACK_App(0, 2); ck(sHead == 0 && fl[0x1000] == 255 && fl[32] == 0xA5, "cleared, the waypoints stay");
    /* ---- a flash that was not erased, and power off at the wrong moment (written over something: "written twice") */
    { app_k10_pt_t w = { 9000, 1, 1, 0, 0, 0xA5 }; uint8_t was[32]; memcpy(was, fl + 0x1000, 32);
      ck(K10_TRACK_App(0, 4 | 128 << 8) == 0 && K10_TRACK_App(0, 4 | 255 << 8) == 0 && !memcmp(was, fl + 0x1000, 32), "a waypoint number past the last: nothing");
      for (uint32_t i = 0; i < TK_SLOTS; i++) { w.utc = 100000 + (i + TK_SLOTS - 512) % TK_SLOTS; memcpy(fl + 0x1000 + i * 16, &w, 16); }        /* full, off before sector 2 was erased */
      K10_TRACK_Init(); ck(sHead == 512, "the ring full to the last place: on after the newest"); int n = wrote; GO(1, 11, 0, 21, 0); GO(30, 11, 0, 21, 0); PY25Q16_ReadBuffer(at(512), &w, 16);
      ck(wrote > n && w.tag == 0xA6 && sHead == 512 + wrote - n, "that sector erased first"); PY25Q16_ReadBuffer(at(511), &w, 16); app_k10_pt_t o; PY25Q16_ReadBuffer(at(768), &o, 16); ck(w.utc == 100000 + TK_SLOTS - 1 && o.utc == 100000 + 256, "its neighbours as they were"); n = sHead; K10_TRACK_Init(); ck(sHead == n, "and found again");
      for (uint32_t i = 0; i < TK_SLOTS * 16; i++) fl[0x1000 + i] = (uint8_t)(i * 37 + (i >> 8)); K10_TRACK_Init(); sLast.utc = 0; GO(60, 11, 0, 21, 0); PY25Q16_ReadBuffer(at(sHead - 1), &w, 16); ck(w.tag == 0xA5 && !(sHead - 1 & ~255u) == !(sHead & ~255u), "never erased: from a clean sector");
      memset(fl + 0x1000, 255, TK_SLOTS * 16); fl[0x1000 + 8] = 0; sHead = 0; K10_TRACK_Init(); sLast.utc = 0; GO(2, 11, 0, 21, 0); PY25Q16_ReadBuffer(at(0), &w, 16); ck(w.tag == 0xA6 && sHead == 1, "a point broken off half written"); }
    /* ---- the smart beacon */
    #define COUNT(sec, vy, vx, kn, co) ({ int c = 0; for (int j = 0; j < (sec); j++) { GO(1, vy, vx, kn, co); if (K10_TRACK_BeaconDue()) { c++; K10_TRACK_Beaconed(); } } c; })
    COUNT(1, 0, 0, 0, 0); K10_TRACK_Beaconed(); int s0 = COUNT(3600, 0, 0, 0, 0), s1 = COUNT(600, 27, 0, 54, 0), s2 = COUNT(600, 11, 0, 21, 0); printf("      an hour standing %d, 10 min at 100 km/h %d, at 38 km/h %d\n", s0, s1, s2); ck(s0 == 2 && s1 >= 9 && s1 <= 11 && s2 >= 3 && s2 <= 5, "more often the faster");
    K10_TRACK_Beaconed(); ck(COUNT(14, 0, 11, 21, 90) == 0 && COUNT(3, 0, 11, 21, 90) == 1, "a turn: 15 s after the last one at the earliest");
    return bad != 0; }
"""
with tempfile.TemporaryDirectory() as d:
    open(d + "/t.c", "w").write(C); env = {k: v for k, v in os.environ.items() if k not in ("CC", "LIBRARY_PATH")}
    subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", d + "/t.c", "-o", d + "/t"], check=True, env=env)
    r = subprocess.run([d + "/t"]).returncode
print("all passed" if not r else "FAILED"); sys.exit(r)
