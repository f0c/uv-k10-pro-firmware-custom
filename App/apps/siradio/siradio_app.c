/*
 * SW Radio - overlay app for the UV-K10 Pro's Si4732 (AM / shortwave / SSB,
 * plus FM). The firmware works the chip (App/app/k10_proto.c, K10_PROTO_SiRemote);
 * this is its screen and its keys (APP_K10_SI, firmware 1.3.6). The phone app's
 * shortwave page does the same with command 0x07D6, so both work together: a
 * station tuned on one shows on the other, and the audio goes to the phone. The
 * firmware opens this app when the phone starts the receiver.
 *
 * Keys: LEFT/RIGHT (UP/DOWN) tune one step, held: search (FM and AM) or repeat (SSB) · MENU or V/M: mode FM/AM/LSB/USB ·
 *   * step · 2 or A/B: bandwidth · 0 or BAND: next broadcast band ·
 *   F + 0/4-9 (or F F, then any digits) = frequency in kHz, F/MENU to set
 *   it, EXIT to cancel · EXIT quits.
 */

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "../app_api.h"

enum { M_FM, M_AM, M_LSB, M_USB, M_N };

typedef struct {
    uint8_t  mode, step[3], bw[2];   /* step: FM, AM, SSB · bw: AM, SSB */
    uint32_t hz[M_N];
} cfg_t;

typedef struct __attribute__((packed)) {   /* saved: within the 16-byte local config */
    uint16_t fm10k, amk;
    uint32_t lsb, usb;
    uint8_t  mode, st, bwv;
} saved_t;

typedef struct __attribute__((packed)) {   /* K10_SiStatus_t */
    uint8_t  status, active, mode, bw;
    uint32_t hz;
    int16_t  bfo;
    uint8_t  agc, vol, rssi, snr, present, muted;
} status_t;
_Static_assert(sizeof(status_t) == 16, "K10_SiStatus_t");

struct globals {
    uint8_t  inLen;
    bool     running, entry, ok, fArm;
    char     in[6];
    cfg_t    c;
    status_t st;
    const app_api_t *A;
};
static struct globals g;
#define A (g.A)

uint64_t __aeabi_uidivmod(uint32_t n, uint32_t d){ return A->uidivmod(n, d); }
uint64_t __aeabi_uidiv(uint32_t n, uint32_t d) __attribute__((alias("__aeabi_uidivmod")));
uint64_t __aeabi_idivmod(int32_t n, int32_t d){ return A->idivmod(n, d); }
uint64_t __aeabi_idiv(int32_t n, int32_t d) __attribute__((alias("__aeabi_idivmod")));

static const char     kMode[M_N][4] = { "FM", "AM", "LSB", "USB" };
static const uint32_t kLo[M_N] = { 64000000u, 150000u, 150000u, 150000u };
static const uint32_t kHi[M_N] = { 108000000u, 30000000u, 30000000u, 30000000u };
/* steps in Hz: FM 10k/50k/100k/1M; AM 1k/5k/9k/10k/100k; SSB 10/50/100/500/1k/5k */
static const uint32_t kStep[3][6] = {
    { 10000u, 50000u, 100000u, 1000000u, 0, 0 },
    { 1000u, 5000u, 9000u, 10000u, 100000u, 0 },
    { 10u, 50u, 100u, 500u, 1000u, 5000u },
};
/* AM_CHANNEL_FILTER codes 0..6 = 6/4/3/2/1/1.8/2.5 kHz; SSB AUDIOBW 0..5 = 1.2/2.2/3/4/0.5/1 kHz */
static const char kBwAm[7][4]  = { "6k", "4k", "3k", "2k", "1k", "1.8", "2.5" };
static const char kBwSsb[6][4] = { "1.2", "2.2", "3k", "4k", ".5k", "1k" };
/* broadcast bands, kHz: nextBand goes to their start, the search through them */
#define BANDS 14u
static const uint16_t kBand[BANDS][2] = {
    { 531, 1602 },    { 3200, 3400 },   { 3900, 4000 },   { 4750, 5060 },   { 5900, 6200 },
    { 7200, 7450 },   { 9400, 9900 },   { 11600, 12100 }, { 13570, 13870 }, { 15100, 15830 },
    { 17480, 17900 }, { 18900, 19020 }, { 21450, 21850 }, { 25670, 26100 },
};

