/*
 * NAV - the way gone and the way to a waypoint, UV-K10 Pro only, no phone needed. The firmware
 * records the track in the background (App/app/k10_track.c) and keeps the waypoints; this app
 * shows both and reads them out of the flash itself. The phone app takes them over later.
 *
 * Left / right change the page:
 *   1  map: north up, here in the middle, the track, the waypoints. 2 / 8 (or A/B) the scale
 *   2  the way to a waypoint: name, distance, bearing, an arrow that turns with the course,
 *      speed and the time it takes. 2 / 8 (or A/B) choose the waypoint, 0 held for 1 s deletes it
 * MENU marks this place, * starts or stops recording, EXIT leaves; recording goes on. The status bar
 * has REC while it records, *REC in small type when it does not.
 */
#include <stdint.h>
#include <stdbool.h>
#include "../app_api.h"
#include "nav_assets.h"

#define POINTS (APP_K10_TRACK_SECTORS * 256u)
#define SCALES 10u
#define NONE   0xFFu

static struct {
    const app_api_t *api;
    uint8_t  page, scale, wp, prevKey, sin[19];
    bool     dirty, placed, full;       /* placed: there is a position, GNSS or not */
    int16_t  cosine;                    /* x 127, of this latitude */
    app_k10_live_t at;
    app_k10_wp_t   to;                  /* the waypoint chosen: number wp, NONE for none */
} g;
#define A (g.api)

uint64_t __aeabi_uidivmod(uint32_t n, uint32_t d){ return A->uidivmod(n, d); }
uint64_t __aeabi_uidiv(uint32_t n, uint32_t d) __attribute__((alias("__aeabi_uidivmod")));
uint64_t __aeabi_idivmod(int32_t n, int32_t d){ return A->idivmod(n, d); }
uint64_t __aeabi_idiv(int32_t n, int32_t d) __attribute__((alias("__aeabi_idivmod")));
void *memcpy(void *d, const void *s, __SIZE_TYPE__ n)           /* the compiler calls it for structures */
{
    char *o = d;
    for (const char *p = s; n--; ) { *o++ = *p++; __asm__(""); }
    return d;
}

static const uint16_t kScale[SCALES] = { 1, 2, 5, 10, 20, 50, 100, 200, 500, 1000 };     /* m a row */

static char *text(char *o, uint16_t t) { A->asset_read(t, o, TEXT_MAX); while (*o) o++; return o; }
static char *num(char *o, uint32_t v) { return A->append_u32(o, v); }
static void read(uint32_t a, void *p, uint8_t n) { A->sys_storage_read(a, p, n); }
static uint32_t mag(int32_t v) { return v < 0 ? (uint32_t)-v : (uint32_t)v; }

/* sine x 127 of whole degrees, from the table in 5 degree steps */
static int16_t sine(uint16_t deg)
{
    deg %= 360u;
    const bool neg = deg >= 180u;
    if (neg) deg -= 180u;
    if (deg > 90u) deg = 180u - deg;
    const uint8_t i = (uint8_t)(deg / 5u), f = (uint8_t)(deg % 5u);
    const int16_t a = g.sin[i], b = f ? g.sin[i + 1u] : 0;
    const int16_t v = (int16_t)(a + (f ? (b - a) * f / 5 : 0));
    return neg ? (int16_t)-v : v;
}

/* from here to there in metres, on a plane: good enough to some 500 km */
static int32_t metres(int32_t ude) { ude /= 9; return ude + ude / 532; }       /* 0.11132 m */
static void offset(int32_t lat, int32_t lon, int32_t *east, int32_t *north)
{
    int32_t d = lon - g.at.lon;
    if (d > 180000000) d -= 360000000; else if (d < -180000000) d += 360000000;
    *north = metres(lat - g.at.lat);
    *east  = metres(d) / 127 * g.cosine + metres(d) % 127 * g.cosine / 127;
}

/* compass bearing of a vector, whole degrees */
static uint16_t bearing(int32_t east, int32_t north)
{
    uint32_t ae = mag(east), an = mag(north);
    while ((ae | an) >> 19) { ae >>= 1; an >>= 1; }
    const uint32_t mn = ae < an ? ae : an, mx = ae < an ? an : ae;
    if (!mx) return 0;
    const uint32_t t = (mn << 12) / mx;
    uint32_t a = (450u * t + ((156u * t * (4096u - t)) >> 12) + 2048u) >> 12;      /* tenths */
    if (ae > an) a = 900u - a;
    if (north < 0) a = 1800u - a;
    if (east < 0) a = 3600u - a;
    a = (a + 5u) / 10u;
    return (uint16_t)(a >= 360u ? 0 : a);
}

