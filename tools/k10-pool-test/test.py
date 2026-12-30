#!/usr/bin/env python3
"""App pool on the UV-K10 Pro: the firmware's own functions (cut out of
App/apps/app_overlay.c, compiled for this computer) on a simulated 4 MiB flash,
driven by the real installer (App/apps/install_app.py). Installs every app of
build/Apps-K10, reads each back, checks what the loader checks at launch, that
nothing outside the pool changed, then updates and removes some."""
import contextlib, ctypes, glob, io, os, random, re, struct, subprocess, sys, tempfile, zlib
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
sys.dont_write_bytecode = True
sys.path.insert(0, ROOT + "/App/apps")
os.environ["APP_EXTRA_CFLAGS"] = "-DAPP_K10"
import install_app as ia
SRC = open(ROOT + "/App/apps/app_overlay.c").read()

def cut(name):
    m = re.search(r"^(?:static )?[a-z_0-9]+ \**" + name + r"\([^;{]*\)\n\{.*?^\}\n", SRC, re.S | re.M)
    assert m, name
    return m.group(0)

C = """
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <string.h>
#define ENABLE_K10
#define _Static_assert(...)            /* the ABI table has 32-bit pointers */
#include "app_overlay.h"
#include "app_config_proxy.h"
#define APP_AVAILABLE_CAPS 0xFFFFFFFFu
#define MB_OK 0
uint8_t flash[0x400000]; static uint8_t ws[4096]; unsigned oob;
static struct { bool shortcuts_cached, cfg_proxy, app_running, running; uint8_t run_slot, cfg_target_slot, cfg_proxy_len, cfg_len, cfg_buf[APP_CONFIG_PROXY_MAX]; uint16_t cfg_target_offset; uint32_t cfg_target_magic; } app_state;
static struct { bool saved_valid; } app_aprs_pos;
#define SETTINGS_MY_CALL_LEN 10
char mycall[11];
static void SETTINGS_FetchMyCall(char *c){ memcpy(c, mycall, 11); }
static void SETTINGS_SaveMyCall(const char *c){ memcpy(mycall, c, 10); }
static void chk(uint32_t a, uint32_t n){ if (a > sizeof flash || n > sizeof flash - a) { oob++; } }
static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n){ chk(a,n); memcpy(p, flash + a, n); }
static void PY25Q16_WriteBuffer(uint32_t a, const void *p, uint32_t n, bool ap){ (void)ap; chk(a,n); memcpy(flash + a, p, n); }
static void PY25Q16_SectorErase(uint32_t a){ chk(a,4096); memset(flash + (a & ~4095u), 0xFF, 4096); }
static void PY25Q16_InvalidateCache(void){}
static void PY25Q16_OverlayWriteSector(uint32_t a){ chk(a,4096); memcpy(flash + a, ws, 4096); }
static uint8_t *PY25Q16_OverlayBuffer(void){ return ws; }
static void PY25Q16_SectorEraseStart(uint32_t a){ PY25Q16_SectorErase(a); }
static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n){ chk(a,n); for (uint32_t i = 0; i < n; i++) flash[a + i] &= ((const uint8_t *)p)[i]; }
void APP_NotifySlotChanged(void){}
static uint32_t crcstep(uint32_t c, const uint8_t *p, uint32_t n){ while (n--) { c ^= *p++; for (int k = 0; k < 8; k++) c = (c >> 1) ^ (0xEDB88320u & (0u - (c & 1u))); } return c; }
static uint32_t MB_Crc32Bytes(const uint8_t *p, uint32_t n){ return ~crcstep(~0u, p, n); }
static uint8_t MB_ExternalFlashCrc32Continue(uint32_t a, uint32_t n, uint32_t *c){ chk(a,n); *c = ~crcstep(~*c, flash + a, n); return MB_OK; }
static int app_abi_ok(const app_header_t *h) { return h->abi_major == APP_ABI_K10; }
enum { APP_SPAN_READ, APP_SPAN_WRITE, APP_SPAN_CRC };
""" + "\n".join(re.findall(r"^#define APP_CFG_(?:OFFSET|OWNER)\b.*", SRC, re.M)) + "\n" + re.search(r"#define APP_LOG_SECTORS\(flags\).*", SRC).group(0) + "\n" + "\n".join(
    cut(n) for n in ("app_sector_addr", "app_span", "app_code_sectors", "app_asset_sectors", "app_map_read",
                     "app_read_validated_header", "APP_SlotErase", "APP_SlotErasePages", "APP_SlotRead", "APP_SlotWrite", "APP_SlotInfo", "app_k10_pic", "app_proxy_find", "app_cfg_load", "app_assets_crc", "app_assets_write", "app_cfg_commit", "APP_HostConfig")) + """
int32_t pic(uint8_t op, uint32_t at, void *b, uint16_t n){ return app_k10_pic(op, at, b, n); }
uint32_t page_base(uint32_t p){ return APP_PAGE_BASE(p); }
uint8_t header(uint8_t s, void *h){ return app_read_validated_header(s, h); }
/* the loader's checks before it starts an app (app_launch) */
int launch(uint8_t s){
    app_header_t h; static app_map_t m; uint32_t crc = 0;
    if (app_read_validated_header(s, &h) != APP_OK) return 1;
    if (!app_map_read(s, &m) || m.count != app_code_sectors(&h) + app_asset_sectors(h.asset_size) + APP_LOG_SECTORS(h.flags)) return 2;
    if (!app_span(s, APP_CODE_OFFSET, &crc, h.code_size, APP_SPAN_CRC) || crc != h.code_crc32) return 3;
    return 0;
}
"""
tmp = tempfile.mkdtemp()
open(tmp + "/t.c", "w").write(C)
subprocess.check_call(["cc", "-std=gnu11", "-O1", "-w", "-shared", "-fPIC", "-I" + ROOT + "/App/apps", "-o", tmp + "/t.so", tmp + "/t.c"])
L = ctypes.CDLL(tmp + "/t.so")
L.page_base.restype = ctypes.c_uint32
flash = (ctypes.c_uint8 * 0x400000).in_dll(L, "flash")

