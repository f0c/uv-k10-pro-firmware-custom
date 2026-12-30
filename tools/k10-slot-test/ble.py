#!/usr/bin/env python3
"""What the phone apps send over Bluetooth reaches the firmware: their frames (K10Protocol.packFrame:
plain, CRC-16/0x8408) through the firmware's own parser (App/app/uart.c). And the frames of the
computer tools (XOR, CRC-16/XMODEM) still do, over USB."""
import ctypes, os, re, struct, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../.."))
sys.dont_write_bytecode = True; os.environ["APP_EXTRA_CFLAGS"] = "-DAPP_K10"; sys.path.insert(0, ROOT + "/App/apps")
import install_app as ia
U = open(ROOT + "/App/app/uart.c").read(); B = open(ROOT + "/App/driver/k10_ble.c").read()
def fn(s, sig): i = s.index(sig); return s[i:s.index("\n}\n", i) + 3]
ids = U[U.index("    static bool k10_stock_id("):]; ids = ids[:ids.index("\n    }\n") + 7]
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#define ENABLE_K10
#define ENABLE_USB
#define ENABLE_UART
#define LL_DMA_GetDataLength(a, b) 0u
#define bIsEncrypted true
#define __COMPILER_BARRIER()
#define DMA_INDEX(x, y, z) (((x) + (y)) % (z))
enum { UART_PORT_UART, UART_PORT_VCP, UART_PORT_BLE };
enum { K10_DIALECT_K5, K10_DIALECT_PLAIN, K10_DIALECT_XOR };
typedef struct { uint16_t ID, Size; } Header_t; typedef union { uint8_t Buffer[256]; struct { Header_t Header; uint8_t Data[252]; }; } UART_Command_t;
uint8_t gK10Dialect[3] = { 0, 0, 1 }; static const uint8_t Obfuscation[16] = { 0x16, 0x6C, 0x14, 0xE6, 0x2E, 0x91, 0x0D, 0x40, 0x21, 0x35, 0xD5, 0x40, 0x13, 0x03, 0xE9, 0x80 };
uint8_t VCP_RxBuf[256], BLE_DMA_Buffer[256]; uint32_t VCP_RxBufPointer; static uint32_t VCP_ReadIndex, BLE_ReadIndex; uint32_t seen; UART_Command_t VCP_Command, BLE_Command;
static uint8_t UART_DMA_Buffer[256]; static uint32_t gUART_WriteIndex; static UART_Command_t UART_Command; static bool K10_GPS_Active(void) { return true; }
static bool K10_BLE_IsEnabled(void) { return true; } static uint32_t K10_BLE_SeenPos(void) { return seen; }
static uint16_t CRC_Calculate(const void *b, uint16_t n) { const uint8_t *p = b; uint16_t c = 0; while (n--) { c ^= *p++ << 8; for (int k = 0; k < 8; k++) c = c & 0x8000 ? c << 1 ^ 0x1021 : c << 1; } return c; }
""" + ids + fn(B, "uint16_t K10_BLE_Crc8408(") + fn(U, "bool UART_IsCommandAvailable(uint32_t Port)\n{")
d = tempfile.mkdtemp(); open(d + "/a.c", "w").write(C)
subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-o", d + "/a.so", d + "/a.c"]); F = ctypes.CDLL(d + "/a.so"); F.UART_IsCommandAvailable.restype = ctypes.c_bool; bad = 0
def crc(b):
    c = 0xFFFF
    for x in b:
        c ^= x
        for _ in range(8): c = c >> 1 ^ 0x8408 if c & 1 else c >> 1
    return ~c & 0xFFFF
def phone(i, body): p = struct.pack("<HH", i, len(body)) + body; return b"\xab\xcd" + struct.pack("<H", len(p)) + p + struct.pack("<H", crc(p)) + b"\xdc\xba"
def feed(port, f):
    buf, pos, cmd = (("BLE_DMA_Buffer", "seen", "BLE_Command") if port == 2 else ("VCP_RxBuf", "VCP_RxBufPointer", "VCP_Command"))
    b, q = (ctypes.c_uint8 * 256).in_dll(F, buf), ctypes.c_uint32.in_dll(F, pos)
    for x in f: b[q.value % 256] = x; q.value = (q.value + 1) % 256
    ok = F.UART_IsCommandAvailable(port); c = bytes((ctypes.c_uint8 * 256).in_dll(F, cmd)); return ok, struct.unpack_from("<HH", c), c[4:], (ctypes.c_uint8 * 3).in_dll(F, "gK10Dialect")[port]
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
swift = sys.argv[1:]          # sources of a phone app: every command they send is tried
sent = {0x0720, 0x0722, 0x0724, 0x0726, 0x072A, 0x0730, 0x0732, 0x0734, 0x0736, 0x0760, 0x07EA, 0x02BC, 0x02C3, 0x02C5, 0x02CF, 0x07D0, 0x07D2, 0x07D4, 0x07D6, 0x07E0, 0x07E4}
for f in swift: sent |= {int(x, 16) for x in re.findall(r"(?:ask|cmd: )\(?(0x0[27][0-9A-F]{2})|let cmd\w+: UInt16 += (0x0[27][0-9A-F]{2})", open(f).read()) for x in x if x}
for port, name in ((2, "Bluetooth"), (1, "USB")):
    no = []
    for i in sorted(sent):
        for n in (2, 12, 140 if i in (0x0724, 0x0734, 0x02C5) else 40):
            body = bytes((k * 7 + n) & 255 for k in range(n)); ok, h, d, dia = feed(port, phone(i, body))
            if not ok or h != (i, n) or d[:n] != body or dia != 1: no.append(hex(i)); break
    check(not no, f"{name}: {len(sent)} commands as the phone apps send them" + (f", not {no}" if no else ""))
ok = all((r := feed(1, ia.make_packet(i, bytes(range(12)))))[0] and r[1] == (i, 12) and r[3] == 0 for i in sorted(sent) if i != 0x07FF)
check(ok, "USB: the same commands as the computer tools send them")
# a frame shorter than what the command reads is left alone: the rest of the buffer is the command before it
C = """
#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include <stddef.h>
enum { UART_PORT_UART, UART_PORT_VCP, UART_PORT_BLE }; enum { BK4819_REG_67, BK4819_REG_65, BK4819_REG_63 };
#define PY25Q16_TOTAL_SIZE 0x400000u
#define MB_K10_FIXED_BASE 0x300000u
#define MB_K10_HOST_END 0x331000u
#define K10_SI_CH_ADDR 0x330000u
typedef struct { uint8_t Snr, Rssi; } K10_Si_t; static K10_Si_t si;
static uint8_t sReply[256]; static uint32_t ts[3]; static bool gK10Session; static uint16_t gVersionReplyId; static uint8_t gSerialConfigCountDown_500ms; int16_t gK10VfoRssi[2]; int did;
static uint32_t *k10_ts(uint32_t p) { return ts + p; }
static void k10_reply(uint32_t p, uint16_t i, uint8_t *r, uint16_t n) { did++; } static void SendVersion(uint32_t p) { did++; }
static void K10_Clock_FromHost(uint32_t t) { did++; } static void K10_GPS_SetPhonePos(uint32_t a, char b, uint32_t c, char d) { did++; } static void K10_PROTO_StopTx(void) { did++; }
static void PY25Q16_ReadBufferPhysical(uint32_t a, void *p, uint32_t n) { did++; } static void PY25Q16_SectorErasePhysical(uint32_t a) { did++; } static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { did++; } static void PY25Q16_WriteBufferPhys(uint32_t a, const void *p, uint32_t n) { did++; }
static bool APP_OverlayRunning(void) { return false; } static int APP_PhoneWelcome(void) { return 0; } static uint16_t BK4819_ReadRegister(int r) { return 0; } static int16_t BK4819_GetRSSI_dBm(void) { return 0; } static void BOARD_ADC_GetBatteryInfo(uint16_t *a, uint16_t *b) { *a = *b = 0; }
static void K10_PROTO_Tune(uint32_t f, const uint8_t *q, const int16_t *x) { did++; } static void K10_PROTO_CalTx(uint32_t f, int16_t b, uint8_t c, int16_t g) { did++; } static uint8_t K10_PROTO_SiTune(uint32_t f, const uint16_t *r) { did++; return 0; } enum { K10_PHONE_FRAME = 8 }; int phone_n = -1; static uint8_t K10_APRS_Phone(const uint8_t *f, uint16_t n, uint8_t *st) { phone_n = n; *st = 1; return 0; } static bool K10_PROTO_SiActive(void) { return true; } static K10_Si_t *K10_PROTO_Si(void) { return &si; }
""" + "".join(re.search(r"^static inline uint\d+_t " + n + r"\(.*\n", U, re.M).group(0) for n in ("rd16", "rd32")) + fn(U, "static bool K10_StockCommand(uint32_t Port") + "int run(uint8_t *b, int s) { did = 0; gK10Session = s; ts[2] = 0x11111111; K10_StockCommand(2, b); return did; }"
d = tempfile.mkdtemp(); open(d + "/b.c", "w").write(C); subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-o", d + "/b.so", d + "/b.c"]); G = ctypes.CDLL(d + "/b.so")
least = {0x02BC: 8, 0x02D7: 4, 0x02C3: 12, 0x02C5: 13, 0x02C7: 18, 0x02DF: 4, 0x02C9: 9, 0x02D9: 6, 0x02E0: 4}; body = struct.pack("<IHHI", 0x100, 1, 0, 0x11111111) + bytes(240)
go = lambda i, n: G.run(ctypes.create_string_buffer(struct.pack("<HH", i, n) + body, 256), 1)
no = [hex(i) for i, n in least.items() if not go(i, n) or any(go(i, k) for k in range(n))]
check(not no, "stock commands: done at their length, a shorter one is not" + (f", but {no}" if no else ""))
def aprs(n, size):
    G.run(ctypes.create_string_buffer(struct.pack("<HHHH", 0x02DD, size, n, 0) + bytes(200), 256), 1); r = ctypes.c_int.in_dll(G, "phone_n"); x = r.value; r.value = -1; return x
check([aprs(158, 162), aprs(158, 161), aprs(0, 4), aprs(65000, 162), aprs(5, 2)] == [158, -1, 0, -1, 0], "0x02DD: the phone's frame, only when all of it is there; without one it asks")
sys.exit(bad > 0)