static uint32_t distance(int32_t east, int32_t north)
{
    uint32_t e = mag(east), n = mag(north);
    uint8_t s = 0;
    while ((e | n) > 40000u) { e >>= 1; n >>= 1; s++; }
    const uint32_t q = e * e + n * n;
    uint32_t r = 0;
    for (uint32_t b = 0x8000u; b; b >>= 1) if ((r + b) * (r + b) <= q) r += b;
    return r << s;
}

static char *far(char *o, uint32_t m)       /* 850m, 1.24km, 12.4km, 124km */
{
    if (m < 1000u) { o = num(o, m); *o++ = 'm'; return o; }
    o = num(o, m / 1000u);
    if (m < 100000u) {
        *o++ = '.';
        const uint32_t c = m % 1000u / 10u;
        *o++ = (char)('0' + c / 10u);
        if (m < 10000u) *o++ = (char)('0' + c % 10u);
    }
    *o++ = 'k'; *o++ = 'm';
    return o;
}

/* ---------------------------------------------------------------- drawing, y from the top of the 56 rows */
static void dot(int32_t x, int32_t y) { if (x >= 0 && x < 128 && y >= 0 && y < 56) A->fb[y >> 3][x] |= (uint8_t)(1u << (y & 7)); }

static void line(int32_t x0, int32_t y0, int32_t x1, int32_t y1)
{
    const int32_t dx = x1 - x0, dy = y1 - y0;
    const int32_t n = mag(dx) > mag(dy) ? (int32_t)mag(dx) : (int32_t)mag(dy);
    if (!n) { dot(x0, y0); return; }
    for (int32_t i = 0; i <= n; i++) dot(x0 + dx * i / n, y0 + dy * i / n);
}

/* on the map; far away: held just outside it, so that lines there keep out of the picture or cross it about right */
static void place(int32_t lat, int32_t lon, int32_t *x, int32_t *y)
{
    int32_t e, n;
    const int32_t m = kScale[g.scale];
    offset(lat, lon, &e, &n);
    e = e * 19 / (13 * m); n /= m;          /* the LCD's dots are taller than wide: 38 columns look like 26 rows */
    if (e > 2000) e = 2000; else if (e < -2000) e = -2000;
    if (n > 2000) n = 2000; else if (n < -2000) n = -2000;
    *x = 64 + e;
    *y = 28 - n;
}
static bool seen(int32_t x, int32_t y) { return x >= 0 && x < 128 && y >= 0 && y < 56; }

static void drawMap(void)
{
    char s[32];
    app_k10_pt_t part[16];                              /* read 16 at a time: every second all of them */
    int32_t x, y, px = 0, py = 0;
    bool was = false;
    uint16_t i = g.at.head;
    for (uint16_t k = 1; k < POINTS; k++) {             /* from the oldest to the newest */
        if (++i >= POINTS) i = 0;
        if (k == 1u || !(i & 15u)) A->sys_storage_read(APP_K10_TRACK_BASE + (i & ~15u) * 16u, part, sizeof part);
        const app_k10_pt_t *const p = &part[i & 15u];
        if (p->tag != APP_K10_PT && p->tag != APP_K10_PT_FIRST) { was = false; continue; }
        place(p->lat, p->lon, &x, &y);
        if (was && p->tag == APP_K10_PT && (seen(x, y) || seen(px, py))) line(px, py, x, y);
        else dot(x, y);
        px = x; py = y; was = true;
    }
    if (was && g.at.on && g.at.fix && (seen(px, py))) line(px, py, 64, 28);
    for (uint8_t w = 0; w < APP_K10_WP_MAX; w++) {
        app_k10_wp_t q;
        read(APP_K10_WP_BASE + w * 32u, &q, sizeof q);
        if (q.state != APP_K10_WP) continue;
        place(q.lat, q.lon, &x, &y);
        for (int8_t d = -2; d <= 2; d++) { dot(x + d, y + d); dot(x + d, y - d); }
        if (w == g.wp && seen(x, y)) { q.name[8] = 0; A->print_tiny(q.name, (uint8_t)(x > 90 ? 90 : x + 4), (uint8_t)(y > 49 ? 49 : y), false, true); }
    }
    for (int8_t d = -3; d <= 3; d++) { dot(64 + d, 25); dot(64 + d, 31); dot(61, 28 + d); dot(67, 28 + d); }
    /* the scale: 25 rows, as columns */
    for (uint8_t c = 0; c < 38u; c++) dot(c, 55);
    dot(0, 54); dot(37, 54); dot(0, 53); dot(37, 53);
    *far(s, kScale[g.scale] * 25u) = 0;
    A->print_tiny(s, 0, 47, false, true);
}

