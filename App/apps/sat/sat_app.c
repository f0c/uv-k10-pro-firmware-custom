/* Sat - working a satellite pass (UV-K10 Pro). The pass comes from the phone app's
 * satellite page (../sat_pass.h): times, frequencies, 24 points of the track. From
 * 30 s before AOS to 30 s after LOS, as the phone records, the receiver is heard on the downlink, squelch open, here
 * and on the phone, and PTT talks on the uplink. The Doppler comes
 * from the distances and the radio's clock: nothing has to come over Bluetooth during the
 * pass (the stock module stops taking commands when they meet the audio). A phone app that
 * tunes all the same (K10 BLE Plus up to 1.3.0) is left to it. Without an uplink PTT is locked, as it is outside a pass.
 *
 * The screen is the K1 APRS firmware's: a sky plot, north up and east to the
 * right, the horizon, 30 and 60 degrees; the track, thinned out where it is past,
 * and the satellite; around it name, mode, time to AOS / LOS, signal, azimuth,
 * elevation, distance, local time and both frequencies as tuned.
 *
 *   PTT  talk      3  speaker      1  squelch      EXIT  quit */
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "../app_api.h"
#include "../sat_pass.h"
#include "sat_assets.h"

#define CX 64
#define CY 27
#define RY 27                          /* radii of the horizon: 27 rows, 39 columns */
#define EARLY 30                       /* s before AOS the downlink is heard, here and on the phone */
#define LATE  30                       /* s after LOS */
#define TX_MAX_MS 180000u
#define SEGS (SAT_PASS_POINTS - 1u)
#define STEPS 4u                       /* dots drawn from one point to the next */

typedef struct {                       /* sat_pass.h */
    uint32_t magic;
    uint8_t  flags, n; uint16_t r;     /* r: CTCSS */
    uint32_t aos, los, down, up;       /* 10 Hz */
    char     name[8];
    struct { int8_t e, n; uint16_t km; } p[SAT_PASS_POINTS];
} pass_t;
_Static_assert(sizeof(pass_t) == SAT_PASS_BYTES, "sat_pass.h");

static struct {
    uint8_t  prevKey, spk, sql, open, audio, act;
    bool     running, have, tuned;
    uint32_t utc, tune, down;          /* now; second last tuned for; 10 Hz */
    uint32_t denied;                   /* "TX LOCKED" until then */
    int32_t  zone;
    int32_t  e, n, km, v;              /* where it is now; m/s, going away */
    pass_t   p, q;
} g;
static const app_api_t *A;

void *memset(void *d, int c, size_t n) { uint8_t *p = d; while (n--) *p++ = (uint8_t)c; return d; }
void *memcpy(void *d, const void *s, size_t n) { uint8_t *p = d; const uint8_t *q = s; while (n--) *p++ = *q++; return d; }
__attribute__((noinline)) uint64_t __aeabi_idivmod(int32_t n, int32_t d) { return A->idivmod(n, d); }
uint64_t __aeabi_idiv(int32_t n, int32_t d) __attribute__((alias("__aeabi_idivmod")));

