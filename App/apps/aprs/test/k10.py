#!/usr/bin/env python3
"""The app APRS on the UV-K10 Pro, end to end: the firmware's part (app/k10_aprs.c, compiled for
this computer) serves the built app, which runs in the screenshot emulator (../../app_screenshot.py),
gets frames and sends Bell 202 tones, decoded here.    python3 k10.py [directory for screenshots]"""
import ctypes, os, re, struct, subprocess, sys, tempfile
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.abspath(os.path.join(HERE, "../../../.."))
sys.dont_write_bytecode = True
sys.path[:0] = [os.path.join(HERE, "../../aprsrx/test"), os.path.join(HERE, "../..")]
import app_screenshot as sc, ax25
OUT = sys.argv[1] if len(sys.argv) > 1 else None
bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)

# ---- the firmware's part
C = r"""
#include "host.h"
#include "app/k10_aprs_rx.h"
#include "app/k10_audio.h"
#include "app/k10_aprs.h"
#include "k10_aprs_rx.c"
#include "k10_aprs.c"
uint32_t clk = 1000; uint16_t sq; uint8_t options = 2, route = 0x17, minutes; int denied, runs, rnd = 1, decode, phone, lcd, worker; char mycall[12] = "Q0TEST";
fr_t rxf = { 14480000 }, txf = { 14480000 }; static VFO_Info_t v = { &rxf, &txf, false, 0 }; VFO_Info_t *gRxVfo = &v, *gTxVfo = &v;
int fg = FUNCTION_FOREGROUND, asleep = FUNCTION_POWER_SAVE, gCurrentFunction = FUNCTION_FOREGROUND, gScreenToDisplay = DISPLAY_MAIN; bool gUpdateDisplay, gUpdateStatus, gPttIsPressed, gWasFKeyPressed;
uint8_t gBatteryDisplayLevel = 5, gInputBoxIndex; int8_t gScanStateDir; adc_t ADC1R; uint8_t gFrameBuffer[7][128];
uint32_t SCHEDULER_GetTick10ms(void) { return clk; }
uint16_t BK4819_ReadRegister(int r) { return r == 0x0C ? sq : (uint16_t)(rnd ? rnd++ : clk); }
uint8_t SETTINGS_FetchAprsOptions(void) { return options; } uint8_t APP_AprsInterval(void) { return minutes; }
bool APP_AprsStation(char *c, uint8_t *r) { strcpy(c, mycall); *r = route; return c[0] != 0; }
bool TX_refused(uint32_t f, bool l) { return 0; } bool GPIO_IsPttPressed(void) { return 0; } bool SerialConfigInProgress(void) { return 0; }
bool K10_PROTO_CalTxActive(void) { return 0; } void K10_PROTO_Wake(void) { gCurrentFunction = FUNCTION_FOREGROUND; } void BACKLIGHT_TurnOn(void) {}
app_aprs_tx_job_t job; int guard, installed = 1; bool APP_OverlayShortcutInstalled(uint8_t s) { return installed; } const char *popup(void) { return gPop && gPopMsg ? gPopMsg : ""; } void setcall(const char *c) { strcpy(mycall, c); }
uint8_t APP_RunNamedService(const char *n) { runs++; if (strcmp(n, "APRS") || !worker) return 1;
    if (K10_APRS_Ctl(APP_APRS_TX_JOB, 0, &job) != 14) return 0; guard = K10_APRS_Ctl(APP_APRS_TX_GUARD, 0, 0); K10_APRS_Ctl(APP_APRS_TX_DONE, guard && worker == 1, 0); return 0; }
int16_t BK4819_GetRSSI_dBm(void) { return -88; } void K10_AUDIO_Decode(bool on) { decode = on; } void K10_AUDIO_App(bool on) {} void K10_AUDIO_Hold(bool on) {}
uint8_t flash[0x400000]; void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { memcpy(p, flash + a, n); }
void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { memcpy(flash + a, p, n); } void PY25Q16_SectorErasePhysical(uint32_t a) { memset(flash + a, 255, 4096); }
void ST7565_BlitFullScreen(void) {} void UI_DisplayClear(void) {} void UI_PrintStringSmallNormal(const char *s, uint8_t a, uint8_t b, uint8_t l) {} void UI_PrintStringSmallBold(const char *s, uint8_t a, uint8_t b, uint8_t l) {}
void GUI_DisplaySmallest(const char *s, uint8_t x, uint8_t y, bool sb, bool f) {} uint32_t K10_Clock_Utc(void) { return 1765000000u; } bool K10_Clock_Valid(void) { return 1; } uint32_t K10_Clock_Local(void) { return 0; } uint32_t K10_Clock_ToLocal(uint32_t t) { return t; }
void K10_Clock_FromHost(uint32_t t) {} void K10_Clock_ShortText(char *s, uint32_t u) { strcpy(s, "12-06 13:46"); } bool K10_GPS_BestPos(int32_t *a, int32_t *o) { return 0; } void UART_K10_ForwardAprs(const uint8_t *f, uint16_t n) { phone++; }
void heard(const uint8_t *f, uint16_t n) { memcpy(pend, f, n); pend_n = n; }       /* as the demodulator leaves it: with its FCS */
void main10(void) { K10_APRS_Service10ms(); K10_APRS_AckPoll(); }
void app_tx(const uint8_t *f, uint16_t n) { K10_APRS_AppService(APP_K10_APRS_LOG_TX, (void *)f, n); }
int waiting(void) { return gTx.ack; } void reset(void) { memset(&gTx, 0, sizeof gTx); gTx.last = clk; memset(flash, 255, sizeof flash); K10_APRS_Init(); gHeard = 0; runs = 0; memset(&job, 0, sizeof job); worker = 1; }
void queue(int kind) { gTx.job = kind; } int running, asked; bool APP_OverlayRunning(void) { return running; }
int phone_frame(const uint8_t *f, int n) { uint8_t st; int r = K10_APRS_Phone(f, n, &st); return r << 8 | st; } void phone_taken(int n) { gTx.phone_len = n; }
"""
d = tempfile.mkdtemp(); open(d + "/a.c", "w").write(C)
for f in ("k10_aprs_rx", "k10_aprs"): open(f"{d}/{f}.c", "w").write(re.sub(r"(?m)^#include.*$", "", open(f"{ROOT}/App/app/{f}.c").read()))
subprocess.check_call(["cc", "-std=gnu11", "-w", "-O1", "-DENABLE_K10", "-shared", "-fPIC", f"-I{ROOT}/tools/k10-audio-test", f"-I{ROOT}/App", "-I" + d, "-o", d + "/a.so", d + "/a.c"])
F = ctypes.CDLL(d + "/a.so")
class V:
    def __getattr__(s, n): return T[n].in_dll(F, n).value
    def __setattr__(s, n, x): T[n].in_dll(F, n).value = x
