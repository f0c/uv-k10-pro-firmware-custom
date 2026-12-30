/*
 * SW Radio - overlay app for the UV-K10 Pro's Si4732 (AM / shortwave / SSB) and,
 * for FM, its BK1080: no antenna goes to the Si4732's FM input (measured, 2026-12-30), and
 * the stock firmware does the same. From firmware 2.0 on this app works the chip, not the firmware. At every pass
 * it tells the firmware how things are (APP_K10_SI, App/app/k10_proto.c) and gets what the
 * phone app's shortwave page wants (command 0x07D6), so both work together: a station
 * tuned on one shows on the other, and the audio goes to the phone. The firmware
 * opens this app when the phone starts the receiver.
 *
 * Keys: LEFT/RIGHT (UP/DOWN) tune one step, held: search (FM and AM) or repeat (SSB) · MENU or V/M: mode FM/AM/LSB/USB ·
 *   * step · 2 or A/B: bandwidth · 0 or BAND: next broadcast band ·
 *   F, then the digits = frequency in kHz, F/MENU to set
 *   it, EXIT to cancel · EXIT quits.
 * Search: AM goes through the broadcast bands (kBand), on the 9 kHz grid below
 *   1800 kHz (10 kHz with the 10 kHz step) and 5 kHz above, FM every 100 kHz;
 *   it stops on the best frequency of the next station, any key stops it.
 */

#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "../app_api.h"
#include "siradio_assets.h"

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

/* A paged app: these functions share one window of the overlay, one leaf of
 * them there at a time (use()); everything else, the constants included, stays. */
#define LEAF(n) __attribute__((noinline, section(".leaf" #n)))
enum { LEAF_UI, LEAF_SEEK, LEAF_SETUP, LEAF_CHIP };

typedef struct __attribute__((packed)) {   /* K10_SiStatus_t */
    uint8_t  status, active, mode, bw;
    uint32_t hz;
    int16_t  bfo;
    uint8_t  agc, vol, rssi, snr, present, muted;
} status_t;
_Static_assert(sizeof(status_t) == 16, "K10_SiStatus_t");

