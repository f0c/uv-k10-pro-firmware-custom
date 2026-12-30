#!/usr/bin/env python3
"""GNSS and Freq Scan in the screenshot emulator (../../app_screenshot.py), and what the firmware
does for them: its own K10_GPS_Line, APP_SetLaunchMessage and the services, run from the built ELF.
    python emu.py [directory for screenshots]"""
import os, struct, sys
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True
sys.path[:0] = [os.path.join(HERE, "../..")]
import app_screenshot as sc
from unicorn.arm_const import UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_SP, UC_ARM_REG_LR
OUT = sys.argv[1] if len(sys.argv) > 1 else None
FW = os.path.join(ROOT, "build/K10/f4hwn.k10.elf")
bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
def nmea(body): return "$%s*%02X\r\n" % (body, __import__("functools").reduce(lambda a, c: a ^ ord(c), body, 0))
def ink(rows, y0, y1): return sum(map(sum, rows[y0:y1]))

class App(sc.Emu):
    def __init__(self, app, keys, shots, lines=(), setting=0):
        self.src, self.setting, self.toggles, self.sky, self.reset = list(lines), setting, 0, set(), 0
        super().__init__(os.path.join(HERE, "../..", app), FW, dict(shots=shots, keys=[(t, sc.KEYS[k], 100.) for t, k in keys]))
    def on_stub(self, u, addr, size, data):
        n = self.stubs.get(addr)
        if n == "radio_ctl" and self.r(0) & 0xFF == 8 and not self.r(2): self.reset += 1; self.ret(0)
        elif n == "radio_ctl" and self.r(0) & 0xFF == 8:
            self.sky.add(self.r(1))
            if self.src and self.T >= self.src[0][0]:
                s = self.src.pop(0)[1].strip()[1:].encode() + b"\0"; u.mem_write(self.r(2), s); self.ret(len(s) - 1)
            else: self.ret(0)
        elif n == "radio_ctl": self.ret(0)
        elif n == "k10_aprs" and self.r(0) == 9:
            if self.r(2): self.setting ^= 1; self.toggles += 1
            self.ret(self.setting)
        elif n == "si_detect": self.ret(1)
        else: super().on_stub(u, addr, size, data)
    def shot(self, name):
        rows = next(r for l, t, r in self.taken if l == name)
        if OUT: os.makedirs(OUT, exist_ok=True); sc.png(rows, os.path.join(OUT, name + ".png"), scale=5)
        return rows

RMC = nmea("GNRMC,081532.000,A,3000.1234,N,12000.5678,E,12.34,245.6,251226,,,A")
GGA = nmea("GNGGA,081532.000,3000.1234,N,12000.5678,E,1,12,0.9,123.4,M,,M,,")
VOID = nmea("GNRMC,081500.000,V,,,,,,,251226,,,N")
GSA = nmea("GNGSA,A,3,03,07,,,,,,,,,,,1.6,0.9,1.3")
def gsv(sys, sats):
    n = (len(sats) + 3) // 4
    return [nmea(f"{sys}GSV,{n},{i + 1},{len(sats)}," + ",".join(sats[4 * i:4 * i + 4])) for i in range(n)]
GP = gsv("GP", ["03,80,010,45", "07,45,090,38", "09,10,180,", "14,30,270,22", "21,,,", "30,05,315,12"])
BD = gsv("BD", ["201,60,200,41", "06,20,030,30", "11,75,150,50"])
def feed(t): return [(t, x) for x in [GGA, GSA] + GP + BD + [RMC]]
e = App("gnss", [(3000, "STAR"), (4500, "DOWN"), (6500, "DOWN"), (8500, "DOWN"), (9500, "UP"), (10500, "EXIT")],
        [("gnss-none", 300), ("gnss-nofix", 900), ("gnss-fix", 2500), ("gnss-on", 4000), ("gnss-signals", 6000), ("gnss-sky", 8000), ("gnss-again", 9200), ("gnss-back", 10200), ("left", 12000)],
        [(500, VOID)] + feed(1500) + feed(4700)).run()