static void drawWay(void)
{
    char s[32], *o;
    int32_t e, n;
    if (g.wp == NONE) {
        *text(s, T_NOWP) = 0; A->print_normal(s, 0, 127, 2);
        *text(s, T_MARK) = 0; A->print_tiny(s, 22, 34, false, true);
        return;
    }
    g.to.name[15] = 0;
    A->print_bold(g.to.name, 0, 0, 0);
    if (!g.placed) { *text(s, T_NOPOS) = 0; A->print_normal(s, 0, 0, 3); return; }
    offset(g.to.lat, g.to.lon, &e, &n);
    const uint32_t m = distance(e, n);
    const uint16_t b = bearing(e, n);
    *far(s, m) = 0;
    A->print_string(s, 0, 0, 2, 8);
    o = num(s, b); *o++ = ' ';                      /* degrees, and in words */
    *text(o, (uint16_t)(T_DIR + (b + 22u) / 45u % 8u * T_DIR_STRIDE)) = 0;
    A->print_normal(s, 0, 0, 4);
    o = num(s, g.at.kmh); *o++ = 'k'; *o++ = 'm'; *o++ = '/'; *o++ = 'h';
    if (g.at.kmh >= 3u && m < 1000000u) {           /* the time it takes at this speed */
        const uint32_t t = m * 6u / (100u * g.at.kmh) + 1u;
        *o++ = ' ';
        o = num(o, t / 60u); *o++ = ':'; *o++ = (char)('0' + t % 60u / 10u); *o++ = (char)('0' + t % 10u);
    }
    *o = 0;
    A->print_normal(s, 0, 0, 5);
    /* the arrow: to the waypoint, ahead is up while it moves, else north */
    const uint16_t a = (uint16_t)(g.at.kmh >= 3u ? b + 360u - g.at.course : b);
    int32_t x[4], y[4];
    static const uint16_t turn[4] = { 0, 145, 180, 215 };
    static const uint8_t  len[4]  = { 22, 21, 9, 21 };
    for (uint8_t i = 0; i < 4u; i++) {
        x[i] = 95 + sine((uint16_t)(a + turn[i])) * len[i] * 19 / (127 * 13);
        y[i] = 29 - sine((uint16_t)(a + turn[i] + 90u)) * len[i] / 127;
    }
    for (uint8_t i = 0; i < 4u; i++) line(x[i], y[i], x[(i + 1u) & 3u], y[(i + 1u) & 3u]);
    if (g.at.kmh < 3u) { s[0] = 'N'; s[1] = 0; A->print_tiny(s, 94, 0, false, true); }
}

/* the next waypoint in that direction, from number `from` on; NONE when there is none */
static void choose(uint8_t from, int8_t d)
{
    for (uint8_t k = 0; k < APP_K10_WP_MAX; k++) {
        const uint8_t w = (uint8_t)(from + d * k) & (APP_K10_WP_MAX - 1u);
        read(APP_K10_WP_BASE + w * 32u, &g.to, sizeof g.to);
        if (g.to.state == APP_K10_WP) { g.wp = w; return; }
    }
    g.wp = NONE;
}

static int32_t track(void *p, uint16_t n) { return A->k10_aprs(APP_K10_TRACK, p, n); }

/* named after the local time: "30 14:23:05" */
static void mark(void)
{
    app_k10_wp_t w;
    uint32_t t[2] = { 0, 0 };
    if (!g.placed) return;
    for (uint8_t i = 0; i < sizeof w; i++) ((uint8_t *)&w)[i] = 0;
    A->k10_aprs(APP_K10_TIME, t, 8);
    w.utc = t[0]; w.lat = g.at.lat; w.lon = g.at.lon;
    char *o = w.name;
    if (t[0]) {
        const uint32_t s = (t[0] + t[1]) % 86400u;
        const uint8_t v[3] = { (uint8_t)(s / 3600u), (uint8_t)(s / 60u % 60u), (uint8_t)(s % 60u) };
        for (uint8_t i = 0; i < 3u; i++) { if (i) *o++ = ':'; *o++ = (char)('0' + v[i] / 10u); *o++ = (char)('0' + v[i] % 10u); }
    } else { *o++ = 'W'; *o++ = 'P'; }
    const int32_t n = track(&w, APP_K10_TRACK_MARK);
    g.full = n < 0;
    if (n >= 0) choose((uint8_t)n, 1);
    A->play_tone(g.full ? 400u : 1000u, 60u);
}