struct globals {
    uint8_t  inLen;
    bool     running, entry, ok;
    uint8_t  fArm;                   /* F was pressed: polls since, 1 = this one */
    char     in[6];
    cfg_t    c;
    status_t st;                     /* bw, agc, vol as set, whether it is on or not */
    uint8_t  grp;                    /* the chip is up for: 0 FM, 1 AM, 2 SSB, 0xFF off */
    bool     tuned, tell;            /* the last tune was taken; tuned here: the firmware is told */
    uint8_t  req[sizeof(status_t)];  /* what the phone wants, [0] = 0: nothing */
    uint8_t  out[64];                /* the answer to a scan */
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
/* steps in Hz: FM 100k/1M (the BK1080 knows no finer); AM 1k/5k/9k/10k/100k; SSB 10/50/100/500/1k/5k */
static const uint32_t kStep[3][6] = {
    { 100000u, 1000000u, 0, 0, 0, 0 },
    { 1000u, 5000u, 9000u, 10000u, 100000u, 0 },
    { 10u, 50u, 100u, 500u, 1000u, 5000u },
};
/* AM_CHANNEL_FILTER codes 0..6 = 6/4/3/2/1/1.8/2.5 kHz; SSB AUDIOBW 0..5 = 1.2/2.2/3/4/0.5/1 kHz */
static const char kBwAm[7][4]  = { "6k", "4k", "3k", "2k", "1k", "1.8", "2.5" };
static const char kBwSsb[6][4] = { "1.2", "2.2", "3k", "4k", ".5k", "1k" };
/* broadcast bands, kHz */
#define BANDS 14u
static const uint16_t kBand[BANDS][2] = {
    { 531, 1602 },    { 3200, 3400 },   { 3900, 4000 },   { 4750, 5060 },   { 5900, 6200 },
    { 7200, 7450 },   { 9400, 9900 },   { 11600, 12100 }, { 13570, 13870 }, { 15100, 15830 },
    { 17480, 17900 }, { 18900, 19020 }, { 21450, 21850 }, { 25670, 26100 },
};

static bool use(uint8_t leaf)
{
    if (A->leaf_load(leaf)) return true;
    g.running = false;
    return false;
}

__attribute__((noinline))
static void clearLine(uint8_t l) { for (uint8_t x = 0; x < 128; x++) A->fb[l][x] = 0; }

/* ---------------------------------------------------------------- Si4732 */
static bool io(const uint8_t *c, uint8_t n, uint8_t *r, uint8_t rn) { return A->si_io(c, n, r, rn, 100); }
__attribute__((noinline)) static void prop(uint16_t p, uint16_t v)
{
    const uint8_t c[6] = { 0x12, 0, (uint8_t)(p >> 8), (uint8_t)p, (uint8_t)(v >> 8), (uint8_t)v };
    io(c, 6, 0, 0);
}
/* ---- FM: the BK1080, in units of 100 kHz and bands of its own */
static uint16_t fmF(uint32_t hz) { return (uint16_t)(hz / 100000u); }
static uint8_t fmB(uint32_t hz) { return hz >= 87500000u ? 0 : hz >= 76000000u ? 1 : 3; }
static void fmTo(uint32_t hz) { A->fm_set_freq(fmF(hz), fmB(hz)); A->delay_ms(50); }
static void mute(bool on) { if (g.grp) prop(0x4001, on ? 3 : 0); else A->fm_mute(on); }
/* RSSI and SNR into g.st */
static void rsq(void)
{
    static const uint8_t c[2] = { 0x43, 1 };
    uint8_t r[6];
    if (!g.st.active) return;
    if (!g.grp) { if (A->k10_aprs(APP_K10_FM, r, 0xFFFF) != 1) return; g.st.rssi = r[0]; g.st.snr = r[1]; }
    else if (io(c, 2, r, 6)) { g.st.rssi = r[4]; g.st.snr = r[5]; }
}
/* the firmware hears how things are, and says what the phone wants (into g.req) */
static void talk(uint8_t flags)
{
    uint8_t b[sizeof(status_t)];
    for (uint8_t i = 0; i < sizeof(b); i++) b[i] = ((const uint8_t *)&g.st)[i];
    if (g.tell) flags |= APP_K10_SI_TUNED;
    g.tell = false;
    if (A->k10_aprs(APP_K10_SI, b, flags) == 1)
        for (uint8_t i = 0; i < sizeof(b); i++) g.req[i] = b[i];
}
static bool isSsb(void) { return g.c.mode >= M_LSB; }
static uint8_t si(void) { return isSsb() ? 2 : g.c.mode; }   /* step index */

/* what is on the screen from what is tuned */
static void adopt(void)
{
    cfg_t *const c = &g.c;
    const uint8_t m = g.st.mode;
    const uint32_t hz = g.st.hz + (m >= M_LSB ? (uint32_t)(int32_t)g.st.bfo : 0u);
    uint8_t none = 0, *const w = m == M_AM ? &c->bw[0] : m >= M_LSB ? &c->bw[1] : &none;
    if (m >= M_N || (c->mode == m && c->hz[m] == hz && (w == &none || *w == g.st.bw))) return;
    c->mode = m; c->hz[m] = hz; *w = g.st.bw;
}
/* ---- the chip. b = a request of the phone (command 0x07D6): 1, mode, Hz (4), BFO (2), bandwidth,
 * attenuation + 1 (0: AGC), volume, 1: not on the speaker; the last four 0xFF: as it is */
LEAF(3) static bool powerUp(uint8_t grp)
{
    const uint8_t pu[3] = { 0x01, grp == 2u ? 0x31 : 0x11, 0x05 };
    static const uint8_t off[1] = { 0x11 }, ctl[2] = { 0x80, 0x04 }, set[2] = { 0x81, 0x04 };   /* GPO2: the antenna path */
    if (!g.grp) A->fm_exit(); else if (g.grp != 0xFFu) io(off, 1, 0, 0);
    g.grp = 0xFF;
    if (grp == 2u) {                                            /* its patch: about 1 s */
        for (uint8_t l = 3; l < 7; l++) clearLine(l);
        A->print_normal("Loading SSB patch...", 0, 127, 4);
        A->blit_full();
    }
    if (!A->si_io(pu, 3, 0, 0, 800) || (grp == 2u && !A->si_patch())) {
        io(off, 1, 0, 0);
        return false;
    }
    g.grp = grp;
    io(ctl, 2, 0, 0); io(set, 2, 0, 0);
    prop(0x3302, 0); prop(0x3103, 0x7800);                      /* no soft mute; AVC gain */
    prop(0x0201, A->si_refclk());
    return true;
}
LEAF(3) static bool chipTune(bool bfoOnly)
{
    const status_t *const s = &g.st;
    uint8_t c[6] = { 0x40, 0x01, 0, 0, 0, 0 }, n = 5;
    uint32_t v = s->hz / 1000u;
    if (s->mode >= M_LSB) {                                /* 1 kHz steps, the rest is the BFO */
        v = (s->hz + 500u) / 1000u;
        c[1] = s->mode == M_USB ? 0x80 : 0x40;
        c[5] = v >= 1800u;
        n = 6;
        /* the phone's offset in Hz for this part of the range, 3 MHz each: assets T_CAL, "SICL", 10 x int16 */
        int16_t cal;
        A->asset_read((uint16_t)(T_CAL + 4u + (s->hz - 1u) / 3000000u * 2u), &cal, 2);
        if (cal > 2000 || cal < -2000) cal = 0;
        int32_t f = (int32_t)(s->hz - v * 1000u) + s->bfo + cal;
        if (f > 16000) f = 16000; else if (f < -16000) f = -16000;
        prop(0x0100, (uint16_t)f);
        if (bfoOnly) return true;
    }
    c[2] = (uint8_t)(v >> 8); c[3] = (uint8_t)v;
    return io(c, n, 0, 0);
}
LEAF(3) static void chip(const uint8_t *b)
{
    status_t *const s = &g.st;
    const status_t p = *s;
    const uint8_t m = b[1], grp = m >= M_LSB ? 2 : m;
    uint32_t hz = b[2] | (uint32_t)b[3] << 8 | (uint32_t)b[4] << 16 | (uint32_t)b[5] << 24;
    if (m == M_FM) hz = (hz + 50000u) / 100000u * 100000u;
    if (m >= M_N || hz < kLo[m] || hz > kHi[m]) { s->status = 2; return; }
    s->mode = m; s->hz = hz; s->bfo = (int16_t)(b[6] | b[7] << 8); s->status = 0;
    s->bw = 0;
    if (m != M_FM) {
        uint8_t *const w = &g.c.bw[grp - 1u];
        if (b[8] < (m == M_AM ? 7u : 6u)) *w = b[8];
        s->bw = *w;
    }
    if (b[9] != 0xFFu) s->agc = b[9] > 37u ? 37u : b[9];
    if (b[10] != 0xFFu) s->vol = b[10] > 63u ? 63u : b[10];
    if (b[11] != 0xFFu) s->muted = b[11] & 1u;
    const bool up = g.grp != grp, other = up || p.mode != m;
    if (m == M_FM) {
        if (up) {
            static const uint8_t sleep[1] = { 0x11 };
            if (g.grp != 0xFFu) io(sleep, 1, 0, 0);
            g.grp = 0;
            A->fm_enter(fmF(hz), fmB(hz));                      /* the front end to VHF too */
        }
        uint8_t r[2];
        if (up || p.vol != s->vol) A->k10_aprs(APP_K10_FM, r, s->vol);
        if (up || !g.tuned || p.hz != hz) fmTo(hz);
        g.tuned = true; s->active = 1;
        return;
    }
    if (up && !powerUp(grp)) { s->status = 4; s->active = 0; return; }
    if (up || p.vol != s->vol) prop(0x4000, s->vol);
    if (other || p.bw != s->bw)
        prop(m == M_AM ? 0x3102 : 0x0101, (uint16_t)((m == M_AM ? 0x0100 : 0x9010) | s->bw));
    if (other || p.agc != s->agc) {
        const uint8_t c[3] = { 0x48, s->agc != 0u, s->agc ? (uint8_t)(s->agc - 1u) : 0u };
        io(c, 3, 0, 0);
    }
    if (up) {
        /* The crystal needs 500 ms after the power-up. A tune before that leaves the
         * receiver deaf until it goes to another frequency: so there first, and wait. */
        s->hz = hz + 10000u;
        chipTune(false);
        A->delay_ms(500);
        s->hz = hz;
    }
    /* SSB inside the same kHz: only the BFO moves, without the pop of a retune */
    if (other || !g.tuned || (m < M_LSB ? p.hz != hz : (p.hz + 500u) / 1000u != (hz + 500u) / 1000u)) g.tuned = chipTune(false);
    else if (m >= M_LSB && (p.hz != hz || p.bfo != s->bfo)) chipTune(true);
    s->active = 1;
    if (!g.tuned) s->status = 4;
}
static void off(void)
{
    static const uint8_t c[1] = { 0x11 };
    if (!g.grp) A->fm_exit(); else if (g.grp != 0xFFu) io(c, 1, 0, 0);
    g.grp = 0xFF;
    g.st.active = g.st.status = g.st.rssi = g.st.snr = 0;
}
/* to what the screen shows. The leaf LEAF_CHIP stays: use() the one that is wanted next */
static void tune(void)
{
    uint8_t b[APP_K10_SI_REQ];
    const uint32_t hz = g.c.hz[g.c.mode];
    b[0] = 1; b[1] = g.c.mode;
    b[2] = (uint8_t)hz; b[3] = (uint8_t)(hz >> 8); b[4] = (uint8_t)(hz >> 16); b[5] = (uint8_t)(hz >> 24);
    b[6] = b[7] = 0;
    b[8] = b[9] = b[10] = b[11] = 0xFF;
    if (use(LEAF_CHIP)) chip(b);
    if (!g.c.mode) g.c.hz[M_FM] = g.st.hz;          /* rounded */
    g.ok = g.st.active && !g.st.status;
    g.tell = true;
}
static void retune(void) { tune(); mute(false); }      /* after the hard mute */
/* The phone wants the signal of up to 30 frequencies (req 3: mode, Hz, step in kHz, points),
 * the speaker silent meanwhile. */
static void hardTune(uint32_t hz);
LEAF(1) static void scan(void)
{
    uint8_t *const o = g.out;
    const uint8_t *const b = g.req;
    uint32_t hz = b[2] | (uint32_t)b[3] << 8 | (uint32_t)b[4] << 16 | (uint32_t)b[5] << 24;
    const uint32_t step = (uint32_t)(b[6] | b[7] << 8) * 1000u;
    const uint8_t n = b[8] > 30u ? 30u : b[8];
    uint8_t i = 0;
    mute(true);
    g.tuned = false;
    for (; i < n && hz >= kLo[g.st.mode] && hz <= kHi[g.st.mode] && A->get_key() == APP_KEY_INVALID; i++, hz += step) {
        hardTune(hz);
        rsq();
        o[4u + 2u * i] = g.st.rssi; o[5u + 2u * i] = g.st.snr;
        A->backlight_update();
    }
    o[0] = 0; o[1] = 3; o[2] = i; o[3] = 0;
    A->k10_aprs(APP_K10_SI, o, (uint16_t)(APP_K10_SI_SCAN | (4u + 2u * i) << 8));
}
/* what the phone wants, and the answer */
static void serve(void)
{
    if (g.req[0] == 3u) {
        g.req[0] = 0;
        if (use(LEAF_SEEK)) scan();
        retune();
        return;
    }
    if (g.req[0] == 2u) off();
    else if (use(LEAF_CHIP)) chip(g.req);
    g.req[0] = 0;
    g.ok = g.st.active;
    rsq();
    adopt();
    talk(APP_K10_SI_ANSWER);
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
 * On FM the BK1080 itself says where it is on a station (fm_valid).
 * The new station goes to g.c.hz; the caller tunes to it, unless the phone wants something. */
LEAF(1) static void hardTune(uint32_t hz)
{
    const uint16_t v = (uint16_t)(hz / 1000u);
    const uint8_t c[5] = { 0x40, 0, (uint8_t)(v >> 8), (uint8_t)v, 0 };
    static const uint8_t q[1] = { 0x14 };              /* GET_INT_STATUS, until the tune is complete */
    uint8_t r[1];
    if (!g.grp) { fmTo(hz); return; }
    A->si_io(c, 5, 0, 0, 100);
    for (uint8_t i = 0; i < 40u; i++) {
        A->delay_ms(5);
        if (A->si_io(q, 1, r, 1, 20) && (r[0] & 1u)) break;
    }
}
LEAF(1) static uint32_t nextHz(uint32_t hz, int8_t d, bool low)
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
LEAF(1) static void search(uint8_t held)
{
    const bool fm = g.c.mode == M_FM;
    const int8_t d = A->nav_dir(held);
    uint8_t low = 0xFF, best = 0;
    uint32_t *const h = &g.c.hz[g.c.mode];
    const uint32_t start = *h;
    uint32_t top = start;
    A->print_tiny("SEARCH", 38, 1, true, true);
    A->blit_status();
    mute(true);
    g.tuned = false;                                   /* wherever it ends, it tunes anew */
    for (uint16_t left = fm ? 441u : 1100u; ; left--) {
        const uint8_t key = A->get_key();
        if (key == APP_KEY_INVALID) held = key;
        else if (key != held && key != APP_KEY_SAVER && key != APP_KEY_WAKE) { top = *h; break; }
        rsq();
        talk(APP_K10_SI_QUIET);                        /* nothing for the phone meanwhile */
        if (g.req[0]) return;
        const uint8_t v = (uint8_t)(g.st.rssi + g.st.snr);
        const bool ok = g.st.rssi >= 25u && g.st.snr >= 5u;
        if (v < low) low = v;
        if (fm) { if (A->fm_valid(fmF(*h), A->fm_lo(fmB(*h))) == 0 && *h != start) { top = *h; break; } }
        else if (*h != start && ok && v >= low + 6u && v > best) { best = v; top = *h; }
        else if (best && (!ok || v + 3u <= best)) break;
        if (!left) break;
        *h = nextHz(*h, d, start < 87500000u);
        hardTune(*h);
        if (key != APP_KEY_SAVER) drawFreq();
        A->backlight_update();
    }
    *h = top;
}

/* ------------------------------------------------------------------- UI */
static char *put(char *o, const char *s) { while (*s) *o++ = *s++; return o; }
__attribute__((noinline)) static char *putu(char *o, uint32_t v) { return A->append_u32(o, v); }

LEAF(0) static void stepText(char *o, uint32_t s)
{
    if (s >= 1000u) { o = putu(o, s / 1000u); *o++ = 'k'; }
    else o = putu(o, s);
    *o = 0;
}

/* lines 5-6: IARU S-meter / dBuV / SNR text and bar, pushed alone (pages 6, 7) every 0.5 s;
 * a whole-screen blit is heard as a flutter while the speaker is on.
 * Si4732 RSSI is in dBuV (50 ohm: dBm = dBuV - 107).
 * IARU Region 1: HF (AM/LSB/USB, <= 30 MHz) S9 = -73 dBm, FM (VHF) S9 = -93 dBm; 6 dB/S-unit. */
LEAF(0) static void drawRsq(bool blit)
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

LEAF(0) static void drawStatus(void)
{
    A->status_clear();
    A->draw_battery();
    A->print_tiny(g.c.mode ? "SI4732" : "BK1080", 2, 1, true, true);
    if (g.fArm) A->print_tiny("F", 30, 1, true, true);
    if (g.st.muted) A->print_tiny("MUTE", 38, 1, true, true);     /* by the phone */
    A->blit_status();
}

LEAF(0) static void draw(void)
{
    char b[24], *o;
    A->display_clear();
    drawStatus();
    if (!g.ok) {
        A->print_normal("No Si4732", 0, 127, 3);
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

LEAF(2) static void toNextBand(void)                    /* the caller tunes: that takes another leaf */
{
    uint32_t *h = &g.c.hz[g.c.mode];
    if (g.c.mode == M_FM) { *h = *h < 87500000u ? 87500000u : 64000000u; return; }
    const uint32_t k = *h / 1000u;
    uint8_t i = 0;
    while (i < BANDS && kBand[i][0] <= k) i++;
    if (i == BANDS) i = 0;
    *h = kBand[i][0] * 1000u;
}
static void nextBand(void) { if (use(LEAF_SETUP)) toNextBand(); tune(); }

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
    if (g.fArm) {
        /* K10 BAND / V/M / A/B arrive as F+1 / F+3 / F+2, the digit one or two polls after F
         * (app_get_key): no finger is that quick */
        const bool one = g.fArm <= 3u;
        g.fArm = 0;
        if (!one && k <= APP_KEY_9) { g.entry = true; g.inLen = 1; g.in[0] = (char)('0' + k); return; }
        if (k == APP_KEY_1) { nextBand(); return; }
        if (k == APP_KEY_3) { k = APP_KEY_MENU; }            /* mode */
        else if (k == APP_KEY_2) { /* bandwidth, below */ }
        else if (k == APP_KEY_F) { g.entry = true; g.inLen = 0; return; }
    }
    switch (k) {
    case APP_KEY_UP:
    case APP_KEY_DOWN: stepTune(A->nav_dir(k)); break;
    case APP_KEY_MENU:
        g.c.mode = (uint8_t)((g.c.mode + 1u) % M_N);
        tune();
        break;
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
    case APP_KEY_F: g.fArm = 1; break;
    case APP_KEY_EXIT: g.running = false; break;
    default: break;
    }
}

LEAF(2) static void defaults(void)
{
    g.c.mode = M_AM;
    g.c.hz[M_FM] = 98000000u; g.c.hz[M_AM] = 9650000u;
    g.c.hz[M_LSB] = 7100000u; g.c.hz[M_USB] = 14200000u;
    g.c.step[0] = 0; g.c.step[1] = 1; g.c.step[2] = 2;
    g.c.bw[0] = 0; g.c.bw[1] = 2;
}

LEAF(2) static void load(void)
{
    saved_t v;
    A->cfg_load((uint8_t *)&v, sizeof(v));
    defaults();
    if (v.mode >= M_N) return;
    g.c.mode = v.mode;
    g.c.hz[M_FM] = v.fm10k * 10000u; g.c.hz[M_AM] = v.amk * 1000u;
    g.c.hz[M_LSB] = v.lsb; g.c.hz[M_USB] = v.usb;
    g.c.step[0] = v.st & 1u; g.c.step[1] = (v.st >> 2) & 7u; g.c.step[2] = (uint8_t)(v.st >> 5);
    g.c.bw[0] = v.bwv & 7u; g.c.bw[1] = (v.bwv >> 4) & 7u;
    for (uint8_t m = 0; m < M_N; m++)
        if (g.c.hz[m] < kLo[m] || g.c.hz[m] > kHi[m]) { defaults(); return; }
    if (g.c.step[1] > 4 || g.c.step[2] > 5 || g.c.bw[0] > 6 || g.c.bw[1] > 5) defaults();
}

LEAF(2) static void save(void)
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
    g.grp = 0xFF; g.st.vol = 63;
    if (A->api_size < APP_API_SIZE_K10_TUNE || A->api_level < APP_API_LEAVES || !(g.st.present = A->si_detect())) {
        A->display_clear();
        A->print_normal("No Si4732", 0, 127, 3);
        A->blit_full();
        A->delay_ms(1500);
        return;
    }
    if (!use(LEAF_SETUP)) return;
    load();
    talk(0);
    if (g.req[0]) serve();                          /* started by the phone */
    else tune();

    g.running = use(LEAF_UI);
    uint8_t held = APP_KEY_INVALID, up = 0, t = 0, dead = 0;
    uint16_t down = 0;                              /* polls, about 6 ms each: the audio to the phone wants them */
    bool ignore = true, dirty = true;
    while (g.running) {
        const uint8_t key = A->get_key();
        if (g.fArm && g.fArm < 255u) g.fArm++;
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
            if (!use(LEAF_UI)) break;
            if (tuneOnly) drawFreq(); else dirty = true;
        } else {
            up = 0;
            if ((key == APP_KEY_UP || key == APP_KEY_DOWN) && ++down >= 80u) {
                down = 70u;                                       /* repeat: frequency lines only */
                if (isSsb() || g.entry) { onKey(key); if (!use(LEAF_UI)) break; drawFreq(); }
                else if (use(LEAF_SEEK)) {
                    search(key);
                    if (!g.req[0]) retune(); else mute(false);
                    A->backlight_on();
                    if (!use(LEAF_UI)) break;
                    ignore = dirty = true;                        /* until every key is up */
                    held = APP_KEY_INVALID;
                }
            }
        }
        talk(0);
        if (g.req[0]) { serve(); dirty = true; if (!g.st.active || !use(LEAF_UI)) break; }
        if (dirty && !saver) { draw(); dirty = false; t = 0; }
        else if (++t >= 80u) {                    /* every 0.5 s: the signal */
            t = 0;
            if (!g.st.active && ++dead >= 6u) break;     /* it did not start: 3 s for another mode */
            rsq();
            if (!saver) drawRsq(true);
        }
        A->delay_ms(5); A->backlight_update();
    }

    off();
    talk(0);
    /* until the keys are up. With the screen saver on that is APP_KEY_SAVER: waiting for the other one
     * the app never ended when the phone stopped it, and the radio was deaf to the phone */
    for (uint8_t k; (k = A->get_key()) != APP_KEY_INVALID && k != APP_KEY_SAVER;) A->delay_ms(10);
    if (use(LEAF_SETUP)) save();
}
