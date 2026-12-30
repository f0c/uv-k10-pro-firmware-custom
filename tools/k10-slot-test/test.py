#!/usr/bin/env python3
"""The choice of the firmware by the phone or the computer (0x072A): the firmware's own functions
(App/ui/multiboot.c, App/driver/mb_flash.c) on this computer, on a simulated 4 MiB flash and the
internal 120 KiB. Slot 0 written, broken off, restarted, run; Main never without a copy."""
import ctypes, os, re, struct, subprocess, sys, tempfile, zlib
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../.."))
ui, fl = open(ROOT + "/App/ui/multiboot.c").read(), open(ROOT + "/App/driver/mb_flash.c").read()
def fn(s, name):
    m = re.search(r"^(?:static )?[a-z_0-9]+ \**" + name + r"\([^;{]*\)\n\{.*?^\}\n", s, re.S | re.M); assert m, name; return m.group(0)
one = lambda s, name: re.search(r"^[^\n]*\b" + name + r"\([^\n]*\) \{[^\n]*\}\n", s, re.M).group(0)
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <string.h>
#define ENABLE_K10
#include "driver/mb_flash.h"
#include "ui/multiboot.h"
#define MB_EXT_SECTOR 0x1000u
#define K10_BLE_VERSION "9.9.9"
#define EDITION_STRING "K10"
#undef MB_INT_APP_BASE
#define MB_INT_APP_BASE 0x08002000u
uint8_t ext[0x400000], in[0x1E000], line[8][128]; int fail_after = -1, resets, tx, charging, level = 6, backups, mb_spi_err;
#define gFrameBuffer line
#define gBatteryDisplayLevel ((unsigned)level)
#define gChargingWithTypeC charging
#define gCurrentFunction tx
#define FUNCTION_TRANSMIT 1
static uint8_t gRunningSlot, gActiveBank; static int mark_ok = 1, mark_slot, mark_bank; static uint32_t mark_crc;
static uint32_t crc(const uint8_t *p, uint32_t n) { uint32_t c = ~0u; while (n--) { c ^= *p++; for (int k = 0; k < 8; k++) c = c >> 1 ^ (0xEDB88320u & -(c & 1)); } return ~c; }
static void mb_spi_polled_mode(void) {} static void mb_backup_prepare(void) {} static void BACKLIGHT_TurnOn(void) {} static void mb_prepare_progress(uint8_t s) {} static void mb_backup_progress(uint32_t a, uint32_t b) {}
static bool mb_ext_sector_erase(uint32_t a) { memset(ext + (a & ~4095u), 255, 4096); return true; }
static bool mb_ext_program(uint32_t a, const uint8_t *d, uint32_t n) { if ((uintptr_t)d < 0x10000000u) d = in + ((uintptr_t)d - MB_INT_APP_BASE); for (uint32_t i = 0; i < n; i++) ext[a + i] &= d[i]; return true; }
static uint32_t mb_int_image_crc32(uint32_t n) { return crc(in, n); } static uint32_t mb_ext_image_crc32(uint32_t a, uint32_t n) { return crc(ext + a, n); }
static void mb_ext_read(uint32_t a, uint8_t *p, uint32_t n) { memcpy(p, ext + a, n); } static void PY25Q16_ReadBufferPhysical(uint32_t a, void *p, uint32_t n) { memcpy(p, ext + a, n); }
static void mb_copy_str(char *d, uint32_t n, const char *s) { strncpy(d, s, n - 1); }
/* the marker: slot, bank and the identity of what should be inside */
mb_mark_status_t MB_ReadActiveState(mb_state_t *m) { memset(m, 0, sizeof *m); m->firmware_slot = mark_slot; m->config_bank = mark_bank; return MB_MARK_VALID; }
bool MB_InternalMatchesState(const mb_state_t *m) { return crc(in, sizeof in) == mark_crc; }
static uint32_t padded(uint8_t s) { static uint8_t t[0x1E000]; uint32_t n; memcpy(&n, ext + MB_SLOT_BASE(s) + 8, 4); memset(t, 255, sizeof t); memcpy(t, ext + MB_SLOT_BASE(s) + 4096, n); return crc(t, sizeof t); }
uint8_t MB_SetActiveSlot(uint8_t s) { mark_slot = mark_bank = s; mark_crc = padded(s); return MB_OK; }
mb_fw_match_t MB_InternalMatchesSlot(uint8_t s) { return MB_FW_MISMATCH; } static void SYSTEM_DelayMs(uint32_t n) {} static void mb_state_error_halt(void) { resets = -1000; }
uint8_t MB_RestoreSlot(uint8_t s, uint8_t *p) { uint32_t n; memcpy(&n, ext + MB_SLOT_BASE(s) + 8, 4); memset(in, 255, sizeof in); memcpy(in, ext + MB_SLOT_BASE(s) + 4096, n); resets++; return 0; }
static uint8_t mb_remember_boot_state(uint8_t s, uint8_t b) { gRunningSlot = s; gActiveBank = b; return b; }
uint8_t MB_GetRunningSlot(void) { return gRunningSlot; } uint8_t MB_GetActiveBank(void) { return gActiveBank; }
static uint8_t mb_validate(uint8_t, mb_slot_header_t *, uint32_t *);
""" + "static bool sHostMain;\n" + one(fl, "MB_HostMain") + "".join(fn(fl, n) for n in ("mb_read_header", "mb_validate", "MB_ValidateSlot", "MB_SlotInfo", "MB_SlotErase", "MB_SlotWrite")) \
  + fn(fl, "MB_BackupInternalToSlot0").replace("(const uint8_t *)MB_INT_APP_BASE", "in").replace("{\n", "{\n    backups++;\n", 1) + fn(ui, "mb_adopt_internal_as_main") + fn(ui, "MB_BootResolveState") \
  + "static uint8_t sHostRun; static uint32_t sHostAt, now; int host;\nstatic uint32_t SCHEDULER_GetTick10ms(void) { return now; }\n#define gSerialConfigCountDown_500ms host\nvoid later(uint32_t t) { now += t; }\n" + fn(ui, "MB_HostCommand") + fn(ui, "MB_HostTick500ms") + "void boot(void) { sHostMain = false; sHostRun = 0; MB_BootResolveState(); }\n"
d = tempfile.mkdtemp(); open(d + "/a.c", "w").write(C)
subprocess.check_call(["cc", "-std=gnu11", "-w", "-shared", "-fPIC", "-I" + ROOT + "/App", "-o", d + "/a.so", d + "/a.c"]); F = ctypes.CDLL(d + "/a.so"); bad = 0
for f in ("MB_SlotErase", "MB_SlotInfo", "MB_HostCommand", "MB_SlotWrite", "MB_GetRunningSlot", "MB_GetActiveBank", "MB_ValidateSlot"): getattr(F, f).restype = ctypes.c_uint8
ext, inn = (ctypes.c_uint8 * 0x400000).in_dll(F, "ext"), (ctypes.c_uint8 * 0x1E000).in_dll(F, "in"); var = lambda n: ctypes.c_int.in_dll(F, n)
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
OK, MAGIC, CRC, SLOT, MISMATCH, BUSY, POWER = 0, 1, 5, 7, 11, 12, 13
image = lambda k, n=100000, sp=0x20004000: struct.pack("<II", sp, 0x08002201) + bytes((i * k + (i >> 8)) & 255 for i in range(n - 8))
base = lambda s: 0x30000 if s == 0 else 0x102000 + (s - 1) * 0x20000
hdr = lambda im, name: struct.pack("<IHHII16s16s16x", 0x31424D46, 1, 1, len(im), zlib.crc32(im), name, b"v1")
def put(s, im, stop=None):                      # as the phone does
    r = F.MB_SlotErase(s)
    if r: return r
    for o in range(0, len(im) if stop is None else stop, 128): F.MB_SlotWrite(s, 0x1000 + o, im[o:o + 128], len(im[o:o + 128]))
    if stop is None: F.MB_SlotWrite(s, 0, hdr(im, b"NEW"), 64)
    return r
def inside(im): return bytes(inn) == im.ljust(0x1E000, b"\xff")
def tick(n=4):
    r = var("resets").value
    for _ in range(n): F.later(50); F.MB_HostTick500ms()
    if var("resets").value != r: F.boot(); return True
    return False
ctypes.memset(ext, 255, 0x400000); v1, v2, other = image(3), image(5, 120348), image(7)
ctypes.memmove(inn, v1.ljust(0x1E000, b"\xff"), 0x1E000); F.boot()                       # flashed over USB
check(F.MB_GetRunningSlot() == 0 and F.MB_ValidateSlot(0, None, None) == OK and bytes(ext[base(0) + 32:base(0) + 38]) == b"v9.9.9", "flashed over USB: kept in slot 0, its header says which version")
check(put(0, v2) == SLOT and F.MB_SlotInfo(0, None) == OK, "slot 0 is closed until it is opened")
check(F.MB_HostCommand(0, 2) == OK and put(0, v2, 40000) == OK and F.MB_SlotInfo(0, None) == MAGIC, "opened, and broken off in the middle")
put(1, other); check(F.MB_HostCommand(1, 1) == BUSY and not tick(), "Main without a copy: no other firmware may take its place")
F.boot(); check(inside(v1) and F.MB_ValidateSlot(0, None, None) == OK and bytes(ext[base(0) + 0x1000:base(0) + 0x1000 + 1000]) == v1[:1000], "the next start backs up Main again")
check(put(0, v2) == SLOT, "and slot 0 is closed again")
F.MB_HostCommand(0, 2); put(0, v2, 40000); check(F.MB_HostCommand(0, 3) == OK and F.MB_ValidateSlot(0, None, None) == OK and put(0, v2) == SLOT, "given up on the phone: backed up at once, closed")
F.MB_HostCommand(0, 2); put(0, v2); ext[base(0) + 0x1000 + 777] ^= 1
check(F.MB_HostCommand(0, 1) == CRC and not tick(), "a wrong byte: not run"); ext[base(0) + 0x1000 + 777] ^= 1
var("level").value = 2; check(F.MB_HostCommand(0, 1) == POWER, "low battery: refused"); var("charging").value = 1
check(F.MB_HostCommand(0, 1) == OK, "low battery on the charger: allowed"); var("level").value, var("charging").value = 6, 0
F.MB_HostTick500ms(); check(inside(v1), "the answer leaves first"); check(tick() and inside(v2) and F.MB_GetRunningSlot() == 0 and F.MB_GetActiveBank() == 0 and F.MB_ValidateSlot(0, None, None) == OK, "slot 0 runs: the new Main, its settings bank 0, backed up")
check(F.MB_HostCommand(1, 1) == OK and tick() and inside(other) and F.MB_GetRunningSlot() == 1 and F.MB_GetActiveBank() == 1, "slot 1 runs, with its own settings")
check(F.MB_HostCommand(0, 2) == SLOT and F.MB_HostCommand(0, 3) == SLOT and put(0, v1) == SLOT and F.MB_ValidateSlot(0, None, None) == OK, "under slot 1 the only copy of Main cannot be touched")
check(F.MB_HostCommand(0, 1) == OK and tick() and inside(v2) and F.MB_GetRunningSlot() == 0 and F.MB_GetActiveBank() == 0, "back to Main")
put(2, b"\xff" * 90000); check(F.MB_HostCommand(2, 1) == MISMATCH and F.MB_HostCommand(3, 1) == MAGIC and F.MB_HostCommand(9, 1) == SLOT, "no firmware, an empty slot, no such slot: refused")
for sp in (0x20004004, 0x20008000, 0x2000FFFF, 0x20000000, 0x20003FFE): put(2, image(9, sp=sp)); check(F.MB_HostCommand(2, 1) == MISMATCH and not tick(), f"a stack at {sp:#x}: refused")
for sp in (0x20003E20, 0x20003F20, 0x200032C0): put(2, image(9, sp=sp)); check(F.MB_HostCommand(2, 1) == OK and tick() and F.MB_GetRunningSlot() == 2, f"a stack at {sp:#x}, as the manufacturer's: runs"); F.MB_HostCommand(0, 1); tick()
F.MB_HostCommand(1, 1); var("tx").value = 1; tick(1); var("tx").value = 0; check(not tick(8) and inside(v2) and F.MB_HostCommand(1, 1) == OK, "transmitting in the second before it: called off, and it can be asked for again")
F.later(600); check(not tick(8) and inside(v2), "an app opened in that second: not when it ends, later")
var("host").value = 12; F.MB_HostCommand(0, 2); check(put(0, v2) == OK and F.MB_ValidateSlot(0, None, None) == OK and put(0, v1) == SLOT, "slot 0 written and found whole: closed")
F.MB_HostCommand(0, 2); tick(200); ok = put(0, v2, 40000) == OK; var("host").value = 0; tick(59); ok &= F.MB_SlotErase(0) == OK; tick(1); check(ok and F.MB_SlotErase(0) == SLOT, "open while the host is there, closed 30 s after it went away")
F.MB_HostCommand(0, 3)
var("tx").value = 1; check(F.MB_HostCommand(1, 1) == BUSY, "refused while transmitting"); var("tx").value = 0
sys.exit(bad > 0)