static void clearLine(uint8_t l) { for (uint8_t x = 0; x < 128; x++) A->fb[l][x] = 0; }

/* ---------------------------------------------------------------- Si4732 */
/* n bytes of a 0x07D6 command in b; the answer into g.st */
static bool svc(uint8_t *b, uint16_t n)
{
    const int k = A->k10_aprs(APP_K10_SI, b, n);
    for (uint8_t i = 0; i < sizeof(g.st); i++) ((uint8_t *)&g.st)[i] = b[i];
    return k == 1;
}
static bool isSsb(void) { return g.c.mode >= M_LSB; }
static uint8_t si(void) { return isSsb() ? 2 : g.c.mode; }   /* step index */

/* what is on the screen from what is tuned */
static bool adopt(void)
{
    cfg_t *const c = &g.c;
    const uint8_t m = g.st.mode;
    const uint32_t hz = g.st.hz + (m >= M_LSB ? (uint32_t)(int32_t)g.st.bfo : 0u);
    uint8_t none = 0, *const w = m == M_AM ? &c->bw[0] : m >= M_LSB ? &c->bw[1] : &none;
    if (m >= M_N || (c->mode == m && c->hz[m] == hz && (w == &none || *w == g.st.bw))) return false;
    c->mode = m; c->hz[m] = hz; *w = g.st.bw;
    return true;
}
/* what: 1 tune, 2 stop; first: volume, AGC and speaker as the app wants them */
static void command(uint8_t what, bool first)
{
    uint8_t b[sizeof(status_t)];
    const uint8_t m = g.c.mode, x = first ? 0u : 0xFFu;
    const uint32_t hz = g.c.hz[m];
    b[0] = what; b[1] = m;
    b[2] = (uint8_t)hz; b[3] = (uint8_t)(hz >> 8); b[4] = (uint8_t)(hz >> 16); b[5] = (uint8_t)(hz >> 24);
    b[6] = b[7] = 0;
    b[8] = m == M_AM ? g.c.bw[0] : isSsb() ? g.c.bw[1] : 0xFFu;
    b[9] = x; b[10] = first ? 63u : 0xFFu; b[11] = x;
    svc(b, what == 1u ? 12u : 1u);
    g.ok = g.st.active && !g.st.status;
}
static void tune(void) { command(1, false); }
/* a mode: the chip starts anew, for SSB with its patch (about 1 s) */
static void setMode(bool first)
{
    if (isSsb()) {
        for (uint8_t l = 3; l < 7; l++) clearLine(l);
        A->print_normal("Loading SSB patch...", 0, 127, 4);
        A->blit_full();
    }
    command(1, first);
}

/* ------------------------------------------------------------------- UI */
static char *put(char *o, const char *s) { while (*s) *o++ = *s++; return o; }
__attribute__((noinline)) static char *putu(char *o, uint32_t v) { return A->append_u32(o, v); }

static void stepText(char *o, uint32_t s)
{
    if (s >= 1000u) { o = putu(o, s / 1000u); *o++ = 'k'; }
    else o = putu(o, s);
    *o = 0;
}

/* lines 5-6: IARU S-meter / dBuV / SNR text and bar, pushed alone (pages 6, 7) every 0.5 s;
 * a whole-screen blit is heard as a flutter while the speaker is on.
 * Si4732 RSSI is in dBuV (50 ohm: dBm = dBuV - 107).
 * IARU Region 1: HF (AM/LSB/USB, <= 30 MHz) S9 = -73 dBm, FM (VHF) S9 = -93 dBm; 6 dB/S-unit. */