static void draw(void)
{
    char s[32], *o;
    A->display_clear();
    A->status_clear();
    *text(s, T_NAV) = 0;
    A->print_inverse(s, 2, 0, true, true, 15);
    o = s;
    *o++ = (char)('1' + g.page); *o++ = ' ';
    o = text(o, g.full ? T_FULL : (uint16_t)(T_FIX + g.at.fix * T_FIX_STRIDE)); *o = 0;
    A->print_tiny(s, 20, 1, true, true);
    if (g.at.on) { *text(s, T_REC) = 0; A->print_inverse(s, 60, 0, true, true, 73); }
    else { s[0] = '*'; *text(s + 1, T_REC) = 0; A->print_tiny(s, 58, 1, true, true); }
    A->draw_battery();
    if (g.page) drawWay();
    else if (g.placed) drawMap();
    else { *text(s, T_NOPOS) = 0; A->print_normal(s, 0, 127, 3); }
    A->blit_status();
    A->blit_full();
}

/* rec: recording was switched on (1) or off (0) here. The firmware keeps that only once the app has
 * ended; the config survives the radio being switched off in the app, and the next start asks again. */
static void keep(uint8_t rec)
{
    const uint8_t cfg[3] = { g.scale, g.wp, rec };
    A->cfg_save(cfg, sizeof cfg);
}

static void press(uint8_t k)
{
    const int8_t d = k == APP_KEY_2 ? 1 : k == APP_KEY_8 ? -1 : 0;
    g.dirty = true;
    if (k == APP_KEY_UP || k == APP_KEY_DOWN) g.page ^= 1u;
    else if (k == APP_KEY_MENU) mark();
    else if (k == APP_KEY_STAR) {
        track(0, (uint16_t)(APP_K10_TRACK_ON | (g.at.on ? 0u : 0x100u)));
        keep(!g.at.on);
    }
    else if (d && !g.page) { if (d > 0 ? g.scale > 0 : g.scale < SCALES - 1u) g.scale = (uint8_t)(g.scale - d); }
    else if (d && g.wp != NONE) choose((uint8_t)(g.wp + d), d);
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api)
{
    uint8_t cfg[3] = { NONE, NONE, NONE };
    g.api = api;
    api->backlight_on();
    api->asset_read(D_SIN, g.sin, sizeof g.sin);
    api->cfg_load(cfg, sizeof cfg);
    g.scale = cfg[0] < SCALES ? cfg[0] : 3u;
    choose(cfg[1] < APP_K10_WP_MAX ? cfg[1] : 0, 1);
    if (cfg[2] < 2u) track(0, (uint16_t)(APP_K10_TRACK_ON | cfg[2] << 8));
    g.prevKey = api->get_key();
    uint16_t held = 0;
    uint8_t t = 0;
    for (;;) {
        const uint8_t k = api->get_key();
        if (!t) {                               /* every second */
            t = 100;
            g.placed = track(&g.at, APP_K10_TRACK_LIVE) == 1;
            g.cosine = sine((uint16_t)(90u + mag(g.at.lat) / 1000000u));
            api->battery_sample();
            g.dirty = true;
        }
        t--;
        if (g.dirty && k != APP_KEY_SAVER) { g.dirty = false; draw(); }
        if (k != g.prevKey) {
            g.prevKey = k;
            held = 0;
            if (k == APP_KEY_EXIT) break;
            if (k != APP_KEY_INVALID && k != APP_KEY_SAVER) {
                api->backlight_on();
                g.full = false;
                if (k == APP_KEY_WAKE) g.dirty = true;
                else { press(k); t = 0; }
            }
        } else if (k == APP_KEY_0 && g.page && g.wp != NONE && ++held == 100u) {
            track(0, (uint16_t)(APP_K10_TRACK_UNMARK | g.wp << 8));
            choose(g.wp, 1);
            g.dirty = true;
        }
        api->backlight_update();
        api->delay_ms(10);
    }
    keep(NONE);
}
