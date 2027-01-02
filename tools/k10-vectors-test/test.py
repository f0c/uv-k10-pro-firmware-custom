#!/usr/bin/env python3
"""protocol.json: the same bytes for the firmware, the iPhone and Android apps and CHIRP. The firmware's own code makes or
reads them here (compiled on this computer); the apps' tests encode and decode them.
    python3 test.py            is protocol.json still what the firmware does?
    python3 test.py --write    write it anew after a change of the firmware"""
import json, os, re, struct, subprocess, sys, tempfile
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../.."); OUT = os.path.join(HERE, "protocol.json")
def src(p): return open(os.path.join(ROOT, p)).read()
def part(p, a, b): s = src(p); i = s.index(a); return s[i:s.index(b, i + len(a)) + len(b)] + chr(10)
version = re.search(r'K10_BLE_VERSION "(.*?)"', src("App/version.h"))[1]
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
typedef int DCS_CodeType_t; typedef struct { uint32_t Frequency; int CodeType; uint8_t Code; } FC;
typedef struct { FC freq_config_RX, freq_config_TX; uint32_t TX_OFFSET_FREQUENCY; uint8_t TX_OFFSET_FREQUENCY_DIRECTION, Modulation, TX_LOCK, BUSY_CHANNEL_LOCK, OUTPUT_POWER, CHANNEL_BANDWIDTH, DTMF_PTT_ID_TX_MODE, STEP_SETTING, Compander, SCANLIST_PARTICIPATION; bool FrequencyReverse; uint16_t Band; char Name[16]; } VFO_Info_t;
#define ENABLE_FEAT_F4HWN 1
#define ENABLE_KEEP_MEM_NAME 1
#define ENABLE_K10 1
#define ENABLE_K10_LANG 1
#define IS_MR_CHANNEL(c) ((c) < 1024)
#define IS_FREQ_CHANNEL(c) ((c) >= 1024)
#define FREQ_CHANNEL_FIRST 1024
#define MIN(a, b) ((a) < (b) ? (a) : (b))
static uint8_t F[0x10000]; static void PY25Q16_WriteBuffer(uint32_t a, const void *p, uint32_t n, bool x) { memcpy(F + a, p, n); }
""" + part("App/misc.h", "typedef union {\n    struct {\n        uint16_t\n            band", "} ChannelAttributes_t;") + r"""
static uint16_t attr; static void MR_SetChannelAttributes(uint16_t c, ChannelAttributes_t *a) { attr = a->__val; }
""" + part("App/k10_lang.c", "bool K10_LANG_Wide(", "void K10_LANG_Trim(char *s)\n{") + part("App/k10_lang.c", "    char *p = s + strlen(s);", "\n}\n") + part("App/settings.c", "void SETTINGS_SaveChannelName(", "\n}\n") + part("App/settings.c", "void SETTINGS_UpdateChannel(", "\n}\n") + part("App/settings.c", "void SETTINGS_SaveChannel(uint16_t", "\n}\n") \
 + part("App/dcs.c", "const uint16_t CTCSS_Options[50]", "};") + part("App/driver/k10_ble.c", "uint16_t K10_BLE_Crc8408(", "\n}\n") + "enum {\n    OUTPUT_POWER_USER" + part("App/settings.h", ",\n    OUTPUT_POWER_LOW1", "};") \
 + part("App/app/k10_proto.h", "typedef struct __attribute__((packed)) {\n    uint8_t  Status;", "} K10_SiStatus_t;") + part("App/app/k10_rflog.c", "typedef struct {\n    uint32_t freq;", "} rec_t;") \
 + part("App/apps/app_api.h", "#define APP_K10_TRACK_BASE", "} app_k10_live_t;") + "#define APP_NAME_LEN 16\n" + part("App/apps/app_config_proxy.h", "#define APP_CONFIG_PROXY_MAGIC", "\n") + part("App/apps/app_config_proxy.h", "typedef struct app_config_proxy", "} app_config_proxy_t;") + src("App/apps/sat_pass.h") + r"""