static void drawRsq(bool blit)
{
    char b[24], *o;
    clearLine(5); clearLine(6);
    if (!g.ok) return;
    const int16_t dbm = (int16_t)g.st.rssi - 107;
    const int16_t s9 = (g.c.mode == M_FM) ? -93 : -73;
    const int16_t s1 = s9 - 48;
    uint8_t lvl;
    o = put(b, "S");
    if (dbm >= s9) {
        uint8_t over = (uint8_t)(dbm - s9);
        if (over > 40u) over = 40u;
        o = putu(o, 9u);
        if (over) { *o++ = '+'; o = putu(o, over); }
        lvl = (uint8_t)(9u + over / 10u);
    } else if (dbm < s1) {
        o = putu(o, 0u);
        lvl = 0u;
    } else {
        const uint8_t s = (uint8_t)((uint16_t)(dbm - (s1 - 6)) / 6u);
        o = putu(o, s);
        lvl = s;
    }
    *o++ = ' '; o = putu(o, g.st.rssi); o = put(o, "dBuV N"); o = putu(o, g.st.snr); *o = 0;
    A->print_normal(b, 0, 127, 5);
    const uint8_t w = (uint8_t)((uint16_t)lvl * 127u / 13u);   /* 0..13: S0..S9+40 */
    for (uint8_t x = 0; x < w; x++) A->fb[6][x] = 0x3C;
    if (blit) { A->blit_page(6); A->blit_page(7); }
}

static void drawStatus(void)
{
    A->status_clear();
    A->draw_battery();
    A->print_tiny("SI4732", 2, 1, true, true);
    if (g.fArm) A->print_tiny("F", 30, 1, true, true);
    if (g.st.muted) A->print_tiny("MUTE", 38, 1, true, true);     /* by the phone */
    A->blit_status();
}

/* lines 1-2: the frequency alone (pages 2, 3), for tuning steps */
static void drawFreq(void)
{
    clearLine(1); clearLine(2);
    A->draw_frequency(g.c.hz[g.c.mode] / 10u, 16, 1);
    A->blit_page(2); A->blit_page(3);
}

/* ---------------------------------------------------------------- search
 * AM goes through the broadcast bands, on the 9 kHz grid below 1800 kHz (10 kHz with
 * the 10 kHz step) and 5 kHz above; FM every 100 kHz, 87.5-108 MHz (64-108 when it
 * starts below). A station is a rise of 6 dB over the lowest RSSI + SNR since the start,
 * over the chip's own seek thresholds; the search ends past its top and goes back to it.
 * The firmware keeps the state of before, so that a phone tuning meanwhile is noticed. */