class Radio(ia.Radio):
    drop_after = None                    # writes until the "cable" is pulled
    def __init__(self, port): pass
    def hello(self): return "simulated"
    def info(self, s):
        b = ctypes.create_string_buffer(64); return L.APP_SlotInfo(s, b), b.raw
    def erase(self, s, flags=0): return L.APP_SlotErasePages(s) if flags == 2 else L.APP_SlotErase(s, flags == 0)
    def write(self, s, off, d):
        if Radio.drop_after is not None:
            Radio.drop_after -= 1
            if Radio.drop_after < 0: raise ConnectionError
        return L.APP_SlotWrite(s, off, d, len(d))
    def validate(self, s): return L.header(s, ctypes.create_string_buffer(64))
    def read(self, s, off, n):
        b = ctypes.create_string_buffer(n); assert L.APP_SlotRead(s, off, b, n) == 0; return b.raw
ia.Radio = Radio

def run(*a):
    out = io.StringIO(); sys.argv = ["install_app.py", "sim", *map(str, a)]
    with contextlib.redirect_stdout(out):
        ia.main()
    return out.getvalue()

n_ok = 0
def check(c, what):
    global n_ok
    if not c: sys.exit("FAILED: " + what)
    n_ok += 1

bases = [L.page_base(p) for p in range(ia.POOL_PAGES)]
check(ia.POOL_PAGES == 428 and len(set(bases)) == 428, "428 distinct pages")
check(all(b % 4096 == 0 and (0x200000 <= b < 0x300000 or 0x354000 <= b < 0x400000) for b in bases), "pages inside the pool")
random.seed(1); ctypes.memmove(flash, random.randbytes(0x400000), 0x400000)     # whatever was there before
for i in range(64):                      # the fixed slots of 1.3.x, still in place
    ctypes.memmove(ctypes.addressof(flash) + 0x200000 + i * 8192, b"FAP1" + struct.pack("<HBB", 1, 16, 4) + bytes(56), 64)
