#!/usr/bin/env python3
"""RF Log: the firmware's own App/app/k10_rflog.c on this computer, on a simulated flash: what it
records of receptions and transmissions, over power-ons, power cuts, a full ring and a log begun by the
firmware before (rxtx_log.c).      python3 test.py [file]     the last ring, for the readers' tests"""
import ctypes, os, re, struct, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../..")); bad = 0
src = re.sub(r"^#include.*\n", "", open(ROOT + "/App/app/k10_rflog.c").read(), flags=re.M)
C = r"""
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
enum { FUNCTION_FOREGROUND, FUNCTION_TRANSMIT, FUNCTION_MONITOR, FUNCTION_INCOMING, FUNCTION_RECEIVE, FUNCTION_POWER_SAVE };
typedef struct { uint32_t Frequency; } fc_t; typedef struct { fc_t *pRX, *pTX; uint16_t CHANNEL_SAVE; uint8_t OUTPUT_POWER; } VFO_Info_t;
#define APRS_OPT_RFLOG 8u
#define IS_MR_CHANNEL(c) ((c) < 1024u)
uint8_t ext[0x20000], opt = 8, bank; int erased, bad_write, gCurrentFunction, cut = -1; uint32_t now; int16_t gK10VfoRssi[2] = { -120, -120 };
fc_t rx, tx; VFO_Info_t vfo = { &rx, &tx, 1024, 6 }, *gRxVfo = &vfo, *gCurrentVfo = &vfo; struct { uint8_t RX_VFO; } gEeprom;
static uint32_t K10_Clock_Utc(void) { return now; } static bool K10_Clock_Valid(void) { return now >= 1704067200u; } static uint8_t MB_GetActiveBank(void) { return bank; } static uint8_t SETTINGS_FetchAprsOptions(void) { return opt; }
static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { memcpy(p, ext + a, n); } static uint32_t PY25Q16_MapAddress(uint32_t a) { return a; }
static void PY25Q16_SectorErase(uint32_t a) { memset(ext + (a & ~4095u), 255, 4096); erased++; } static void PY25Q16_SectorErasePhysical(uint32_t a) { PY25Q16_SectorErase(a); }
static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { const uint8_t *q = p; if (a < 0x18000 || a + n > 0x20000) bad_write++; for (uint32_t i = 0; i < n && (cut < 0 || (int)i < cut); i++) { if ((ext[a + i] & q[i]) != q[i]) bad_write++; ext[a + i] &= q[i]; } }
""" + src + "\nvoid on(void) { sSeq = 0; sSlot = 0; sTicks = 0; K10_RFLOG_Init(); }\n"
d = tempfile.mkdtemp(); open(d + "/a.c", "w").write(C); subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-o", d + "/a.so", d + "/a.c"]); F = ctypes.CDLL(d + "/a.so")
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
V = lambda n, t=ctypes.c_int: t.in_dll(F, n); ext = (ctypes.c_uint8 * 0x20000).in_dll(F, "ext"); U32, U16 = ctypes.c_uint32, ctypes.c_uint16
class Vfo(ctypes.Structure): _fields_ = [("a", ctypes.c_void_p), ("b", ctypes.c_void_p), ("ch", U16), ("pw", ctypes.c_uint8)]
rssi = (ctypes.c_int16 * 2).in_dll(F, "gK10VfoRssi"); v = Vfo.in_dll(F, "vfo")
def run(fn, freq, ticks, dbm=(-120,), ch=1024):
    v.ch = ch; V("tx" if fn == 1 else "rx", U32).value = freq
    for i in range(ticks): V("gCurrentFunction").value = fn; rssi[0] = dbm[min(i, len(dbm) - 1)]; F.K10_RFLOG_Tick()
def idle(n=3): V("gCurrentFunction").value = 0; [F.K10_RFLOG_Tick() for _ in range(n)]
def log():
    r = [struct.unpack_from("<IIHHBBBBI11xB", bytes(ext[0x18000 + i * 32:0x18020 + i * 32])) for i in range(1024)]
    return sorted((x for x in r if x[9] == 0xA5 and x[8] != 0xFFFFFFFF), key=lambda x: x[8])
def blank(): ctypes.memset(ext, 255, 0x20000); F.on()
blank(); now = V("now", U32); now.value = 1798600000; idle()
run(4, 14464000, 23, (-130, -118, -97, -101)); now.value += 9; idle(); run(2, 43850000, 3, (-88,), 11); idle(); V("bank", ctypes.c_uint8).value = 1; run(1, 14500000, 40); idle(); V("bank", ctypes.c_uint8).value = 0
check([x[:8] for x in log()] == [(14464000, 1798600000, 3, 0xFFFF, 0x20, 97, 0, 1), (43850000, 1798600009, 1, 11, 0x24, 88, 0, 1), (14500000, 1798600009, 4, 0xFFFF, 0x41, 6, 0, 1)] or
      [(x[0], x[1], x[2], x[3], x[4], x[5], x[7]) for x in log()] == [(14464000, 1798600000, 3, 0xFFFF, 0x20, 97, 1), (43850000, 1798600009, 1, 11, 0x24, 88, 1), (14500000, 1798600009, 4, 0xFFFF, 0x41, 6, 1)], f"received, monitored, sent: start, seconds, memory, best signal or power, bank {[x[:8] for x in log()]}")