/* ---- geometry ---- */
static int32_t sin64(int32_t d) {
    static const uint8_t t[19] = { 0, 6, 11, 17, 22, 27, 32, 37, 41, 45, 49, 52, 55, 58, 60, 62, 63, 64, 64 };
    int32_t s = 1;
    while (d >= 360) d -= 360;
    if (d >= 180) { d -= 180; s = -1; }
    if (d > 90) d = 180 - d;
    const int32_t i = d / 5;
    return s * (t[i] + (t[i < 18 ? i + 1 : 18] - t[i]) * (d - i * 5) / 5);
}
static uint8_t col(int32_t az, int32_t z) { return (uint8_t)(CX + sin64(az) * z * (RY * 19) / (64 * 90 * 13)); }   /* z degrees from the zenith */
static uint8_t row(int32_t az, int32_t z) { return (uint8_t)(CY - sin64(az + 90) * z * RY / (64 * 90)); }
static void px(uint32_t x, uint32_t y) { if (x < 128u && y < 56u) A->fb[y >> 3][x] |= (uint8_t)(1u << (y & 7u)); }
static uint32_t isqrt(uint32_t n) {
    uint32_t r = 0, b = 1u << 30;
    while (b > n) b >>= 2;
    for (; b; b >>= 2) { if (n >= r + b) { n -= r + b; r = (r >> 1) + b; } else r >>= 1; }
    return r;
}
/* ---- the pass ---- */
static int32_t since(void) { return (int32_t)(g.utc - g.p.aos); }      /* s since AOS */
static int32_t len(void) { return (int32_t)(g.p.los - g.p.aos); }
static bool active(void) { return g.have && since() >= -EARLY && since() < len() + LATE; }
/* m/s at a point: the distances before and after it */
static int32_t speed(int32_t i) {
    if (i <= 0) return 2 * (g.p.p[1].km - g.p.p[0].km) * 1000 * (int32_t)SEGS / len() - speed(1);
    if (i >= (int32_t)SEGS) return 2 * (g.p.p[SEGS].km - g.p.p[SEGS - 1u].km) * 1000 * (int32_t)SEGS / len() - speed((int32_t)SEGS - 1);
    return (g.p.p[i + 1].km - g.p.p[i - 1].km) * 500 * (int32_t)SEGS / len();
}
static int32_t mix(int32_t a, int32_t b, int32_t f) { return a + (b - a) * f / 256; }
static int32_t doppler(uint32_t f, int32_t v) { return (int32_t)(f / 1000u) * v / 299792; }
static void place(void) {
    int32_t t = since();
    if (t < 0) t = 0;
    if (t >= len()) t = len() - 1;
    const int32_t x = t * (int32_t)SEGS * 256 / len(), i = x >> 8, f = x & 255;
    const int32_t a = speed(i), b = speed(i + 1), v = mix(a, b, f);
    g.e = mix(g.p.p[i].e, g.p.p[i + 1].e, f);
    g.n = mix(g.p.p[i].n, g.p.p[i + 1].n, f);
    /* along the segment with the speeds at its ends: f s of 256 of len / SEGS s */
    g.km = g.p.p[i].km + (a + v) / 2 * f / 256 * len() / (int32_t)SEGS / 1000;
    g.v = v;
}
/* once a second: another pass from the phone (or while it is written) */
static void look(void) {
    A->sys_storage_read(SAT_PASS_BASE, &g.q, sizeof g.q);
    const uint8_t *a = (const uint8_t *)&g.p, *b = (const uint8_t *)&g.q;
    uint32_t i = 0;
    while (i < sizeof g.q && a[i] == b[i]) i++;
    if (i < sizeof g.q) {
        if (g.have && g.q.magic == 0xFFFFFFFFu) g.running = false;     /* taken back on the phone */
        g.p = g.q;
        g.have = g.p.magic == SAT_PASS_MAGIC && g.p.n == SAT_PASS_POINTS && len() >= (int32_t)SEGS && len() < 5400;
        g.tuned = false;
    }
    if (g.have) place();
}

/* ---- radio ---- */
static bool uplink(void) { return A->tx_freq() != A->rx_freq(); }      /* as tuned: maybe another transponder, by the phone */
static void audio(void) {
    const bool on = g.spk && active() && (!g.sql || g.open);
    if (on != g.audio) { g.audio = on; A->audio_path(on); }
}
static void tune(void) {
    const uint8_t act = active();                    /* heard, here and by the phone, only then */
    if (act != g.act) { g.act = act; g.tuned = false; }
    if (g.tuned && g.tune == g.utc) return;
    g.tune = g.utc;
    const uint32_t d = g.p.down + (act ? (uint32_t)-doppler(g.p.down, g.v) : 0u), u = g.p.up ? g.p.up + (act ? (uint32_t)doppler(g.p.up, g.v) : 0u) : d;
    if (!g.tuned || d != g.down) {
        const app_k10_tune_t k = { d * 10u, u * 10u, g.p.r, 0u, act };
        g.tuned = A->k10_tune(&k);
        g.down = d;
    }
    if ((A->bk_read(0x47) >> 8 & 15u) != APP_AF_FM)  /* the phone's tuning may have set the receiver up anew */
        A->set_af(APP_AF_FM);
    g.audio = 2;                                     /* neither: set it whatever it was */
    audio();
}
static void clock(void) {
    uint32_t t[2];
    A->k10_aprs(APP_K10_TIME, t, 8);
    g.utc = t[0];
    g.zone = (int32_t)t[1];
}