pool = set(bases)
def outside(): return b"".join(bytes(flash[s:s + 0x1000]) for s in range(0, 0x400000, 0x1000) if s not in pool)
before = zlib.crc32(outside())
check(ia.scan(Radio("")) == {}, "apps of the fixed slots are not taken for pool apps")

apps = sorted(glob.glob(ROOT + "/build/Apps-K10/*.app"))
check(len(apps) >= 50, "apps are built")
for f in apps: run(f, "--verify")
def verify_all(want):
    got = ia.scan(Radio(""))
    check(len(got) == want, f"{want} apps listed, not {len(got)}")
    owner = {}
    for s, (h, pages) in got.items():
        check(L.launch(s) == 0, f"slot {s} would start")
        for p in [s] + pages:
            check(p not in owner, f"page {p} belongs to one app"); owner[p] = s
    return got, owner
got, owner = verify_all(len(apps))
used = len(owner)
# an update in place keeps slot and settings
slot = next(s for s, (h, _) in got.items() if h[20:36].split(b"\0")[0] == b"Spectrum")
cfg = bytes(range(16)); ctypes.memmove(ctypes.addressof(flash) + bases[slot] + 0x40, cfg, 16)
run(ROOT + "/build/Apps-K10/Spectrum.app", "--verify")
got, owner = verify_all(len(apps))
check(bytes(flash[bases[slot] + 0x40:bases[slot] + 0x50]) == cfg and len(owner) == used, "update keeps settings and size")
# the cable pulled at every stage of an update: that app is gone or whole, the others are untouched
others = {s: zlib.crc32(b"".join(bytes(flash[bases[p]:bases[p] + 4096]) for p in [s] + pg)) for s, (h, pg) in got.items() if s != slot}
for k in (0, 1, 2, 5, 40, 90):
    Radio.drop_after = k
    try: run(ROOT + "/build/Apps-K10/Spectrum.app")
    except ConnectionError: pass
    Radio.drop_after = None
    check(L.launch(slot) in (0, 1), "a cut install never starts")
    for s, (h, pg) in got.items():
        if s != slot: check(zlib.crc32(b"".join(bytes(flash[bases[p]:bases[p] + 4096]) for p in [s] + pg)) == others[s], "others untouched")
run(ROOT + "/build/Apps-K10/Spectrum.app", "--verify"); verify_all(len(apps))
# remove half, install again: scattered pages, no defragmenting
for s in list(got)[::2]: run("--remove", s)
for f in apps[::-1]: run(f, "--verify")
got, owner = verify_all(len(apps))
# picture containers: made, filled and read back by the computer, written by an app
sys.path.insert(0, ROOT + "/tools")
import k10_pics as kp
def pics(*a):
    out = io.StringIO(); sys.argv = ["k10_pics.py", "sim", *map(str, a)]
    with contextlib.redirect_stdout(out): kp.main()
    return out.getvalue()