static void hardTune(uint32_t hz)
{
    const bool fm = g.c.mode == M_FM;
    const uint16_t v = (uint16_t)(hz / (fm ? 10000u : 1000u));
    const uint8_t c[5] = { fm ? 0x20 : 0x40, 0, (uint8_t)(v >> 8), (uint8_t)v, 0 };
    static const uint8_t q[1] = { 0x14 };              /* GET_INT_STATUS, until the tune is complete */
    uint8_t r[1];
    A->si_io(c, fm ? 4 : 5, 0, 0, 100);
    for (uint8_t i = 0; i < 40u; i++) {
        A->delay_ms(5);
        if (A->si_io(q, 1, r, 1, 20) && (r[0] & 1u)) break;
    }
}
static void mute(uint8_t v)
{
    const uint8_t c[6] = { 0x12, 0, 0x40, 0x01, 0, v };
    A->si_io(c, 6, 0, 0, 20);
}
static uint32_t nextHz(uint32_t hz, int8_t d, bool low)
{
    const bool fm = g.c.mode == M_FM;
    uint32_t k = hz / 1000u;
    const uint32_t s = fm ? 100u : k >= 1800u ? 5u : g.c.step[1] == 3u ? 10u : 9u;
    k = d > 0 ? (k / s + 1u) * s : (k - 1u) / s * s;
    if (fm) {
        const uint32_t lo = low ? 64000u : 87500u;
        if (k > 108000u) k = lo;
        else if (k < lo) k = 108000u;
    } else if (d > 0) {
        uint8_t i = 0;
        while (i < BANDS && kBand[i][1] < k) i++;
        if (i == BANDS) i = 0;
        if (k < kBand[i][0] || k > kBand[i][1]) k = kBand[i][0];
    } else {
        uint8_t i = BANDS;
        while (i && kBand[i - 1u][0] > k) i--;
        if (!i) i = BANDS;
        if (k > kBand[i - 1u][1]) k = kBand[i - 1u][1];
    }
    return k * 1000u;
}
static void search(uint8_t held)
{
    const bool fm = g.c.mode == M_FM;
    const int8_t d = A->nav_dir(held);
    uint8_t b[sizeof(status_t)], low = 0xFF, best = 0;
    uint32_t *const h = &g.c.hz[g.c.mode];
    const uint32_t start = *h;
    uint32_t top = start;
    A->print_tiny("SEARCH", 38, 1, true, true);
    A->blit_status();
    b[0] = 3; svc(b, 1);                               /* nothing for the phone meanwhile */
    mute(3);
    for (uint16_t left = fm ? 441u : 1100u; ; left--) {
        const uint8_t key = A->get_key();
        if (key == APP_KEY_INVALID) held = key;
        else if (key != held && key != APP_KEY_SAVER && key != APP_KEY_WAKE) { top = *h; break; }
        svc(b, 0);
        if (!g.st.active || g.st.mode != g.c.mode || g.st.hz != start) {     /* the phone */
            mute(0);
            adopt();
            b[0] = 0xFF; svc(b, 1);                    /* its audio again */
            return;
        }
        const uint8_t v = (uint8_t)(g.st.rssi + g.st.snr);
        const bool ok = fm ? g.st.rssi >= 20u && g.st.snr >= 3u : g.st.rssi >= 25u && g.st.snr >= 5u;
        if (v < low) low = v;
        if (*h != start && ok && v >= low + 6u && v > best) { best = v; top = *h; }
        else if (best && (!ok || v + 3u <= best)) break;
        if (!left) break;
        *h = nextHz(*h, d, start < 87500000u);
        hardTune(*h);
        if (key != APP_KEY_SAVER) drawFreq();
        A->backlight_update();
    }
    *h = top;
    hardTune(top);                                     /* the firmware may find nothing changed */
    tune();
    mute(0);
}

static void draw(void)
{
    char b[24], *o;
    A->display_clear();
    drawStatus();
    if (!g.ok) {
        A->print_normal("Si4732 not ready", 0, 127, 3);
        A->blit_full();
        return;
    }
    if (g.entry) {
        o = put(b, "> "); for (uint8_t i = 0; i < g.inLen; i++) *o++ = g.in[i];
        o = put(o, " kHz"); *o = 0;
        A->print_string(b, 0, 127, 1, 8);
    } else {
        A->draw_frequency(g.c.hz[g.c.mode] / 10u, 16, 1);
    }
    o = put(b, kMode[g.c.mode]);
    o = put(o, "  BW ");
    o = put(o, g.c.mode == M_AM ? kBwAm[g.c.bw[0]] : isSsb() ? kBwSsb[g.c.bw[1]] : "-");
    o = put(o, "  ST ");
    stepText(o, kStep[si()][g.c.step[si()]]);
    A->print_normal(b, 0, 127, 4);
    drawRsq(false);
    A->blit_full();
}

/* ------------------------------------------------------------------ keys */
static void clampHz(void)
{
    uint32_t *h = &g.c.hz[g.c.mode];
    if (*h < kLo[g.c.mode]) *h = kHi[g.c.mode];
    else if (*h > kHi[g.c.mode]) *h = kLo[g.c.mode];
}