/* ---- screen ---- */
static char *put(char *o, const char *s) { while (*s) *o++ = *s++; *o = 0; return o; }
static char *num(char *o, uint32_t v) { o = A->append_u32(o, v); *o = 0; return o; }
static char *two(char *o, uint32_t v) { *o++ = (char)('0' + v / 10u); *o++ = (char)('0' + v % 10u); *o = 0; return o; }
static void tiny(const char *s, bool right, uint8_t y) {
    unsigned n = 0;
    while (s[n]) n++;
    A->print_tiny(s, right ? (uint8_t)(128u - 4u * n) : 1u, y, false, true);
}
static char *mhz(char *o, uint32_t f) {              /* 10 Hz -> 437.8000 */
    f /= 10u;
    o = num(o, f / 10000u); *o++ = '.';
    f %= 10000u;
    o = two(o, f / 100u);
    return two(o, f % 100u);
}
static void draw(bool tx) {
    char s[32], *o;
    A->display_clear();
    A->status_clear();
    A->print_inverse("SAT", 2, 0, true, true, 14);
    if (tx) A->print_inverse("TX", 40, 0, true, true, 48);
    else if (g.utc < g.denied) A->print_inverse("TX LOCKED", 40, 0, true, true, 76);
    else if (!g.spk) A->print_tiny("MUTE", 40, 1, true, true);
    else if (g.sql) A->print_tiny("SQL", 40, 1, true, true);
    A->draw_battery();
    if (!g.have) {
        for (uint8_t k = 0; k < 2u; k++) {
            A->asset_read(!g.utc ? (k ? T_NONE1 : T_CLOCK) : (k ? T_NONE2 : T_NONE1), s, sizeof s);
            if (!g.utc && k) break;
            A->print_tiny(s, 8, (uint8_t)(20u + k * 10u), false, true);
        }
        goto out;
    }
    for (int32_t d = 0; d < 360; d++) px(col(d, 90), row(d, 90));
    for (int32_t d = 0; d < 360; d += 5) px(col(d, 60), row(d, 60));
    for (int32_t d = 0; d < 360; d += 10) px(col(d, 30), row(d, 30));
    px(CX, CY);
    A->print_tiny("N", 63, 2, false, true); A->print_tiny("S", 63, 48, false, true);
    A->print_tiny("W", 29, 25, false, true); A->print_tiny("E", 97, 25, false, true);
    const int32_t t = since(), n = len();
    const int32_t now = t <= 0 ? 0 : t * (int32_t)(SEGS * STEPS) / n;
    for (int32_t k = 0; k <= (int32_t)(SEGS * STEPS); k++) {
        const int32_t i = k < (int32_t)(SEGS * STEPS) ? k / (int32_t)STEPS : (int32_t)SEGS - 1, f = (k - i * (int32_t)STEPS) * (256 / (int32_t)STEPS);
        if (k >= now || !(k & 2))
            px((uint32_t)(CX + mix(g.p.p[i].e, g.p.p[i + 1].e, f) * 39 / 120), (uint32_t)(CY - mix(g.p.p[i].n, g.p.p[i + 1].n, f) * RY / 120));
    }
    int32_t az = 0, best = -1;                       /* the direction with the most of it */
    for (int32_t d = 0; d < 360; d++) {
        const int32_t m = g.e * sin64(d) + g.n * sin64(d + 90), w = g.e * sin64(d + 90) - g.n * sin64(d);
        if (m > 0 && (best < 0 || (w < 0 ? -w : w) < best)) { best = w < 0 ? -w : w; az = d; }
    }
    int32_t el = 90 - (int32_t)isqrt((uint32_t)(g.e * g.e + g.n * g.n)) * 3 / 4;
    if (el < 0) el = 0;
    const uint8_t x = (uint8_t)(CX + g.e * 39 / 120), y = (uint8_t)(CY - g.n * RY / 120);
    for (int32_t k = 1; k < 24; k++)                 /* 5 x 5 without its corners */
        if (k != 4 && k != 20) px((uint32_t)(x + k % 5 - 2), (uint32_t)(y + k / 5 - 2));

    memcpy(s, g.p.name, 8); s[8] = 0;
    tiny(s, false, 0);
    const bool up = uplink();
    tiny(up ? "FM" : "FM RX", false, 6);
    const int32_t left = t < 0 ? -t : n - t;
    if (left > 0) {
        o = put(s, t < 0 ? "AOS " : "LOS ");
        if (left >= 3600) { o = num(o, (uint32_t)left / 3600u); *o++ = 'H'; o = two(o, (uint32_t)left / 60u % 60u); }
        else { o = num(o, (uint32_t)left / 60u); *o++ = ':'; o = two(o, (uint32_t)left % 60u); }
        tiny(s, true, 0);
    } else tiny("LOS", true, 0);
    o = A->append_i32(s, A->rssi_dbm()); put(o, "DBM");
    tiny(s, true, 6);
    num(put(s, "AZ "), (uint32_t)az); tiny(s, false, 38);
    num(put(s, "EL "), (uint32_t)el); tiny(s, false, 44);
    const uint32_t lt = (g.utc + (uint32_t)g.zone) % 86400u;
    o = two(s, lt / 3600u); *o++ = ':'; two(o, lt / 60u % 60u);
    tiny(s, true, 38);
    put(num(s, (uint32_t)g.km), "KM"); tiny(s, true, 44);
    s[0] = 'R'; mhz(s + 1, A->rx_freq()); tiny(s, false, 50);
    s[0] = 'T'; if (up) mhz(s + 1, A->tx_freq()); else put(s + 1, "--");
    tiny(s, true, 50);
out:
    A->blit_status();
    A->blit_full();
}