T = dict.fromkeys("fg asleep runs worker rnd phone decode guard smartDue beaconed gCurrentFunction gScreenToDisplay".split(), ctypes.c_int); T.update(dict.fromkeys("clk rxf txf".split(), ctypes.c_uint32), sq=ctypes.c_uint16, options=ctypes.c_uint8, route=ctypes.c_uint8, minutes=ctypes.c_uint8, gScanStateDir=ctypes.c_int8)
v = V()
def frame(info, src="Q9ABC-9", path=()): return ax25.build(src, path=list(path), info=info)
def msg(to, text): return f":{to:<9}:{text}"
def job():
    b = bytes((ctypes.c_uint8 * 14).in_dll(F, "job")); a = b[2:9]
    return b[0], bytes(x >> 1 for x in a[:6]).decode().strip() + (f"-{a[6] >> 1 & 15}" if a[6] >> 1 & 15 else ""), b[9:9 + b[1]].decode()
def run(n):
    for _ in range(n): v.clk += 1; F.main10()
def ack_for(info, src="Q9ABC-9", steps=900):
    """main screen: the frame heard, then the poll every 10 ms; the job the app got"""
    F.reset(); f = frame(info, src); F.heard(f, len(f)); run(steps); return job()[1:] if v.runs else None
ME = "Q0TEST-7"
check(ack_for(msg(ME, "Hello{12")) == ("Q9ABC-9", "12"), "a message is acknowledged")
check(ack_for(msg(ME, "Hello{AB}cd")) == ("Q9ABC-9", "AB"), "reply-ack identifier")
check(ack_for("}Q8XYZ-15>APRS,TCPIP,Q9ABC-9*:" + msg(ME, "via the Internet{34567")) == ("Q8XYZ-15", "34567"), "a message gated from the Internet: its writer is answered")
for info, why in ((msg(ME, "Hello"), "without an identifier"), (msg("Q0TEST", "Hello{12"), "for another SSID"), (msg("Q0OTHER", "Hi{1"), "for someone else"),
                  (msg(ME, "ack12"), "an ack"), (msg("BLN1", "Bulletin{1"), "a bulletin"), ("!4850.90N/00216.25E-", "a position"), (":Q0T", "cut short"), ("}Q8XYZ", "third party, cut short")):
    check(ack_for(info) is None, "not answered: " + why)