static void stepTune(int8_t d)
{
    const uint32_t s = kStep[si()][g.c.step[si()]];
    uint32_t *h = &g.c.hz[g.c.mode];
    if (d > 0) *h = (*h / s + 1u) * s;                 /* snap to the step grid */
    else if (d < 0) *h = (*h % s) ? (*h / s) * s : *h - s;
    clampHz();
    tune();
}

static void nextBand(void)
{
    uint32_t *h = &g.c.hz[g.c.mode];
    if (g.c.mode == M_FM) { *h = *h < 87500000u ? 87500000u : 64000000u; tune(); return; }
    const uint32_t k = *h / 1000u;
    uint8_t i = 0;
    while (i < BANDS && kBand[i][0] <= k) i++;
    if (i == BANDS) i = 0;
    *h = kBand[i][0] * 1000u;
    tune();
}

static void onKey(uint8_t k)
{
    if (g.entry) {
        if (k <= APP_KEY_9 && g.inLen < sizeof(g.in)) g.in[g.inLen++] = (char)('0' + k);
        else if (k == APP_KEY_EXIT) { if (g.inLen) g.inLen--; else g.entry = false; }
        else if (k == APP_KEY_F || k == APP_KEY_MENU) {
            uint32_t v = 0;
            for (uint8_t i = 0; i < g.inLen; i++) v = v * 10u + (uint32_t)(g.in[i] - '0');
            v *= 1000u;
            if (v >= kLo[g.c.mode] && v <= kHi[g.c.mode]) { g.c.hz[g.c.mode] = v; tune(); }
            g.entry = false;
        }
        return;
    }
    if (g.fArm) {                     /* F + key; K10 BAND / V/M / A/B arrive as F+1 / F+3 / F+2 */
        g.fArm = false;
        if (k == APP_KEY_1) { nextBand(); return; }
        if (k == APP_KEY_3) { k = APP_KEY_MENU; }            /* mode */
        else if (k == APP_KEY_2) { /* bandwidth, below */ }
        else if (k == APP_KEY_F) { g.entry = true; g.inLen = 0; return; }
        else if (k <= APP_KEY_9) { g.entry = true; g.inLen = 1; g.in[0] = (char)('0' + k); return; }
    }
    switch (k) {
    case APP_KEY_UP:
    case APP_KEY_DOWN: stepTune(A->nav_dir(k)); break;
    case APP_KEY_MENU: g.c.mode = (uint8_t)((g.c.mode + 1u) % M_N); setMode(false); break;
    case APP_KEY_STAR: {
        uint8_t *s = &g.c.step[si()];
        *s = (uint8_t)(*s + 1u);
        if (*s >= 6 || kStep[si()][*s] == 0) *s = 0;
        break;
    }
    case APP_KEY_2:
        if (g.c.mode == M_AM) g.c.bw[0] = (uint8_t)((g.c.bw[0] + 1u) % 7u);
        else if (isSsb()) g.c.bw[1] = (uint8_t)((g.c.bw[1] + 1u) % 6u);
        tune();
        break;
    case APP_KEY_0: nextBand(); break;
    case APP_KEY_F: g.fArm = true; break;
    case APP_KEY_EXIT: g.running = false; break;
    default: break;
    }
}

static void defaults(void)
{
    g.c.mode = M_AM;
    g.c.hz[M_FM] = 98000000u; g.c.hz[M_AM] = 9650000u;
    g.c.hz[M_LSB] = 7100000u; g.c.hz[M_USB] = 14200000u;
    g.c.step[0] = 2; g.c.step[1] = 1; g.c.step[2] = 2;
    g.c.bw[0] = 0; g.c.bw[1] = 2;
}

