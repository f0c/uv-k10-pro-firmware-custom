/* Runs the real app against a simulated receiver chip:
 *   cc -DAPP_K10 -I. -o /tmp/sim test/sim.c && /tmp/sim        (from App/apps/freqscan) */
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
/* 64 bit pointers: the 32 bit layout checks do not hold here, nor the ELF section */
#define _Static_assert(...) extern int sim_no_check
#define section(x) unused
#include "../freqscan_app.c"
#undef section
#undef _Static_assert

static app_api_t api;
static uint32_t now, tuned, vfo = 43900000;
static uint16_t reg[256];
static uint32_t txf; static int ct; static uint32_t dcs; static int harm;   /* the signal */
static uint32_t tShown, pathed;
static uint8_t msg = 0xFF, script[16]; static uint32_t at[16]; static int nk; static uint32_t hold = 60; static const uint8_t *more; static int nmore;
static uint16_t cur = 0xFFF0 - 1, dest;          /* the VFO's channel, the memory chosen */
static char scr[8][64]; static int saved; static app_beam_channel_t out; static int result = -1;
static uint8_t blob[4096]; static size_t blobn; static uint8_t fbuf[8][128];
static uint32_t cntOn; static unsigned jitter; static int refuse; static uint32_t toneOn;

static uint16_t rd(uint8_t r) {
    switch (r) {
    case 0x0D: if (!(reg[0x32] & 1) || !txf || now - cntOn < 200) return 0x8000;
        tShown = (harm ? txf * 2 : txf) + (jitter ? (uint32_t)(rand() % (int)jitter) : 0); return (tShown >> 16) & 0x7FF;
    case 0x0E: return (uint16_t)tShown;
    case 0x67: return txf && abs((int)(tuned - txf)) < 1000 ? 300 : harm && abs((int)(tuned - 2 * txf)) < 1000 ? 200 : 60;
    case 0x69: if (!dcs || now - toneOn < 200) return 0x8000; return (dcs >> 12) & 0xFFF;
    case 0x6A: return dcs & 0xFFF;
    case 0x68: if (!ct || now - toneOn < 200) return 0x8000; return (uint16_t)((ct * 10000 + 4842) / 4843);
    } return reg[r]; }
static void wr(uint8_t r, uint16_t v) { if (r == 0x32 && (v & 1)) cntOn = now; if (r == 0x51) toneOn = now; reg[r] = v; if (r == 0x39) { tuned = (uint32_t)v << 16 | reg[0x38]; pathed = 0; } if (r == 0x30 && v == 0xBFF1 && pathed != tuned) { puts("  FAIL antenna path"); exit(1); } }
static int32_t rc(uint8_t op, uint32_t a, void *o) { (void)o; if (op == APP_RADIO_RX_PATH) pathed = a; return 0; }
static int8_t nd(uint8_t k) { return k == APP_KEY_UP ? -1 : k == APP_KEY_DOWN ? 1 : 0; }
static uint64_t dm(uint32_t n, uint32_t d) { return d ? (uint64_t)(n % d) << 32 | n / d : (uint64_t)n << 32; }
static uint16_t ar(uint16_t o, void *b, uint16_t n) { if (o > blobn) return 0; if (o + n > blobn) n = (uint16_t)(blobn - o); memcpy(b, blob + o, n); return n; }
static uint8_t gk(void) { for (int i = 0; i < nk; i++) if (now >= at[i] && now < at[i] + (i == 1 ? hold : 60)) return script[i]; return APP_KEY_INVALID; }
static char snap[64];
static void dl(uint32_t ms) { now += ms; if (now == 1000 + 24000) strcpy(snap, scr[0]); if (now > 60000) { printf("  never left\n"); exit(1); } }
static void nop(void) {} static void nopb(bool b) { (void)b; } static void nop8(uint8_t b) { (void)b; }
static void clr(void) { memset(scr, 0, sizeof scr); }
static void ps(const char *s, uint8_t a, uint8_t b, uint8_t l, uint8_t w) { (void)a; (void)b; (void)w; snprintf(scr[l], 64, "%s", s); if (strlen(s) * w > 126) { printf("  too wide: %s\n", s); exit(1); } }
static void pt(const char *s, uint8_t x, uint8_t y, bool a, bool f) { (void)y; (void)a; (void)f; snprintf(scr[7], 64, "%s", s); if (x + strlen(s) * 4 > 128) { printf("  too wide: %s\n", s); exit(1); } }
static void pi(const char *s, uint8_t x, uint8_t y, bool a, bool f, uint8_t e) { (void)x; (void)y; (void)a; (void)f; (void)e; snprintf(scr[6], 64, "%s", s); }
static char *au(char *o, uint32_t v) { return o + sprintf(o, "%u", v); }
static uint32_t tk(void) { return now; } static uint32_t rf(void) { return vfo; }
static int16_t hr(void *b, uint8_t m, char *f) { (void)m; (void)f; if (msg == 0xFF) return -1; *(uint8_t *)b = msg; return 1; }
static void bg(app_beam_channel_t *c) { memset(c, 0x5A, sizeof *c); c->rx_frequency = vfo; c->tx_offset_frequency = 60000; c->tx_offset_direction = 1; }
static bool vs(const app_beam_channel_t *c) { if (refuse) return false; out = *c; saved = 1; return true; }
static int mr(uint8_t op, uint16_t ch, void *o) { if (ch >= APP_MR_COUNT) return -1; int have = ch < 7 || ch == 41; if (have && op == APP_MR_READ_FULL && o) { app_beam_channel_t *c = o; memset(c, 0, sizeof *c); strcpy(c->name, "KEEPME"); c->scanlist = 3; } return have ? 0 : -1; }
static uint16_t bs(const app_beam_channel_t *c) { if (refuse) return 0xFFFF; out = *c; saved = 2; return 7; }
static int k10(uint8_t op, void *p, uint16_t n) { (void)p; if (op == APP_K10_SAVE_CH) { if (n == 0xFFFF) return cur; if (!saved) return 0; saved = 2; dest = n; } if (op == APP_K10_SCAN_RESULT) result = n; return 1; }