/* ---- transmitter ---- */
static void talk(void) {
    if (!active() || !g.tuned || !uplink() || A->tx_state()) { g.denied = g.utc + 3u; return; }
    A->audio_path(false);
    A->tx_set_params();                              /* carrier, microphone, CTCSS */
    const uint32_t start = A->ticks_ms(), f0 = A->tx_freq(), base = f0 - (uint32_t)doppler(f0, g.v);
    uint32_t drawn = 0;
    uint8_t up = 0;
    while (up < 3u && A->ticks_ms() - start < TX_MAX_MS) {
        A->delay_ms(10);
        up = A->get_key() == APP_KEY_PTT ? 0u : (uint8_t)(up + 1u);
        clock();
        if (g.utc == drawn) continue;
        drawn = g.utc;                               /* the uplink's Doppler, once a second */
        place();
        const uint32_t f = base + (uint32_t)doppler(base, g.v);
        A->bk_write(0x38, (uint16_t)f);
        A->bk_write(0x39, (uint16_t)(f >> 16));
        const uint16_t r = A->bk_read(0x30);         /* a new VCO calibration takes it */
        A->bk_write(0x30, r & 0x7FFFu);
        A->bk_write(0x30, r);
        draw(true);
    }
    A->tx_end();                                     /* back to the VFO's receiver */
    g.tuned = false;
}

static void keys(void) {
    const uint8_t k = A->get_key();
    if (k == g.prevKey) return;
    g.prevKey = k;
    if (k == APP_KEY_INVALID) return;
    A->backlight_on();
    if (k == APP_KEY_EXIT) g.running = false;
    else if (k == APP_KEY_PTT) talk();
    else if (k == APP_KEY_3) g.spk ^= 1u;
    else if (k == APP_KEY_1) g.sql ^= 1u;
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api) {
    A = api;
    uint32_t shown = 0, seen = 0;
    g.spk = 1;
    g.prevKey = APP_KEY_INVALID;
    g.running = true;
    const app_k10_tune_t hello = { 0 };
    api->k10_tune(&hello);                           /* the phone may work with the radio */
    api->backlight_on();
    while (g.running) {
        clock();
        if (g.utc != seen) { seen = g.utc; look(); }
        if (g.have && g.utc) tune();
        const bool open = (api->bk_read(0x0C) & 2u) != 0;
        g.open = open;
        audio();
        if (g.utc != shown || g.prevKey != APP_KEY_INVALID || !shown) {
            shown = g.utc ? g.utc : 1u;
            api->battery_sample();
            draw(false);
        }
        keys();
        api->delay_ms(5);                            /* get_key sends the audio to the phone, a frame every 40 ms */
        api->backlight_update();
    }
    api->audio_path(false);
    api->set_af(APP_AF_MUTE);
}