a, b, c, d, f1, f2, f3, f4 = (e.shot(n) for n in ("gnss-none", "gnss-nofix", "gnss-fix", "gnss-on", "gnss-signals", "gnss-sky", "gnss-again", "gnss-back"))
check(len({str(x) for x in (a, b, c, d, f1, f2)}) == 6 and f3 == d and f4 == f2, "six different screens; right goes round the pages, left back")
check(ink(c, 24, 40) > ink(b, 24, 40) and ink(a, 16, 24), "position once there is a fix")
check(e.returned and e.toggles == 1 and e.setting == 1, "* switches the setting once, EXIT leaves")
lit = lambda r, x, y: r[8 + y][x]
bars = [next(k for k in range(31) if not lit(f1, i * 9 + 3, 39 - k)) for i in range(14)]
check(bars == [30, 27, 24, 22, 18, 13, 7] + [0] * 7, f"signal bars, the strongest first: {bars[:9]}")
import math
def spot(el, az): r = (90 - el) / 90; return round(89 + 38 * r * math.sin(math.radians(az))), round(28 - 26 * r * math.cos(math.radians(az)))      # 38 columns look as long as 26 rows
at = lambda el, az: any(lit(f2, spot(el, az)[0] + dx, spot(el, az)[1] + dy) for dx in (-1, 0, 1) for dy in (-1, 0, 1))
check(all(at(*x) for x in ((80, 10), (45, 90), (10, 180), (30, 270), (5, 315), (60, 200), (20, 30), (75, 150))), "the satellites are where they stand in the sky")
check(all(any(lit(f2, p[0], p[1] + k) for k in (-1, 0, 1) if p[1] + k < 56) for p in ((51, 28), (127, 28), (89, 2), (89, 54))), "the rim is round on the LCD, whole on the screen")
check(e.sky == {1} and e.reset == 0, "the satellite list asked for, not again while it comes")
e = App("gnss", [(14000, "EXIT")], [("left", 15000)], [(500, RMC)]); e.run(); check(e.reset == 1, "no list: asked for again after 12 s")
e = App("freqscan", [], [("scan-search", 1200)]); e.run(); check(ink(e.shot("scan-search"), 0, 64) > 100, "Freq Scan draws")

# ---- the firmware's side, called in the same machine
class Fw(App):
    def __init__(self): super().__init__("gnss", [], [("x", 1)])
    def call(self, name, *args):
        u = self.u
        for r, v in zip((UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2), args): u.reg_write(r, v)
        u.reg_write(UC_ARM_REG_SP, 0x20004000 - 64); u.reg_write(UC_ARM_REG_LR, sc.MAGIC | 1)
        u.emu_start(next(v for k, v in self.fw.items() if k.split(".lto_priv")[0] == name) | 1, sc.MAGIC, count=3_000_000); return u.reg_read(UC_ARM_REG_R0)
f = Fw(); u = f.u; OUTB = sc.SCRATCH
CNDTR = 0x40020020                       # DMA1 channel 2: bytes left in the USART1 ring
rd = lambda n, k=1: int.from_bytes(u.mem_read(f.fw[n], k), "little")
ring, wr = f.fw["UART_DMA_Buffer"], 0
def dma(): u.mem_write(CNDTR, struct.pack("<I", 256 - wr))
def put(text):
    global wr
    for c in text.encode(): u.mem_write(ring + wr, bytes([c])); wr = (wr + 1) % 256
    dma()
def line():
    n = f.call("app_radio_ctl", 8, SKY, OUTB); return bytes(u.mem_read(OUTB, n)).decode() if n else ""