static uint16_t rd16(const uint8_t *p) { return p[0] | p[1] << 8; } static uint32_t rd32(const uint8_t *p) { return rd16(p) | (uint32_t)rd16(p + 2) << 16; }
static struct { uint32_t a, b; uint16_t c, d; uint8_t e, f, g, h; } T; static uint8_t K10_PROTO_LiveTune(uint32_t a, uint32_t b, uint16_t c, uint16_t d, uint8_t e, uint8_t f, uint8_t g, uint8_t h) { T.a = a; T.b = b; T.c = c; T.d = d; T.e = e; T.f = f; T.g = g; T.h = h; return 0; }
typedef struct { struct { uint16_t ID, Size; } Header; uint8_t Data[256]; } cmd_t;
static void live(const cmd_t *pUART_Command) { do { """ + part("App/app/uart.c", "            if (pUART_Command->Header.Size < 16u) break;", "K10_PROTO_LiveTune(rx_hz, tx_hz, tx_tone, rx_tone, flags, vfo, mod, bw);") + r""" (void)status; } while (0); }
static uint8_t P[512]; static int erased; enum { APP_PHONE_SAT = 1 }; static int APP_PhoneWelcome(void) { return 0; } static uint32_t aos, los; static void K10_PROTO_SatPass(uint32_t a, uint32_t l) { aos = a; los = l; }
static void PY25Q16_SectorErasePhysical(uint32_t a) { erased++; } static void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { memcpy(P + a - SAT_PASS_BASE, p, n); }
""" + part("App/app/uart.c", "static void k10_sat_pass(", "\n}\n") + r"""
static void hex(const char *n, const void *p, size_t k) { printf("%s ", n); for (size_t i = 0; i < k; i++) printf("%02x", ((const uint8_t *)p)[i]); puts(""); }
static int tone(int t) { for (int i = 0; i < 50; i++) if (CTCSS_Options[i] == t) return i; return -1; }
static uint8_t in[600]; static int rd(void) { char s[1300]; if (scanf("%1299s", s) != 1) return 0; int n = strlen(s) / 2; for (int i = 0; i < n; i++) sscanf(s + 2 * i, "%2hhx", in + i); return n; }
int main(void) { char k[32]; while (scanf("%31s", k) == 1) {
  if (!strcmp(k, "channel")) { unsigned rx, off, dir, pw, wide, mod, st, rt, tt, bcl, lk, cmp, sl, band, rev; char name[16]; scanf("%u%u%u%u%u%u%u%u%u%u%u%u%u%u%u%15s", &rx, &off, &dir, &pw, &wide, &mod, &st, &rt, &tt, &bcl, &lk, &cmp, &sl, &band, &rev, name);
    VFO_Info_t v = { 0 }; v.freq_config_RX.Frequency = rx; v.TX_OFFSET_FREQUENCY = off; v.TX_OFFSET_FREQUENCY_DIRECTION = dir; const uint8_t power[] = { OUTPUT_POWER_LOW1, OUTPUT_POWER_MID, OUTPUT_POWER_HIGH }; v.OUTPUT_POWER = power[pw]; v.CHANNEL_BANDWIDTH = !wide; v.Modulation = mod; v.STEP_SETTING = st;
    if (rt) { v.freq_config_RX.CodeType = 1; v.freq_config_RX.Code = tone(rt); } if (tt) { v.freq_config_TX.CodeType = 1; v.freq_config_TX.Code = tone(tt); } v.BUSY_CHANNEL_LOCK = bcl; v.TX_LOCK = lk; v.Compander = cmp; v.SCANLIST_PARTICIPATION = sl; v.Band = band; v.FrequencyReverse = rev; strcpy(v.Name, name);
    memset(F, 0xFF, sizeof F); SETTINGS_SaveChannel(3, 0, &v, 3); hex("record", F + 48, 16); hex("name", F + 0x4000 + 48, 16); hex("attribute", &attr, 2); }
  else if (!strcmp(k, "frame")) { int n = rd(); uint16_t c = K10_BLE_Crc8408(in, n); hex("crc", &c, 2); }
  else if (!strcmp(k, "live")) { cmd_t c; int n = rd(); c.Header.Size = n; memcpy(c.Data, in, n); memset(&T, 0, sizeof T); live(&c); printf("live %u %u %u %u %u %u %u %u\n", T.a, T.b, T.c, T.d, T.e, T.f, T.g, T.h); }
  else if (!strcmp(k, "pass")) { int n = rd(); memset(P, 0xFF, sizeof P); aos = los = 0; k10_sat_pass(in, n); printf("pass %u %u %d\n", aos, los, !memcmp(P, "SPG1", 4) && !memcmp(P + 4, in, n)); }
  else if (!strcmp(k, "sizes")) printf("sizes %zu %zu %zu %zu %zu\n", sizeof(K10_SiStatus_t), sizeof(rec_t), sizeof(app_k10_pt_t), sizeof(app_k10_wp_t), sizeof(app_config_proxy_t));
  else if (!strcmp(k, "si")) { int n = rd(); K10_SiStatus_t s; memcpy(&s, in, n); printf("si %u %u %u %u %u %d %u %u %u %u %u %u\n", s.Status, s.Active, s.Mode, s.Bw, s.FreqHz, s.BfoHz, s.AgcAtten, s.Volume, s.Rssi, s.Snr, s.Present, s.Reserved); }
  else if (!strcmp(k, "rflog")) { rec_t r; memset(&r, 0, sizeof r); unsigned a[9]; for (int i = 0; i < 9; i++) scanf("%u", a + i); r.freq = a[0]; r.utc = a[1]; r.seconds = a[2]; r.channel = a[3]; r.flags = a[4]; r.level = a[5]; r.ver = a[6]; r.seq = a[7]; r.done = a[8]; hex("rflog", &r, sizeof r); }
  else if (!strcmp(k, "point")) { app_k10_pt_t p; int la, lo, al; unsigned t, v, g; scanf("%u%d%d%d%u%u", &t, &la, &lo, &al, &v, &g); p.utc = t; p.lat = la; p.lon = lo; p.alt = al; p.kmh = v; p.tag = g ? APP_K10_PT_FIRST : APP_K10_PT; hex("point", &p, sizeof p); }
  else if (!strcmp(k, "waypoint")) { app_k10_wp_t w; memset(&w, 0, sizeof w); int la, lo; unsigned t; scanf("%u%d%d%15s", &t, &la, &lo, w.name); w.state = APP_K10_WP; w.utc = t; w.lat = la; w.lon = lo; hex("waypoint", &w, sizeof w); }
  else if (!strcmp(k, "proxy")) { app_config_proxy_t p; memset(&p, 0, sizeof p); unsigned o, l, m; char name[17]; scanf("%u%u%u ", &o, &l, &m); fgets(name, 17, stdin); name[strcspn(name, "\n")] = 0; p.magic = APP_CONFIG_PROXY_MAGIC; memcpy(p.target_name, name, strlen(name)); p.target_offset = o; p.target_len = l; p.target_magic = m; hex("proxy", &p, sizeof p); }
 } return 0; }