f = frame(msg(ME, "Hello{12")); F.reset(); F.heard(f, len(f)); run(700); F.heard(f, len(f)); run(700)
check(v.runs == 1, "the same message within 30 s, relayed: one ACK"); v.clk += 3000; F.heard(f, len(f)); run(700); check(v.runs == 2, "sent again later: the ACK was lost, another one")
v.options = 0; check(ack_for(msg(ME, "Hi{1")) is None, "menu off: silent"); v.options = 2
v.sq = 2; check(ack_for(msg(ME, "Hi{1"), steps=3100) is None and not F.waiting(), "channel busy for 30 s: dropped"); v.sq = 0
v.txf = 14500000; check(ack_for(msg(ME, "Hi{1")) is None, "another transmit frequency: silent"); v.txf = 14480000
f = frame(msg(ME, "Hi{1")); F.reset(); F.heard(f, len(f)); F.main10(); v.rxf = 43350000; run(900); check(v.runs == 0, "dual watch on the other channel: waits"); v.rxf = 14480000; run(900); check(v.runs == 1, "back on it: sent")
F.reset(); F.heard(f, len(f)); F.main10(); v.gCurrentFunction = v.asleep; v.clk += 100; F.main10(); check(v.runs == 0 and v.gCurrentFunction == v.fg, "asleep: woken, then the channel is listened to again")
v.gScreenToDisplay = 2; check(ack_for(msg(ME, "Hi{1")) is None, "not from a menu"); v.gScreenToDisplay = 1
F.reset(); v.worker = 0; F.heard(f, len(f)); run(1500); check(v.runs == 1 and not F.waiting(), "APRS is not installed: tried once")
v.options = 4; v.minutes = 5; F.reset(); run(29000); a = v.runs; run(2500); b = v.runs; run(30000); check((a, b, v.runs) == (0, 1, 2) and job()[0] == 1, f"AprsBn: a beacon every 5 minutes ({a}, {b}, {v.runs})")
v.clk += 6000; run(29000); check(v.runs == 2, "an app ran for a minute: the interval starts anew"); run(2500); check(v.runs == 3, "  then goes on")
v.minutes = 0; run(70000); check(v.runs == 3, "interval OFF: none"); v.options = 0; v.minutes = 1; run(20000); check(v.runs == 3, "AprsBn off: none"); v.options = 2; v.minutes = 0
_o, _m, _r = v.options, v.minutes, v.runs; v.options = 4; v.minutes = 255; F.reset(); v.runs = 0; v.beaconed = 0; run(30000); a = v.runs; v.smartDue = 1; run(1500); check((a, v.runs, v.beaconed) == (0, 1, 1), f"SMART: when the track says so ({a}, {v.runs}, {v.beaconed})"); v.smartDue = 1; v.worker = 0; v.beaconed = 0; run(1500); check(v.beaconed >= 1, "nothing went out: the smart beacon waits all the same"); v.worker = 1; v.smartDue = 0; v.options, v.minutes, v.runs = _o, _m, _r; F.reset()
F.popup.restype = ctypes.c_char_p; T["installed"] = T["gBatteryDisplayLevel"] = ctypes.c_int; T["gBatteryDisplayLevel"] = ctypes.c_uint8
F.reset(); check(F.K10_APRS_Beacon() & 255 == 1 and job()[0] == 1 and F.popup() == b"BEACON SENT", "the side key: one beacon now, and the screen says so")
for _ in range(200): F.main10()
check(F.popup() == b"", "  for 2 s")
def says(want, what): v.runs = 0; r = F.K10_APRS_Beacon() & 255; check(r == 0 and F.popup() == want, f"  {what}: {F.popup().decode()}")
v.worker = 2; says(b"NOT SENT", "the app refuses"); v.worker = 1
F.setcall(b""); says(b"SET MyCall (MENU)", "no callsign"); F.setcall(b"Q0TEST"); v.installed = 0; says(b"INSTALL APP APRS", "no app"); v.installed = 1
v.gScanStateDir = 1; says(b"STOP THE SCAN", "while scanning"); v.gScanStateDir = 0; v.gBatteryDisplayLevel = 0; says(b"NO TX HERE", "transmitting is not allowed"); v.gBatteryDisplayLevel = 5