pics("make", "--tx", 3, "--rx", 3); pics("make", "--tx", 3, "--rx", 3)      # the second changes nothing
allp = ia.scan(Radio("")); mine = {s: v for s, v in allp.items() if kp.is_pic(v[0])}
check(len(mine) == 6 and len(allp) == len(apps) + 6, "six containers beside the apps")
owned = [p for s, (h, pg) in allp.items() for p in [s] + pg]
check(len(owned) == len(set(owned)), "no page shared")
check(all(L.launch(s) == 1 for s in mine), "a container never starts as an app")
s, seen = 0, []
b = ctypes.create_string_buffer(8)
while (s := L.pic(0, s, b, 0)) >= 0: seen.append((s, b.raw[0], b.raw[1:].split(b"\0")[0].decode())); s += 1
check(sorted(x[2] for x in seen) == ["RX1", "RX2", "RX3", "TX1", "TX2", "TX3"] and all(x[1] == (x[2][0] == "R") for x in seen), "the app finds them")
rx = next(x[0] for x in seen if x[2] == "RX2"); blob = random.randbytes(960)
for sec in range(31): check(L.pic(3, rx << 24 | sec * 4096, None, 0) == 0, "erase")
for at in range(0, kp.BYTES - 960, 960): check(L.pic(2, rx << 24 | at, blob, 960) == 0, "write")
r = ctypes.create_string_buffer(960); check(L.pic(1, rx << 24 | 960 * 77, r, 960) == 0 and r.raw == blob, "read back over a page border")
check(L.pic(2, rx << 24 | (kp.BYTES - 100), blob, 960) == -1 and L.pic(2, 0 << 24, blob, 16) == -1, "neither past a container nor into an app")
try: from PIL import Image
except ImportError: Image = None
if Image:
    im = Image.effect_noise((400, 300), 30).resize((320, 240)).convert("RGB"); im.paste((220, 30, 30), (40, 40, 160, 120)); im.save(tmp + "/a.png")
    pics("put", "TX2", tmp + "/a.png", "--title", "Card"); pics("get", "TX2", tmp + "/b.png")
    q = Image.open(tmp + "/b.png").getpixel((100, 80)); check(all(abs(x - y) < 4 for x, y in zip(q, (220, 30, 30))), "a picture comes back")
    check("TX2: uploaded Card, 240/240 lines" in pics("list"), "listed")
pics("remove", "TX3"); pics("clear", "TX2")
for f in apps[:10]: run(f, "--verify")             # app updates keep off the pictures
check(L.pic(1, rx << 24 | 960 * 77, r, 960) == 0 and r.raw == blob, "a picture survives app updates")
check(all(L.launch(s) == 0 for s, (h, _) in ia.scan(Radio("")).items() if not kp.is_pic(h)), "all apps still start")
# the settings of the apps, as 0x07EA reads and writes them
def desc(name, off, n, magic): return struct.pack("<I16sHBBI", 0x31505843, name, off, n, 0, magic)
def host(write, d, data=bytes(122)):
    buf = ctypes.create_string_buffer(data.ljust(122, b"\0"), 122); n = ctypes.c_uint8(len(data))
    return L.APP_HostConfig(write, d, buf, ctypes.byref(n)), buf.raw[:n.value]
sys.path.insert(0, ROOT + "/tools")
import k10_appcfg as kc
aprs, cw = kc.descriptor("aprs"), kc.descriptor("cwmem")
rc, block = host(False, aprs); check(rc == 0 and len(block) == 110 and block[:4] == b"APC8", "the APRS profile is read")
p = kc.aprs_decode(block); p.update(ssid=7, comment="Hello", path=1); new = kc.aprs_encode(block, p)
rc, back = host(True, aprs, new); check(rc == 0 and back == new and kc.aprs_decode(host(False, aprs)[1])["comment"] == "Hello", "and written")
rc, block = host(False, cw); check(rc == 0 and len(block) == 100, "the CW Mem messages are read")
check(host(True, aprs, new[:50])[0] != 0 and host(True, aprs, b"XXXX" + new[4:])[0] != 0, "a short block or another magic is refused")
check(host(False, desc(b"Nobody", 28, 117, 1))[0] != 0 and host(False, desc(b"APRS", 3900, 110, 0x38435041))[0] != 0, "no such app, no such place")
check(host(True, desc(b"", 0, 0, 0), b"Q0TEST\0\0\0\0")[0] == 0 and host(False, desc(b"", 0, 0, 0))[1][:6] == b"Q0TEST", "MyCall")
check(all(L.launch(s) == 0 for s, (h, _) in ia.scan(Radio("")).items() if not kp.is_pic(h)), "all apps still start")
if os.environ.get("FLASH_OUT"): open(os.environ["FLASH_OUT"], "wb").write(bytes(flash))
check(zlib.crc32(outside()) == before, "nothing outside the pool was written")
check(ctypes.c_uint.in_dll(L, "oob").value == 0, "no access past the flash")
print(f"{n_ok} checks passed; {len(apps)} apps take {len(owner)} of 428 pages ({len(owner) * 4} KiB), {(428 - len(owner)) * 4} KiB free")