n = len(log()); run(2, 14464000, 5, (-200,)); idle(); check(log()[-1][5] == 255, "nothing measured since power-on: no level"); run(2, 14464000, 5, (-200, -200, -131)); idle(); check(log()[-1][5] == 131, "measured later: that")
n = len(log()); run(4, 14464000, 5); run(4, 14465000, 5); run(1, 14465000, 5); idle(); check([x[0] for x in log()[n:]] == [14464000, 14465000, 14465000] and [x[4] & 1 for x in log()[n:]] == [0, 0, 1], "another frequency, or straight into sending: a record of its own")
V("opt", ctypes.c_uint8).value = 7; n = len(log()); run(4, 14464000, 5); idle(); check(len(log()) == n, "RfLog off: nothing"); V("opt", ctypes.c_uint8).value = 8
run(4, 14464000, 5); F.on(); idle(); run(4, 14466000, 5); idle(); check([x[8] for x in log()] == list(range(n + 1)), "switched off and on: goes on with the next number")
V("cut").value = 9; run(4, 14467000, 5); idle(); V("cut").value = -1; F.on(); n = len(log()); run(4, 14468000, 5); idle(); check(len(log()) == n + 1 and log()[-1][0] == 14468000 and not V("bad_write").value, "the power went in the middle of a record: that one is lost, on in the next sector")
blank(); V("erased").value = 0
for i in range(2500): now.value += 60; run(4 if i % 3 else 1, 14400000 + i, 1); idle(1); i % 700 == 699 and F.on()
l = log(); check(896 < len(l) <= 1024 and [x[8] for x in l] == list(range(2500 - len(l), 2500)) and not V("bad_write").value and V("erased").value == 20, f"2500 records: the last {len(l)} kept, each sector erased once a round")
if len(sys.argv) > 1: open(sys.argv[1], "wb").write(bytes(ext[0x18000:0x20000]))
old = os.path.join(ROOT, "../uvk10bleplus/Tests/data/log2500.bin")
if os.path.exists(old):
    ext[0x18000:0x20000] = open(old, "rb").read(); F.on(); was = log(); run(4, 14455555, 5); idle(); l = log()
    check(l[-1][0] == 14455555 and l[-1][7] == 1 and l[-1][8] == was[-1][8] + 1 and len(l) >= len(was) - 127 and not V("bad_write").value, f"a log of the firmware before: goes on after its {len(was)} records")
check(F.K10_RFLOG_App(0) == 0 and len(log()) > 1 and F.K10_RFLOG_App(1) == 0 and not log() and bytes(ext[0:0x18000]) == b"\xff" * 0x18000, "cleared by the app: the log's own sectors"); run(4, 14455555, 5); idle(); check([x[8] for x in log()] == [0], "and begun again")
now.value = 1798700000; blank(); T = lambda f, s, ch=1024, pw=6: (F.K10_RFLOG_AppTx(f, ch, pw), setattr(now, "value", now.value + s), F.K10_RFLOG_AppTxEnd())
S = lambda: [(x[0], x[1] - 1798700000 if x[1] else None, x[2], x[3], x[4] & 31, x[5]) for x in log()]
T(14464000, 1, 3, 0); idle(); check(S() == [(14464000, 0, 1, 3, 1, 0)], "a beacon that an app sent, once back on the radio's screen")
blank(); now.value = 1798700000; T(14464000, 0); now.value += 60; T(14464000, 2); now.value += 5; T(14464000, 3); T(43850000, 1); check(len(log()) == 2, "in an app: written at the next one"); F.K10_RFLOG_AppTxEnd(); idle()
check(S() == [(14464000, 0, 1, 0xFFFF, 1, 6), (14464000, 60, 10, 0xFFFF, 1, 6), (43850000, 70, 1, 0xFFFF, 1, 6)], f"sent within 5 s on one frequency: one record; else its own {S()}")
blank(); run(2, 14464000, 5); T(14464000, 1); idle(); check([x[4] for x in S()] == [4, 1], "received, then an app sends: both"); n = len(log()); F.K10_RFLOG_AppTxEnd(); idle(); run(4, 14464000, 5); F.K10_RFLOG_AppTxEnd(); idle(); check(len(log()) == n + 1 and log()[-1][2] == 1 and not log()[-1][4] & 1, "an end without a beginning: nothing")
now.value = 0; F.K10_RFLOG_AppTx(14464000, 1024, 6); now.value = 1798700000; F.K10_RFLOG_AppTxEnd(); idle(); check(S()[-1][:3] == (14464000, None, 1), "the clock set in the middle: no time, 1 s")
now.value = 300; run(4, 14455556, 5); idle(); check(log()[-1][:2] == (14455556, 0), "the clock never set: no time")
sys.exit(bad > 0)