# ---- the phone's own frames (0x02DD, menu AprsPh)
T["running"] = ctypes.c_int; pf = lambda info, src="Q0TEST-7", path=("WIDE1-1",): frame(info, src, path)[:-2]
def phone(f=b""): r = F.phone_frame(f, len(f)); return r >> 8, r & 255
M = pf(msg("Q9ABC-9", "Hello from the phone{42"))
v.options = 2; F.reset(); check(phone(M) == (3, 0) and phone() == (0, 0), "AprsPh off: refused"); v.options = 0x22
F.reset(); check(phone(M) == (0, 1) and phone() == (0, 1) and phone(M) == (2, 1), "taken, waits; a second one: busy")
out = (ctypes.c_uint8 * len(M)).from_buffer_copy(bytes((ctypes.c_uint8 * 0x400000).in_dll(F, "flash")[0x322000:0x322000 + len(M)])); check(bytes(out) == M, "  kept in flash as it came")
run(20); check(v.runs == 0, "  not before the channel was clear for 0.3 s"); run(700); b = bytes((ctypes.c_uint8 * 14).in_dll(F, "job")); check(v.runs == 1 and b[0] == 3 and b[1] == len(M), "  then the app gets it")
check(phone() == (0, 3), "  the app sent nothing: said so"); check(phone(M) == (0, 1), "  the next one is welcome")
F.reset(); v.sq = 2; phone(M); run(2990); check(phone() == (0, 1), "channel busy: waits"); run(20); check(phone() == (0, 3) and v.runs == 0, "  30 s, then given up"); v.sq = 0
F.reset(); v.beaconed = 0; h = frame(msg(ME, "Hi{1")); F.heard(h, len(h)); F.main10(); phone(M); run(900); check(v.runs == 2 and phone()[1] == 3 and v.beaconed == 0, "an ACK that waits goes first; neither counts as a beacon")
for f, why in ((pf("!x", src="Q9ABC"), "not from MyCall"),): F.reset(); check(phone(f) == (5, 0), "refused: " + why)
F.reset(); check(phone(pf("!x", src="Q0TEST-15"))[0] == 0, "any SSID of MyCall"); F.reset()
check(phone(M[:14])[0] == 8 and phone(M + b"x" * 120)[0] == 8 and phone(M[:21] + b"\x03")[0] == 8, "refused: cut short, too long")
F.setcall(b""); check(phone(M)[0] == 5, "refused: no MyCall"); F.setcall(b"Q0TEST"); v.installed = 0; check(phone(M)[0] == 4, "refused: no app APRS"); v.installed = 1
v.gBatteryDisplayLevel = 0; check(phone(M)[0] == 6, "refused: no transmitting here"); v.gBatteryDisplayLevel = 5
v.running = 1; v.clk += 1000; check(phone(M)[0] == 7, "refused: another app is open"); F.K10_APRS_Ctl(10, 0, None); check(phone(M) == (0, 1), "the app APRS is open: taken"); v.running = 0
v.options = 2; F.reset()

