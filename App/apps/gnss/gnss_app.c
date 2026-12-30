/*
 * GNSS - the state of the built-in receiver as an overlay app, UV-K10 Pro only. The
 * receiver is powered while the app runs, whatever the menu's GNSS setting; * changes
 * that setting. Left / right turn the pages:
 *   1  fix (none, 2D, 3D), UTC, position, altitude, satellites, HDOP or, moving, speed
 *      and course
 *   2  the 14 strongest satellites: signal bars (0 to 50 dB-Hz), system, number
 *   3  the sky: north up, the rim is the horizon. Square GPS, cross BeiDou, ring the
 *      others; a single dot: seen in the almanac, not heard
 *
 * The sentences come from the firmware (APP_RADIO_GNSS_LINE), checksum checked:
 * RMC time, date, position, speed; GGA altitude, satellites used, HDOP; GSA 2D or 3D;
 * GSV the satellites in view, every third second (APP_RADIO_GNSS_SKY).
 */

#include <stdint.h>
#include <stdbool.h>
#include "../app_api.h"
#include "gnss_assets.h"

#define SATS 40u
static struct {
    const app_api_t *api;
    char     time[9], date[9];        /* hh:mm:ss, dd/mm/yy */
    char     lat[14], lon[15];        /* ddmm.mmmm N, dddmm.mmmm E */
    char     alt[9], sats[3], hdop[5], speed[8], course[6];
    char     line[APP_GNSS_LINE_MAX];
    char     valid, mode;             /* RMC status, 'A' with a fix; GSA: '1' none, '2' 2D, '3' 3D */
    struct { char sys; uint8_t id, el, az, snr; } sat[SATS];    /* az: 2 degrees; el 0xFF: not known */
    uint8_t  n, page;
    uint32_t sentences;
    uint8_t  setting, prevKey, sin[19];
    bool     dirty;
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

/* field n of the sentence (0: its type); returns the end of dst */
static char *field(uint8_t n, char *dst, uint8_t size)
{
    const char *p = g.line;
    while (n && *p)
        if (*p++ == ',')
            n--;
    while (*p && *p != ',' && *p != '*' && --size)
        *dst++ = *p++;
    *dst = 0;
    return dst;
}

/* "hhmmss" -> "hh:mm:ss"; nothing when the field is empty */
static void pairs(uint8_t n, char *dst, char sep)
{
    char f[7];
    if (field(n, f, sizeof f) - f < 6)
        return;
    for (uint8_t i = 0; i < 6u; i++) {
        *dst++ = f[i];
        if (i == 1u || i == 3u)
            *dst++ = sep;
    }
    *dst = 0;
}

static void place(uint8_t n, char *dst, uint8_t size)
{
    char f[12];
    if (field(n, f, sizeof f) == f)
        return;                       /* keeps the last one */
    char *e = field(n, dst, size);
    *e++ = ' ';
    field((uint8_t)(n + 1u), e, 2);
}

static uint16_t num(uint8_t n)          /* whole part; 0xFFFF for an empty field */
{
    char f[7];
    if (field(n, f, sizeof f) == f) return 0xFFFFu;
    uint16_t v = 0;
    for (const char *p = f; *p >= '0' && *p <= '9'; p++) v = (uint16_t)(v * 10u + (uint8_t)(*p - '0'));
    return v;
}

/* GSV: sentences, number, in view, then 4 x id, elevation, azimuth, SNR */
static void view(void)
{
    const char sys = g.line[1];                       /* P GPS, B or D BeiDou, L GLONASS, A Galileo */
    if (num(2) == 1u) {                               /* the list of this system anew */
        uint8_t k = 0;
        for (uint8_t i = 0; i < g.n; i++)
            if (g.sat[i].sys != sys) g.sat[k++] = g.sat[i];
        g.n = k;
    }
    for (uint8_t f = 4; f < 20u && g.n < SATS; f = (uint8_t)(f + 4u)) {
        const uint16_t id = num(f), el = num((uint8_t)(f + 1u)), az = num((uint8_t)(f + 2u)), snr = num((uint8_t)(f + 3u));
        if (id == 0xFFFFu) continue;
        g.sat[g.n].sys = sys;
        g.sat[g.n].id  = (uint8_t)(id > 200u ? id - 200u : id);
        g.sat[g.n].el  = el > 90u || az > 360u ? 0xFFu : (uint8_t)el;
        g.sat[g.n].az  = (uint8_t)(az / 2u);
        g.sat[g.n].snr = snr > 99u ? 0u : (uint8_t)snr;
        g.n++;
    }
    if (num(1) == num(2)) g.dirty = true;
}

static void sentence(void)
{
    const char *t = g.line + 2;       /* past GN, GP, BD */
    if (t[0] == 'R' && t[1] == 'M' && t[2] == 'C') {
        char v[2];
        pairs(1, g.time, ':');
        pairs(9, g.date, '/');
        field(2, v, sizeof v);
        g.valid = v[0];
        place(3, g.lat, 12);
        place(5, g.lon, 13);
        field(7, g.speed, sizeof g.speed);
        field(8, g.course, sizeof g.course);
    } else if (t[0] == 'G' && t[1] == 'G' && t[2] == 'A') {
        field(7, g.sats, sizeof g.sats);
        field(8, g.hdop, sizeof g.hdop);
        field(9, g.alt, sizeof g.alt);
    } else if (t[0] == 'G' && t[1] == 'S' && t[2] == 'A') {
        char v[2];
        field(2, v, sizeof v);
        g.mode = v[0];
        return;
    } else if (t[0] == 'G' && t[1] == 'S' && t[2] == 'V') {
        view();
        return;
    } else {
        return;
    }
    g.sentences++;
    if (g.page != 1u) g.dirty = true;
}

static char *text(char *o, uint16_t at)
{
    char t[28];
    A->asset_read(at, t, sizeof t);
    for (const char *p = t; *p; )
        *o++ = *p++;
    return o;
}
static char *value(char *o, const char *v)
{
    if (!*v)
        v = "-";
    while (*v)
        *o++ = *v++;
    return o;
}

static void row(uint8_t n, char *s, char *end)
{
    *end = 0;
    A->print_normal(s, 0, 0, n);
}

/* knots "12.34" as km/h "22.8" */
static char *kmh(char *o)
{
    uint32_t v = 0;
    uint8_t  d = 0;                      /* digits after the point */
    bool     dot = false;
    for (const char *p = g.speed; *p && d < 2u; p++) {
        if (*p == '.') { dot = true; continue; }
        v = v * 10u + (uint8_t)(*p - '0');
        d = (uint8_t)(d + dot);
    }
    while (d++ < 2u) v *= 10u;
    v = (v * 1852u + 5000u) / 10000u;    /* tenths */
    o = A->append_u32(o, v / 10u);
    *o++ = '.'; *o++ = (char)('0' + v % 10u);
    return o;
}

static char *used(char *o) { return A->append_u32(text(value(o, g.sats), T_VIEW), g.n); }

static void pageFix(void)
{
    char s[40], *o;
    const uint8_t fix = g.valid == 'A' ? (g.mode == '2' ? 2u : 3u) : g.sentences ? 1u : 0u;
    *text(s, (uint16_t)(T_FIX + fix * T_FIX_STRIDE)) = 0;
    A->print_bold(s, 0, 0, 0);
    o = value(text(s, T_UTC), g.time);
    *o++ = ' ';
    row(1, s, g.date[0] ? value(o, g.date) : o);
    row(2, s, value(text(s, T_LAT), g.lat));
    row(3, s, value(text(s, T_LON), g.lon));
    row(4, s, used(text(value(text(s, T_ALT), g.alt), T_SAT)));
    if (fix < 2u) {
        row(5, s, A->append_u32(text(s, T_NMEA), g.sentences));
    } else {
        o = kmh(s);
        if (o - s == 3 && s[0] < '3') {              /* it stands: no speed, no course */
            o = value(text(s, T_HDOP), g.hdop);
        } else {
            o = text(o, T_KMH);
            for (const char *p = g.course; *p && *p != '.'; ) *o++ = *p++;
        }
        row(5, s, o);
    }
    *text(s, (uint16_t)(T_KEYS + g.setting * T_KEYS_STRIDE)) = 0;
    A->print_tiny(s, 2, 50, false, true);
}

static void dot(int16_t x, int16_t y) { if (x >= 0 && x < 128 && y >= 0 && y < 56) A->fb[y >> 3][x] |= (uint8_t)(1u << (y & 7)); }

/* the strongest first */
static void sort(void)
{
    for (uint8_t i = 1; i < g.n; i++)
        for (uint8_t k = i; k && g.sat[k].snr > g.sat[k - 1u].snr; k--) {
            const __typeof__(g.sat[0]) t = g.sat[k];
            g.sat[k] = g.sat[k - 1u];
            g.sat[k - 1u] = t;
        }
}
static char sysChar(char c) { return c == 'P' ? 'G' : c == 'L' ? 'R' : c == 'A' ? 'E' : c == 'D' ? 'B' : c; }

static void pageSignals(void)
{
    char s[40];
    row(0, s, A->append_u32(text(used(text(s, T_USED)), T_MAX), g.n ? g.sat[0].snr : 0u));
    for (uint8_t x = 0; x < 128u; x = (uint8_t)(x + 4u)) { dot(x, 10); dot(x, 25); }     /* 50 and 25 */
    for (uint8_t x = 0; x < 128u; x++) dot(x, 40);
    for (uint8_t i = 0; i < g.n && i < 14u; i++) {
        const uint8_t h = (uint8_t)((g.sat[i].snr > 50u ? 50u : g.sat[i].snr) * 3u / 5u), x = (uint8_t)(i * 9u);
        for (uint8_t y = 0; y < h; y++) for (uint8_t k = 1; k < 6u; k++) dot(x + k, 39 - y);
        s[0] = sysChar(g.sat[i].sys); s[1] = 0;
        A->print_tiny(s, (uint8_t)(x + 2u), 42, false, true);
        *A->append_u32(s, g.sat[i].id) = 0;
        A->print_tiny(s, x, 49, false, true);
    }
}

/* sine x 127 of k x 2 degrees, from the table in 5 degree steps */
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
#define CX 89
#define CY 28
#define RX 38                           /* the LCD's dots are taller than wide: 38 columns and 26 rows */
#define RY 26                           /* are a circle, the same shape as the sky in Sat */
static void at(uint16_t deg, uint8_t r, int16_t *x, int16_t *y)    /* r in 1/90 of the radii */
{
    const int32_t half = 127 * 45;
    const int32_t dx = (int32_t)r * RX * sine(deg), dy = (int32_t)r * RY * sine((uint16_t)(deg + 90u));
    *x = (int16_t)(CX + (dx + (dx < 0 ? -half : half)) / (127 * 90));
    *y = (int16_t)(CY - (dy + (dy < 0 ? -half : half)) / (127 * 90));
}
static void pageSky(void)
{
    char s[40];
    int16_t x, y;
    *text(s, (uint16_t)(T_FIX + (g.valid == 'A' ? (g.mode == '2' ? 2u : 3u) : g.sentences ? 1u : 0u) * T_FIX_STRIDE)) = 0;
    A->print_bold(s, 0, 0, 0);
    row(2, s, text(s, T_USED));
    row(3, s, used(s));
    row(5, s, text(s, T_HDOP));
    row(6, s, value(s, g.hdop));
    for (uint16_t d = 0; d < 360u; d = (uint16_t)(d + 4u)) { at(d, 90, &x, &y); dot(x, y); if (!(d & 15u)) { at(d, 45, &x, &y); dot(x, y); } }
    dot(CX, CY);
    s[0] = 'N'; s[1] = 0;
    A->print_tiny(s, CX - 1, 4, false, true);
    for (uint8_t i = 0; i < g.n; i++) {
        if (g.sat[i].el == 0xFFu) continue;
        at((uint16_t)(g.sat[i].az * 2u), (uint8_t)(90u - g.sat[i].el), &x, &y);
        if (!g.sat[i].snr) { dot(x, y); continue; }
        const char c = sysChar(g.sat[i].sys);
        const uint16_t m = c == 'G' ? 0x1FFu : c == 'B' ? 0x0BAu : 0x1EFu;     /* 3 x 3 */
        for (uint8_t k = 0; k < 9u; k++) if (m >> k & 1u) dot(x - 1 + k % 3u, y - 1 + k / 3u);
    }
}

static void draw(void)
{
    char s[40];
    A->display_clear();
    A->status_clear();
    *text(s, T_TITLE) = 0;
    A->print_inverse(s, 2, 0, true, true, 19);
    s[0] = (char)('1' + g.page); s[1] = '/'; s[2] = '3'; s[3] = ' ';
    *text(s + 4, (uint16_t)(T_SETTING + g.setting * T_SETTING_STRIDE)) = 0;
    A->print_tiny(s, 26, 1, true, true);
    A->draw_battery();
    if (!g.page) pageFix();
    else if (!g.n) { *text(s, T_NONE) = 0; A->print_normal(s, 0, 127, 3); }
    else if (g.page == 1u) { sort(); pageSignals(); }
    else pageSky();
    A->blit_status();
    A->blit_full();
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api)
{
    g.api = api;
    api->backlight_on();
    api->asset_read(D_SIN, g.sin, sizeof g.sin);
    g.setting = (uint8_t)api->k10_aprs(APP_K10_GNSS, 0, 0);
    g.prevKey = api->get_key();
    g.dirty = true;
    uint8_t batt = 0;
    uint16_t quiet = 0;
    for (;;) {
        if (++quiet > 1200u) {          /* 12 s without a list: asked for again */
            quiet = 0;
            if (!g.n) api->radio_ctl(APP_RADIO_GNSS_LINE, 0, 0);
        }
        while (api->radio_ctl(APP_RADIO_GNSS_LINE, APP_RADIO_GNSS_SKY, g.line) > 0)
            sentence();
        const uint8_t k = api->get_key();
        if (g.dirty && k != APP_KEY_SAVER) {
            g.dirty = false;
            draw();
        }
        if (k != g.prevKey) {
            g.prevKey = k;
            if (k == APP_KEY_EXIT || k == APP_KEY_K10_SIDE3)
                return;
            if (k == APP_KEY_WAKE) g.dirty = true;
            if (k == APP_KEY_UP || k == APP_KEY_DOWN) {         /* left / right */
                g.page = (uint8_t)((g.page + (k == APP_KEY_UP ? 2u : 1u)) % 3u);
                g.dirty = true;
            }
            if (k == APP_KEY_STAR) {
                g.setting = (uint8_t)api->k10_aprs(APP_K10_GNSS, 0, 1);
                g.dirty = true;
            }
        }
        if (!++batt)
            api->battery_sample();
        api->backlight_update();
        api->delay_ms(10);
    }
}