"""
cases, ask, want, bad = [], [], [], 0
def case(kind, name, given, *hexes): cases.append(dict(kind=kind, name=name, given=given, **dict(hexes)))
def run(lines):
    with tempfile.TemporaryDirectory() as d:
        open(d + "/t.c", "w").write(C); env = {k: v for k, v in os.environ.items() if k not in ("CC", "LIBRARY_PATH")}
        subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", d + "/t.c", "-o", d + "/t"], check=True, env=env)
        r = subprocess.run([d + "/t"], input="\n".join(lines) + "\n", capture_output=True, text=True); assert r.returncode == 0, r.stderr[:800]; return r.stdout.strip().split("\n")
SESSION = 0x4B313050
CH = [("simplex", dict(rx=14464000, offset=0, dir=0, power=2, wide=1, mod=0, step=4, rxTone=0, txTone=0, busyLock=0, txLock=0, compander=0, scanlist=0, name="APRS"), 2),
      ("repeater", dict(rx=43875000, offset=500000, dir=2, power=0, wide=0, mod=0, step=5, rxTone=885, txTone=1318, busyLock=1, txLock=1, compander=2, scanlist=5, name="BJ-Rpt.1"), 5),
      ("airband", dict(rx=11810000, offset=0, dir=0, power=1, wide=1, mod=1, step=6, rxTone=0, txTone=0, busyLock=0, txLock=1, compander=0, scanlist=255, name="TOWER-1234"), 1),
      ("utf8", dict(rx=43950000, offset=0, dir=0, power=2, wide=1, mod=0, step=4, rxTone=0, txTone=0, busyLock=0, txLock=0, compander=0, scanlist=0, name="福州中继1"), 5),
      ("umlaut", dict(rx=43950000, offset=0, dir=0, power=2, wide=1, mod=0, step=4, rxTone=0, txTone=0, busyLock=0, txLock=0, compander=0, scanlist=0, name="KölnDB0XX"), 5)]
for n, g, band in CH: ask.append("channel " + " ".join(str(g[k]) for k in ("rx", "offset", "dir", "power", "wide", "mod", "step", "rxTone", "txTone", "busyLock", "txLock", "compander", "scanlist")) + f" {band} 0 {g['name']}"); want.append(("channel", n, g))
# requests: written down here, the firmware reads them back
live = [("both", dict(rx=145990000, tx=437800000, txTone=670, rxTone=0, noAck=0, vfo=0, mod=0, bw=0, squelch=0)), ("asItIs", dict(rx=437550000, tx=0, txTone=65535, rxTone=65535, noAck=1, vfo=255, mod=255, bw=255, squelch=None))]
bodies = []
for n, g in live:
    fl = g["noAck"] | (0 if g["squelch"] is None else g["squelch"] + 1 << 4); b = struct.pack("<IIHHBBBB", g["rx"], g["tx"], g["txTone"], g["rxTone"], fl, g["vfo"], g["mod"], g["bw"])
    ask.append("live " + b.hex()); want.append(("live", n, g, b, [g["rx"], g["tx"], g["txTone"], g["rxTone"], fl, g["vfo"], g["mod"], g["bw"]])); bodies.append((0x07D0, b))
pts = [[-100, 60, 2100], [0, 0, 420], [120, -5, 2300]]
ps = dict(flags=2, aos=1798600000, los=1798600600, down=43780000, up=14599000, tone=670, name="ISS", points=pts)
b = struct.pack("<BBHIIII8s", 2, 3, 670, ps["aos"], ps["los"], ps["down"], ps["up"], b"ISS") + b"".join(struct.pack("<bbH", *p) for p in pts)
ask.append("pass " + b.hex()); want.append(("pass", "ISS", ps, b)); bodies.append((0x07D4, b))
for n, g in (("am", dict(mode=1, hz=9410000, bfo=0, bw=1, agc=0, vol=63, flags=0)), ("usb", dict(mode=3, hz=14230000, bfo=-350, bw=2, agc=11, vol=30, flags=1))):
    bodies.append((0x07D6, struct.pack("<BBIhBBBB", 1, g["mode"], g["hz"], g["bfo"], g["bw"], g["agc"], g["vol"], g["flags"]))); case("siTune", n, g, ("body", bodies[-1][1].hex()))
g = dict(mode=1, hz=5900000, step=5, count=30); bodies.append((0x07D6, struct.pack("<BBIHB", 3, 1, 5900000, 5, 30))); case("siScan", "49m", g, ("body", bodies[-1][1].hex()))
case("siScanReply", "three points", dict(hz=5900000, step=5, points=[[10, 0], [45, 21], [12, 1]]), ("body", (bytes([0, 3, 3, 0]) + bytes([10, 0, 45, 21, 12, 1])).hex()))
g = dict(status=0, active=1, mode=2, bw=3, hz=7050000, bfo=-125, agc=12, vol=40, rssi=33, snr=9, present=1, muted=1); b = struct.pack("<BBBBIhBBBBBB", *g.values()); ask.append("si " + b.hex()); want.append(("si", "lsb", g, b))
bodies += [(0x02C3, struct.pack("<IHHI", 0x0CA000, 128, 0, SESSION)), (0x0730, bytes([5, 0])), (0x0760, struct.pack("<BBIHI", 5, 0, 0x1000, 128, SESSION))]
for cmd, b in bodies: p = struct.pack("<HH", cmd, len(b)) + b; ask.append("frame " + p.hex()); want.append(("frame", f"0x{cmd:04X}", cmd, b, p))
LOG = [("received", dict(freq=43750000, utc=1798611785, seconds=12, channel=0xFFFF, flags=0x20, level=101, ver=1, seq=77, done=0xA5)), ("sent", dict(freq=14464000, utc=0, seconds=3, channel=16, flags=0x21, level=6, ver=1, seq=78, done=0xA5))]
for n, g in LOG: ask.append("rflog " + " ".join(map(str, g.values()))); want.append(("rflog", n, g))
for n, g in (("first", dict(utc=1798600000, lat=-30123456, lon=120500001, alt=-7, kmh=88, first=1)), ("next", dict(utc=1798600005, lat=30123456, lon=-120500001, alt=1234, kmh=0, first=0))): ask.append("point " + " ".join(map(str, g.values()))); want.append(("point", n, g))
g = dict(utc=1798611785, lat=30000000, lon=-120000000, name="14:23:05"); ask.append("waypoint " + " ".join(map(str, g.values()))); want.append(("waypoint", "marked", g))
PX = [("station", "APRS", 28, 110, 0x38435041), ("cw", "CW Mem", 0, 100, 0x324D5743), ("si", "SW Radio", 0, 24, 0x4C434953)]
for n, a, o, l, m in PX: ask.append(f"proxy {o} {l} {m} {a}"); want.append(("proxy", n, dict(app=a, offset=o, length=l, magic=m)))
ask.append("sizes"); out = run(ask); it = iter(out); take = lambda k: (lambda l: (l[1:] if l[0] == k else sys.exit(f"{k}: {l}")))(next(it).split())
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
for w in want:
    k, n, g = w[:3]
    if k == "channel": case(k, n, g, ("record", take("record")[0]), ("nameBytes", take("name")[0]), ("attribute", take("attribute")[0]))
    elif k == "live": check([int(x) for x in take("live")] == w[4], f"0x07D0 {n}: the firmware reads what was meant"); case("liveTune", n, g, ("body", w[3].hex()))
    elif k == "pass": check([int(x) for x in take("pass")] == [g["aos"], g["los"], 1], "0x07D4: taken, kept as sent"); case("satPass", n, g, ("body", w[3].hex()))
    elif k == "si": check([int(x) for x in take("si")] == list(g.values()), "0x07D7: the status"); case("siStatus", n, g, ("body", w[3].hex()))
    elif k == "frame": case(k, n, dict(cmd=g, body=w[3].hex()), ("frame", (b"\xab\xcd" + struct.pack("<H", len(w[4])) + w[4] + bytes.fromhex(take("crc")[0]) + b"\xdc\xba").hex()))
    elif k == "proxy": case("appConfig", n, dict(g, session=SESSION), ("body", (bytes([0, 0]) + struct.pack("<I", SESSION) + bytes.fromhex(take("proxy")[0])).hex()))
    else: case({"rflog": "rfLog", "point": "trackPoint", "waypoint": "waypoint"}[k], n, g, ("record", take(k)[0]))
check(take("sizes") == ["16", "32", "16", "32", "28"], "record sizes")
text = "{\n \"about\": \"Made by tools/k10-vectors-test/test.py --write from the firmware's code. Do not edit.\",\n \"cases\": [\n" + ",\n".join("  " + json.dumps(c, ensure_ascii=False) for c in cases) + "\n ]\n}\n"
if "--write" in sys.argv: open(OUT, "w").write(text); print(f"{len(cases)} cases written")
check(os.path.exists(OUT) and open(OUT).read() == text, f"protocol.json is what the firmware does: {len(cases)} cases, {len({c['kind'] for c in cases})} kinds")
sys.exit(bad > 0)