# ---- the app
ASSETS = open(os.path.join(HERE, "../aprs_assets.bin"), "rb").read()
def store(ssid=7, path=1, interval=0, comment=b"Hello"):
    b = bytearray(ASSETS[28:28 + 115]); b[4] = len(comment); b[5] = path << 4 | ssid; b[7] = 0; b[8:21] = bytes([4, 8, 5, 0, 9, 0, 0, 0, 2, 1, 6, 2, 5]); b[21:21 + len(comment)] = comment
    b[110:115] = bytes([0xAA, 66, 0, 0, interval]); return bytes(b)
class App(sc.Emu):
    def __init__(self, seconds, heard=(), keys=(), shots=(), call="Q0TEST", cfg=None):
        self.app_dir = os.path.join(HERE, ".."); self.leaves = [open(f"{self.app_dir}/leaf{i}.bin", "rb").read() for i in range(7)]; self.cur = None
        self.WIN = int(re.search(r"LEAF_WIN_SIZE=(0x[0-9A-Fa-f]+)", open(self.app_dir + "/build.sh").read())[1], 16)
        self.tones, self.air, self.hear, self.low, self.saved = None, [], sorted(heard, key=lambda x: x[0]), 1 << 32, None
        super().__init__(self.app_dir, os.path.join(ROOT, "build/K10/f4hwn.k10.elf"),
                         dict(shots=[(n, t * 1000.) for n, t in shots] or [("end", seconds * 1000. - 100)], cfg=cfg or store(), callsign=call, freq=14480000, keys=[(t * 1000., sc.KEYS[k], h * 1000.) for t, k, h in keys]))
        self.t_end = seconds * 1000.
    def tick(self, ms):
        self.T += ms
        while self.shots and self.T >= self.shots[0][1]: l, t = self.shots.pop(0); self.taken.append((l, t, [r[:] for r in self.lcd.rows()]))
        if self.T >= self.t_end: self.u.emu_stop()
    def on_stub(self, u, addr, size, data):
        n = self.stubs.get(addr); v.clk = 100000 + int(self.T // 10); v.sq = 0; self.low = min(self.low, u.reg_read(sc.UC_ARM_REG_SP))
        if n == "leaf_load":
            i, w = self.r(0), self.fw["__mb_workspace_start"]
            if i != self.cur: u.mem_write(w + 4096 - self.WIN, self.leaves[i].ljust(self.WIN, b"\0")); u.ctl_remove_cache(w, w + 4096); self.cur = i; self.tick(3)
            self.ret(1)
        elif n == "aprs_ctl":
            op, arg, p = self.r(0), self.r(1), self.r(2)
            if op == 0 and self.hear and self.T >= self.hear[0][0] * 1000: x = self.hear.pop(0)[1]; F.heard(x, len(x))
            b = ctypes.create_string_buffer(336); x = F.K10_APRS_Ctl(op, arg, b if p else None)
            if p and x > 0: u.mem_write(p, b.raw[:334 if op == 3 else 14])
            self.ret(x)
        elif n == "sys_storage_read" and self.r(0) == 0x322000: u.mem_write(self.r(1), bytes((ctypes.c_uint8 * 0x400000).in_dll(F, "flash")[0x322000:0x322000 + self.r(2)])); self.ret(0)
        elif n == "k10_aprs": F.app_tx(bytes(u.mem_read(self.r(1), self.r(2))), self.r(2)) if self.r(0) == 1 else 0; self.ret(1)
        elif n == "cfg_save": self.saved = bytes(u.mem_read(self.r(0), self.r(1)))
        elif n == "tx_state": self.asked = getattr(self, "asked", 0) + 1; self.ret(getattr(self, "denied", 0))
        elif n == "gps_position": self.ret(0)
        elif n == "tx_set_params": self.tones = []; self.t0 = self.T; self.on = v.decode; self.tick(5)
        elif n == "tx_end": self.air.append((self.t0, self.T, self.tones, self.on)); self.tones = None; self.tick(5)
        elif n == "bk_write" and self.tones is not None and self.r(0) == 0x71: self.tones.append((self.T, self.r(1))); self.tick(.005)
        elif n == "bk_read" and self.r(0) == 0x0C: self.ret(v.sq)
        elif n == "draw_battery" : self.ret(0)
        else: super().on_stub(u, addr, size, data)
def on_air(tones, end):
    """transitions -> NRZI -> HDLC -> text; the worst bit edge against its 1200 baud grid, us"""
    bits, worst, t0 = [], 0, tones[1][0]; P = 1000 / 1200
    ed = [t for t, f in tones[1:]] + [end]
    for a, b in zip(ed, ed[1:]):
        n = round((b - a) / P); worst = max(worst, abs((b - t0) / P - round((b - t0) / P)) * P * 1000 if b != end else 0); bits += [0] + [1] * (n - 1)
    parts = [p for p in "".join(map(str, bits)).split("01111110") if len(p) > 100]; assert len(parts) == 1
    p = re.sub("111110", "11111", parts[0]); return ax25.decode(bytes(int(p[i:i + 8][::-1], 2) for i in range(0, len(p) // 8 * 8, 8))), worst
said = lambda e, i=0: on_air(e.air[i][2], e.air[i][1])[0]
def keep(e, n):
    if OUT: os.makedirs(OUT, exist_ok=True); [sc.png(r, f"{OUT}/{n}-{l}.png", scale=4) for l, t, r in e.taken]
rows = lambda e, n: next(r for l, t, r in e.taken if l == n)
low = 1 << 32
F.reset(); v.phone = 0
e = App(9, [(1, frame("!4850.90N/00216.25E-first")), (3, frame(msg(ME, "Hello from the hill{42"))), (8, frame("!4850.90N/00216.25E-third"))], shots=[("a", 2), ("b", 3.6), ("c", 8.8)]).run(); keep(e, "rx"); low = min(low, e.low)
check(v.phone == 3 and F.K10_APRS_Ctl(2, 0, None) == 3 and F.K10_APRS_LogCount() == 4, f"three frames: to the phone, in the log with our ACK ({v.phone}, {F.K10_APRS_LogCount()})")
check(len(e.air) == 1 and said(e) == "Q0TEST-7>APZK5,WIDE1-1::Q9ABC-9  :ack42", f"on the air: {[said(e, i) for i in range(len(e.air))]}")
check(e.air and on_air(e.air[0][2], e.air[0][1])[1] < 60 and not e.air[0][3], "bit edges within 60 us, the demodulator off meanwhile"); check(rows(e, "a") != rows(e, "b") != rows(e, "c"), "each frame is shown")
F.reset(); e = App(9, [(6, frame(msg(ME, "ack01"), src="Q9ABC-9"))], keys=[(1, "SIDE1", .1), (2, "MENU", .1), (5, "EXIT", .1)] , shots=[("tx", 1.8), ("sent", 4.5)]).run(); keep(e, "tx"); low = min(low, e.low)
check(len(e.air) == 1 and said(e) == "Q0TEST-7>APZK5,WIDE1-1:!4850.90N/00216.25E" + said(e)[-6:] and said(e).endswith("Hello"), f"A/B, MENU: {said(e) if e.air else None}"); check(e.returned, "EXIT closes it")
F.reset(); e = App(4, keys=[(1, "SIDE2", .1)], shots=[("edit", 2.5)]).run(); keep(e, "edit"); low = min(low, e.low); check(rows(e, "edit") and not e.returned, "BAND: the editor")
F.reset(); e = App(5, [(2.5, frame("!4850.90N/00216.25E-relay me", path=["WIDE1-1"]))], keys=[(1, "SIDE2", 1)], shots=[("digi", 4.8)]).run(); keep(e, "digi"); low = min(low, e.low)
check(len(e.air) == 1 and re.fullmatch(r"Q9ABC-9>APZK5,Q0TEST(-\d+)?\*:!4850.90N/00216.25E-relay me", said(e)), f"V/M: the digipeater repeats: {said(e) if e.air else None}")
for kind, f, want in ((1, None, ":!4850.90N/00216.25E"), (2, frame(msg(ME, "Hi{7")), "::Q9ABC-9  :ack7")):
    F.reset()
    if f: F.heard(f, len(f)); F.K10_APRS_Service10ms()
    F.queue(kind); e = App(3).run(); check(e.returned and len(e.air) == 1 and want in said(e) and e.T < 1600, f"started for one {'beacon' if kind == 1 else 'ACK'}: {said(e) if e.air else None}, back after {e.T:.0f} ms")
F.reset(); F.queue(1); e = App(3, call="").run(); check(e.returned and not e.air, "without MyCall nothing is sent"); F.queue(0)
v.options = 0x22; F.reset(); check(phone(M) == (0, 1), "a frame of the phone waits"); F.queue(3); e = App(3).run(); F.queue(0)
check(e.returned and len(e.air) == 1 and said(e) == "Q0TEST-7>APZK5,WIDE1-1::Q9ABC-9  :Hello from the phone{42" and phone() == (0, 2), f"started for it: {said(e) if e.air else None}, {phone()}")
L = pf("!4850.90N/00216.25E-" + "x" * 80, path=("WIDE1-1", "WIDE2-2")); L += b"y" * (158 - len(L)); F.reset(); phone(L); F.queue(3); e = App(4).run(); F.queue(0); check(len(e.air) == 1 and said(e).endswith("x" * 80 + "y" * (158 - 30 - 100)), f"the longest one, 158 B: on the air for {e.air[0][1] - e.air[0][0] if e.air else 0:.0f} ms")
class Open(App):
    given = None
    def tick(self, ms):
        if self.given is None and self.T > 2500: v.running = 1; self.given = phone(M); v.running = 0
        super().tick(ms)
F.reset(); e = Open(9, [(6, frame("!4850.90N/00216.25E-after it"))], shots=[("rx", 8)]).run(); check(e.given == (0, 1) and len(e.air) == 1 and "Hello from the phone" in said(e) and phone() == (0, 2) and v.phone, f"with the app open it goes out too, reception goes on: {e.given}, {phone()}")
check(F.K10_APRS_LogCount() == 2, "both in the log"); v.options = 2
# ---- SMART, the track says "due" all the time as it does until a frame has gone out
class Smart(App):
    denied, draws = 0, 0
    def on_stub(self, u, addr, size, data):
        self.draws += self.stubs.get(addr) == "blit_full"; super().on_stub(u, addr, size, data)
K = [(1, "SIDE1", .1)]
F.reset(); e = Smart(40, keys=K, cfg=store(interval=6), call="").run(); check(not e.air and e.draws < 15, f"SMART without MyCall: {e.draws} pictures in 39 s")
F.reset(); e = Smart(40, keys=K, cfg=store(interval=6)); e.denied = 1; e.run(); check(not e.air and 2 <= e.asked <= 3 and e.draws < 20, f"SMART refused: tried {e.asked} times in 39 s, {e.draws} pictures")
F.reset(); e = Smart(40, keys=K, cfg=store(interval=6)).run(); check(len(e.air) == 2, f"SMART allowed: {len(e.air)} sent")
top = e.fw["_estack"]; print(f"     the app's own stack at the deepest service call: {top - low} B")
sys.exit(bad > 0)