static void load(void)
{
    saved_t v;
    A->cfg_load((uint8_t *)&v, sizeof(v));
    defaults();
    if (v.mode >= M_N) return;
    g.c.mode = v.mode;
    g.c.hz[M_FM] = v.fm10k * 10000u; g.c.hz[M_AM] = v.amk * 1000u;
    g.c.hz[M_LSB] = v.lsb; g.c.hz[M_USB] = v.usb;
    g.c.step[0] = v.st & 3u; g.c.step[1] = (v.st >> 2) & 7u; g.c.step[2] = (uint8_t)(v.st >> 5);
    g.c.bw[0] = v.bwv & 7u; g.c.bw[1] = (v.bwv >> 4) & 7u;
    for (uint8_t m = 0; m < M_N; m++)
        if (g.c.hz[m] < kLo[m] || g.c.hz[m] > kHi[m]) { defaults(); return; }
    if (g.c.step[1] > 4 || g.c.step[2] > 5 || g.c.bw[0] > 6 || g.c.bw[1] > 5) defaults();
}

static void save(void)
{
    saved_t v;
    v.fm10k = (uint16_t)(g.c.hz[M_FM] / 10000u); v.amk = (uint16_t)(g.c.hz[M_AM] / 1000u);
    v.lsb = g.c.hz[M_LSB]; v.usb = g.c.hz[M_USB];
    v.mode = g.c.mode;
    v.st = (uint8_t)(g.c.step[0] | (g.c.step[1] << 2) | (g.c.step[2] << 5));
    v.bwv = (uint8_t)(g.c.bw[0] | (g.c.bw[1] << 4));
    A->cfg_save((const uint8_t *)&v, sizeof(v));
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api)
{
    A = api;
    A->backlight_on();
    uint8_t b[sizeof(status_t)];
    if (A->api_size < APP_API_SIZE_K10 || !svc(b, 0) || !g.st.present) {
        A->display_clear();
        A->print_normal("No Si4732 / FW 1.3.6", 0, 127, 3);
        A->blit_full();
        A->delay_ms(1500);
        return;
    }
    load();
    if (g.st.active) { g.ok = true; adopt(); }      /* started by the phone */
    else setMode(true);

    g.running = true;
    uint8_t held = APP_KEY_INVALID, up = 0, t = 0;
    uint16_t down = 0;                              /* polls, about 6 ms each: the audio to the phone wants them */
    bool ignore = true, dirty = true;
    while (g.running) {
        const uint8_t key = A->get_key();
        const bool saver = key == APP_KEY_SAVER;
        if (ignore) {
            if (key == APP_KEY_INVALID) ignore = false;
        } else if (saver) {
            held = APP_KEY_INVALID;
        } else if (key == APP_KEY_INVALID || key == APP_KEY_WAKE || key == APP_KEY_PTT) {
            if (up < 3u) up++; else held = APP_KEY_INVALID;       /* a bouncing key is one press */
            if (key == APP_KEY_WAKE) dirty = true;
        } else if (key != held) {
            A->backlight_on();
            held = key; up = 0; down = 0;
            const bool tuneOnly = (key == APP_KEY_UP || key == APP_KEY_DOWN) && !g.entry && !g.fArm;
            onKey(key);
            if (tuneOnly) drawFreq(); else dirty = true;
        } else {
            up = 0;
            if ((key == APP_KEY_UP || key == APP_KEY_DOWN) && ++down >= 80u) {
                down = 70u;                                       /* repeat: frequency lines only */
                if (isSsb() || g.entry) { onKey(key); drawFreq(); }
                else {
                    search(key);
                    A->backlight_on();
                    ignore = dirty = true;                        /* until every key is up */
                    held = APP_KEY_INVALID;
                }
            }
        }
        if (dirty && !saver) { draw(); dirty = false; t = 0; }
        else if (++t >= 80u) {                    /* every 0.5 s: the signal, and what the phone did */
            t = 0;
            svc(b, 0);
            if (!g.st.active) break;
            if (adopt()) dirty = true;
            else if (!saver) drawRsq(true);
        }
        A->delay_ms(5); A->backlight_update();
    }

    command(2, false);
    while (A->get_key() != APP_KEY_INVALID) A->delay_ms(10);
    save();
}