static int bad;
static void ck(int ok, const char *m) { printf("  %s %s\n", ok ? "ok  " : "FAIL", m); bad += !ok; }
static void run(uint8_t mode, uint32_t f, int ctcss, int dcsCode, int rot, int h, unsigned jit, uint8_t key, uint32_t when) {
    memset(&g, 0, sizeof g); memset(reg, 0, sizeof reg); now = 1000; msg = mode; txf = f; ct = ctcss; harm = h; jitter = jit; saved = 0; result = -1; toneOn = 0;
    dcs = dcsCode < 0 ? 0 : golay((uint32_t)dcsCode);
    while (rot--) dcs = dcs >> 1 | (dcs & 1) << 22;
    nk = 0; if (key != APP_KEY_INVALID) { script[nk] = key; at[nk++] = 1000 + when; } for (int i = 0; i < nmore; i++) { script[nk] = more[i]; at[nk++] = 1000 + when + 200 * (uint32_t)(i + 1); } nmore = 0; for (int i = 0; i < 4; i++) { script[nk] = APP_KEY_EXIT; at[nk++] = 1000 + 25000 + 1000 * (uint32_t)i; }
    app_main(&api);
    printf("[%s] [%s] [%s]\n", scr[0], scr[2], scr[4]);
}
#define KEYS(...) do { static const uint8_t k_[] = { __VA_ARGS__ }; more = k_; nmore = sizeof k_; } while (0)
enum { M = APP_KEY_MENU, X = APP_KEY_EXIT, U = APP_KEY_UP, D = APP_KEY_DOWN };
int main(void) {
    FILE *a = fopen("freqscan_assets.bin", "rb"); blobn = fread(blob, 1, sizeof blob, a); fclose(a);
    api.fb = fbuf; api.display_clear = clr; api.status_clear = nop; api.print_string = ps; api.print_tiny = pt; api.print_inverse = pi;
    api.blit_full = nop; api.blit_status = nop; api.get_key = gk; api.delay_ms = dl; api.bk_read = rd; api.bk_write = wr; api.set_af = nop8; api.audio_path = nopb;
    api.rx_freq = rf; api.draw_battery = nop; api.battery_sample = nop; api.backlight_on = nop; api.backlight_update = nop; api.beam_get = bg; api.beam_save = bs; api.vfo_stage = vs;
    api.ticks_ms = tk; api.asset_read = ar; api.uidivmod = dm; api.append_u32 = au; api.handoff_read = hr; api.k10_aprs = k10; api.radio_ctl = rc; api.nav_dir = nd; api.mr = mr;
    static const uint16_t tones[50] = { 670,693,719,744,770,797,825,854,885,915,948,974,1000,1035,1072,1109,1148,1188,1230,1273,1318,1365,1413,1462,1514,1567,1598,1622,1655,1679,1713,1738,1773,1799,1835,1862,1899,1928,1966,1995,2035,2065,2107,2181,2257,2291,2336,2418,2503,2541 };

    puts("frequency and CTCSS 88.5, from the menu of apps"); KEYS(M); run(0xFF, 43850012, 885, -1, 0, 0, 20, APP_KEY_MENU, 5000);
    ck(saved == 1 && out.rx_frequency == 43850000 && out.rx_codetype == 1 && out.rx_code == 8 && out.tx_code == 8 && out.tx_codetype == 1, "into the VFO, with the tone");
    ck(out.tx_offset_frequency == 0 && out.tx_offset_direction == 0 && out.modulation == 0 && !out.name[0] && out.step_setting == 0, "no offset, FM, no name, 2.5 kHz step");
    puts("DCS 023, 6.25 kHz raster, first free memory"); KEYS(M, M); run(0, 44600625, 0, 023, 5, 0, 5, APP_KEY_0, 5000);
    ck(saved == 2 && dest == 7 && !out.name[0] && !out.scanlist && out.rx_frequency == 44600625 && out.rx_codetype == 2 && out.rx_code == 0 && out.step_setting == 2, "memory, code and 6.25 kHz");
    puts("VHF radio seen at its second harmonic"); KEYS(M); run(0, 14550000, 0, -1, 0, 1, 0, APP_KEY_MENU, 3000);
    ck(saved == 1 && out.rx_frequency == 14550000 && out.rx_codetype == 0, "fundamental, saved during the tone search");
    puts("no tone at all"); run(0, 43850000, 0, -1, 0, 0, 0, APP_KEY_INVALID, 0);
    ck(!strcmp(scr[0], "Scan Complete") && !strcmp(scr[4], "Tone:None") && !saved, "complete without one");
    puts("no signal"); KEYS(M); run(0, 0, 0, -1, 0, 0, 0, APP_KEY_MENU, 3000); ck(!saved && !strcmp(scr[2], "---.-----"), "MENU does nothing");
    puts("tone on the VFO's frequency"); KEYS(M); run(1, vfo, 1000, -1, 0, 0, 0, APP_KEY_MENU, 4000);
    ck(saved == 1 && out.rx_frequency == vfo && out.tx_offset_frequency == 60000 && out.tx_offset_direction == 1 && out.rx_code == 12, "the shift stays");
    puts("tone, none there"); run(1, vfo, 0, -1, 0, 0, 0, APP_KEY_MENU, 20000); ck(!saved && !strcmp(scr[0], "Scan Failed"), "failed, nothing kept");
    puts("for the menu"); run(2, vfo, 0, 0754, 0, 0, 0, APP_KEY_MENU, 4000); ck(result == (2 << 8 | 103) && !saved, "the code goes back to the menu");
    puts("for the menu, key 0"); run(2, vfo, 885, -1, 0, 0, 0, APP_KEY_0, 4000); ck(!saved && result == -1, "no memory from there");
    cur = 5;
    puts("on memory 6: MENU MENU MENU"); KEYS(M, M); run(1, vfo, 1000, -1, 0, 0, 0, M, 4000); ck(saved == 2 && dest == 5 && !strcmp(out.name, "KEEPME") && out.scanlist == 3 && out.rx_code == 12, "back into it, name and list kept");
    puts("memory by its number"); KEYS(0, 0, 4, 2, M, M); run(0, 43850000, 885, -1, 0, 0, 0, M, 5000); ck(saved == 2 && dest == 41, "0042");
    puts("a number that is none"); KEYS(9, 9, 9, 9, X); run(0, 43850000, 885, -1, 0, 0, 0, M, 5000); ck(!saved && !strcmp(scr[0], "Scan Complete"), "stays on the old one, EXIT goes back");
    puts("half a number"); KEYS(0, 4, X); run(0, 43850000, 885, -1, 0, 0, 0, M, 5000); ck(!strcmp(snap, "Save:0---"), "EXIT takes the last digit");
    puts("arrows"); KEYS(D, D, U, D, M, M); run(0, 43850000, 885, -1, 0, 0, 0, M, 5000); ck(saved == 2 && dest == 7, "6 -> 8"); cur = 0;
    puts("arrow down from the first"); KEYS(U, M, M); run(0, 43850000, 885, -1, 0, 0, 0, M, 5000); ck(saved == 2 && dest == 1023, "1024");
    puts("arrow held"); KEYS(D); hold = 2000; run(0, 43850000, 885, -1, 0, 0, 0, M, 5000); ck(g.ch > 20 && g.ch < 40, "repeats"); hold = 60; cur = 0xFFEF;
    refuse = 1; puts("refused by the radio"); KEYS(M); run(0, 43850000, 885, -1, 0, 0, 0, APP_KEY_MENU, 5000); ck(!saved && !strcmp(scr[0], "Not Saved"), "says so"); refuse = 0;
    int n = 0; for (int i = 0; i < 50; i++) for (int d = -3; d <= 3; d++) n += ctcssIndex((uint16_t)(tones[i] + d)) == i; ck(n == 350, "all 50 CTCSS tones, 0.3 Hz off");
    n = 0; uint8_t *lo = blob + DCS_LOW; for (int i = 0; i < 104; i++) { uint32_t w = golay(lo[i] | (i >= 64 ? 256u : 0u)); for (int r = 0; r < 23; r++) { n += dcsIndex(w) != NONE; w = w >> 1 | (w & 1) << 22; } } ck(n == 104 * 23, "every DCS code at every rotation is some code of the table");
    printf("%s\n", bad ? "FAILED" : "all passed"); return bad;
}