SKY = 0
dma(); u.mem_write(f.fw["gSetting_k10_gps"], b"\0")
check(line() == "", "receiver switched on, nothing yet")
put(RMC[:30]); check(line() == "", "half a sentence"); put(RMC[30:] + GGA)
check(line() == RMC.strip()[1:] and line() == GGA.strip()[1:] and line() == "", "two sentences, one per call")
put(RMC.replace("3000.1234", "3000.1235")); check(line() == "", "a wrong checksum is dropped")
def pcas(): return b"".join(sent).decode()
from unicorn import UC_HOOK_CODE
sent = []; snd = f.fw["UART_Send"] & ~1
f.u.hook_add(UC_HOOK_CODE, lambda u, *a: (sent.append(bytes(u.mem_read(u.reg_read(UC_ARM_REG_R0), u.reg_read(UC_ARM_REG_R1)))), u.reg_write(sc.UC_ARM_REG_PC, u.reg_read(UC_ARM_REG_LR))), begin=snd, end=snd + 1)
tick = next(v for k, v in f.fw.items() if k.startswith("gGlobalSysTickCounter")) if any(k.startswith("gGlobalSysTickCounter") for k in f.fw) else None
SKY = 1; line(); check(not sent, "the satellite list: not in the receiver's first second")
now = struct.unpack("<I", u.mem_read(tick, 4))[0]; u.mem_write(tick, struct.pack("<I", now + 1100)); line(); line()
check(pcas() == nmea("PCAS03,1,0,1,3,1,0,0,0"), "then asked for once"); sent.clear()
f.call("app_radio_ctl", 8, 0, 0); line(); check(len(sent) == 1, "and again when the app wants it anew"); sent.clear()
SKY = 0
put("$" + "X" * 150 + "\r\n" + RMC); check(line() == RMC.strip()[1:], "an endless one does not overflow, the next is fine")
for k in range(5): put(RMC); check(line() == RMC.strip()[1:], "round the ring") if k == 4 else line()
la, lo = OUTB + 512, OUTB + 516
check(f.call("K10_GPS_Pos", la, lo) == 1, "the resident position follows")
lat, lon = struct.unpack("<ii", u.mem_read(la, 8)); check((lat, lon) == (30002056, 120009463), f"at {lat} {lon}: every digit")
check(f.call("K10_APRS_AppService", 9, 0, 0) == 0 and rd("gRequestSaveSettings") == 0, "setting read, nothing to save")
check(f.call("K10_APRS_AppService", 9, 0, 1) == 1 and rd("gSetting_k10_gps") == 1 and rd("gRequestSaveSettings") == 1, "setting changed, saved after the app")
f.call("K10_APRS_AppService", 10, 0, 2 << 8 | 103); check((rd("gScanCssResultType"), rd("gScanCssResultCode"), rd("gScanUseCssResult")) == (2, 103, 1), "the tone for the menu")
check(f.call("K10_APRS_AppService", 11, 0, 5) == 0, "no channel without a staged one")
# ---- after the app: the resident service, on this computer
import subprocess, tempfile
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#define APP_GNSS_LINE_MAX 84u
#define DMA1 0
#define LL_DMA_CHANNEL_2 2
typedef struct { uint16_t kmh, course; int16_t alt; } k10_gps_move_t; void K10_GPS_Move(k10_gps_move_t *m); static void K10_TRACK_Fix(void) {} bool K10_GPS_HasFix(void); bool K10_GPS_Epoch(uint32_t *t);
bool K10_GPS_ParseAprs(const char *la, const char *lo, int32_t *a, int32_t *b);
static uint8_t UART_DMA_Buffer[256]; static uint32_t left = 256, tick; static bool power, gSetting_k10_gps, gUpdateStatus; static int baud, n; static char sent[200];
static uint32_t LL_DMA_GetDataLength(int d, int c) { return left; } static uint32_t SCHEDULER_GetTick10ms(void) { return tick; }
static void K10_GpsPower(bool on) { power = on; } static void UART_SetBaudRate(int b) { baud = b; } static void UART_Send(const void *p, uint32_t k) { memcpy(sent, p, k); sent[k] = 0; n++; }
""" + "\n".join(l for l in open(os.path.join(ROOT, "App/app/k10_gps.c")).read().split("\n") if not l.startswith("#include")) + r"""
int main(void) { char b[84]; int ok = 1; const char *sky = "$PCAS03,1,0,1,3,1,0,0,0*02\r\n";
    gSetting_k10_gps = true; for (int i = 0; i < 300; i++) { tick++; K10_GPS_Service10ms(); } ok &= n == 1 && strstr(sent, "PCAS03,1,1,1,0") != 0;            /* on by the setting */
    for (int i = 0; i < 300; i++) { tick++; K10_GPS_Line(b, true); } ok &= n == 2 && !strcmp(sent + 8, sky + 8 - 0) | !strncmp(sent, sky, 23);
    for (int i = 0; i < 300; i++) { tick++; K10_GPS_Service10ms(); } ok &= n == 3 && strstr(sent, "PCAS03,1,1,1,0") && power && baud == 9600;                      /* the app has ended */
    gSetting_k10_gps = false; K10_GPS_Service10ms(); ok &= !power && baud == 38400; for (int i = 0; i < 300; i++) { tick++; K10_GPS_Line(b, true); } ok &= n == 4 && power;
    for (int i = 0; i < 300; i++) { tick++; K10_GPS_Service10ms(); } ok &= n == 4 && !power && baud == 38400; return !ok; }"""
with tempfile.TemporaryDirectory() as d:
    open(d + "/t.c", "w").write(C.replace('#include "', '//')); env = {k: v for k, v in os.environ.items() if k not in ("CC", "LIBRARY_PATH")}
    r = subprocess.run(["cc", "-std=gnu11", "-w", "-DENABLE_FEAT_F4HWN_NOTHING", d + "/t.c", "-o", d + "/t", "-DEXTERN"], capture_output=True, text=True, env=env); r.returncode and print(r.stderr[:1500])
    check(r.returncode == 0 and subprocess.run([d + "/t"]).returncode == 0, "after the app the sentences of before, once; without the setting the receiver goes off")
print("all passed" if not bad else "FAILED"); sys.exit(bad > 0)
