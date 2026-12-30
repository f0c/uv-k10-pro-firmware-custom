/*
 * Clock - the time, and setting it, as an overlay app, UV-K10 Pro only.
 *
 * The firmware keeps the clock (RTC, APP_K10_TIME): it runs on while the radio is
 * off and takes the time from the phone, the programming software and the GNSS.
 * This shows it, and sets it by hand; the menu entry "Clock" opens it.
 *
 * Keys: MENU set the local time: digits, left / right (UP / DOWN) move, MENU keeps it,
 * EXIT goes back. EXIT quits.
 */

#include <stdint.h>
#include <stdbool.h>
#include "../app_api.h"
#include "clock_assets.h"

#define EPOCH_MIN 1704067200u         /* 2024-01-01: anything earlier is not set (k10_clock.c) */

typedef struct { uint16_t year; uint8_t month, day, hour, min, sec, wday; } tm_t;

static struct {
    const app_api_t *api;
    uint32_t utc, zone;               /* seconds; zone: local minus UTC, modulo 2^32 */
    char     dig[13];                 /* YYYYMMDDhhmm while it is set */
    uint8_t  pos, prevKey;
    bool     edit, bad;
} g;
#define A (g.api)

uint64_t __aeabi_uidivmod(uint32_t n, uint32_t d){ return A->uidivmod(n, d); }
uint64_t __aeabi_uidiv(uint32_t n, uint32_t d) __attribute__((alias("__aeabi_uidivmod")));

static void now(void)
{
    uint32_t t[2] = { 0, 0 };
    A->k10_aprs(APP_K10_TIME, t, sizeof t);
    g.utc = t[0]; g.zone = t[1];
}

static void split(uint32_t t, tm_t *o)
{
    const uint32_t days = t / 86400u, s = t - days * 86400u;
    o->hour = (uint8_t)(s / 3600u);
    o->min  = (uint8_t)(s / 60u % 60u);
    o->sec  = (uint8_t)(s % 60u);
    o->wday = (uint8_t)((days + 4u) % 7u);
    const uint32_t z = days + 719468u, era = z / 146097u, doe = z - era * 146097u;
    const uint32_t yoe = (doe - doe / 1460u + doe / 36524u - doe / 146096u) / 365u;
    const uint32_t doy = doe - (365u * yoe + yoe / 4u - yoe / 100u), mp = (5u * doy + 2u) / 153u;
    o->day   = (uint8_t)(doy - (153u * mp + 2u) / 5u + 1u);
    o->month = (uint8_t)(mp < 10u ? mp + 3u : mp - 9u);
    o->year  = (uint16_t)(yoe + era * 400u + (o->month <= 2u));
}

static uint32_t join(uint32_t y, uint32_t m, uint32_t d)
{
    y -= m <= 2u;
    const uint32_t era = y / 400u, yoe = y - era * 400u;
    const uint32_t doy = (153u * (m > 2u ? m - 3u : m + 9u) + 2u) / 5u + d - 1u;
    return (era * 146097u + yoe * 365u + yoe / 4u - yoe / 100u + doy - 719468u) * 86400u;
}

static char *two(char *o, uint32_t v) { *o++ = (char)('0' + v / 10u % 10u); *o++ = (char)('0' + v % 10u); return o; }
static char *text(char *o, uint16_t at)
{
    A->asset_read(at, o, TEXT_MAX);
    while (*o) o++;
    return o;
}

/* "UTC+8", "UTC-3:30" */
static char *zone(char *o)
{
    int32_t z = (int32_t)g.zone;
    *o++ = 'U'; *o++ = 'T'; *o++ = 'C'; *o++ = z < 0 ? '-' : '+';
    if (z < 0) z = -z;
    const uint32_t m = (uint32_t)z / 60u;
    o = A->append_u32(o, m / 60u);
    if (m % 60u) { *o++ = ':'; o = two(o, m % 60u); }
    *o = 0;
    return o;
}

static void box(uint8_t x, uint8_t y, uint8_t w, uint8_t h)
{
    for (uint8_t j = y; j < y + h; j++)
        for (uint8_t i = x; i < x + w; i++)
            A->fb[j >> 3][i] |= (uint8_t)(1u << (j & 7u));
}

/* a digit of seven segments, 18 x 30 */
static void digit(uint8_t x, uint8_t v)
{
    static const uint8_t seg[10] = { 0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F };
    const uint8_t s = seg[v];
    if (s & 0x01u) box(x + 1u, 1, 16, 4);
    if (s & 0x02u) box(x + 14u, 2, 4, 14);
    if (s & 0x04u) box(x + 14u, 16, 4, 14);
    if (s & 0x08u) box(x + 1u, 27, 16, 4);
    if (s & 0x10u) box(x, 16, 4, 14);
    if (s & 0x20u) box(x, 2, 4, 14);
    if (s & 0x40u) box(x + 1u, 14, 16, 4);
}

static void draw(void)
{
    char s[32], *o;
    A->display_clear();
    A->status_clear();
    A->draw_battery();
    text(s, g.edit ? T_SET : T_TITLE);
    A->print_inverse(s, 2, 0, true, true, g.edit ? 35 : 23);
    if (g.edit) {
        zone(s);
        A->print_normal(s, 0, 127, 0);
        o = s;
        for (uint8_t i = 0; i < 8u; i++) { if (i == 4u || i == 6u) *o++ = '-'; *o++ = g.dig[i]; }
        *o = 0;
        A->print_string(s, 24, 0, 1, 8);
        s[0] = g.dig[8]; s[1] = g.dig[9]; s[2] = ':'; s[3] = g.dig[10]; s[4] = g.dig[11]; s[5] = 0;
        A->print_string(s, 44, 0, 3, 8);
        const uint8_t p = g.pos;             /* under the digit being typed */
        if (p < 8u) box((uint8_t)(24u + (p + (p >= 4u) + (p >= 6u)) * 8u), 23, 7, 1);
        else        box((uint8_t)(44u + (p - 8u + (p >= 10u)) * 8u), 39, 7, 1);
        text(s, g.bad ? T_BAD : T_HELP);
        A->print_normal(s, 0, 127, 6);
    } else {
        text(s, T_KEY);
        A->print_tiny(s, 32, 1, true, true);
        if (g.utc < EPOCH_MIN) {
            text(s, T_NONE);
            A->print_bold(s, 0, 127, 2);
        } else {
            tm_t t;
            split(g.utc + g.zone, &t);
            digit(0, t.hour / 10u);  digit(22, t.hour % 10u);
            digit(52, t.min / 10u);  digit(74, t.min % 10u);
            box(44, 9, 4, 4); box(44, 20, 4, 4);
            *two(s, t.sec) = 0;
            A->print_string(s, 104, 0, 2, 8);
            o = A->append_u32(s, t.year);
            *o++ = '-'; o = two(o, t.month); *o++ = '-'; o = two(o, t.day); *o++ = ' ';
            text(o, (uint16_t)(T_DAY + t.wday * T_DAY_STRIDE));
            A->print_bold(s, 0, 0, 5);
            split(g.utc, &t);
            o = zone(s);
            *o++ = ' '; *o++ = ' '; *o++ = 'U'; *o++ = 'T'; *o++ = 'C'; *o++ = ' ';
            o = two(o, t.hour); *o++ = ':'; o = two(o, t.min); *o = 0;
            A->print_normal(s, 0, 0, 6);
        }
    }
    A->blit_status();
    A->blit_full();
}

static void begin(void)
{
    tm_t t;
    split((g.utc < EPOCH_MIN ? EPOCH_MIN : g.utc) + g.zone, &t);
    char *o = two(two(g.dig, t.year / 100u), t.year % 100u);
    *two(two(two(two(o, t.month), t.day), t.hour), t.min) = 0;
    g.pos = 0;
    g.edit = true;
}

static uint32_t num(uint8_t at) { return (uint32_t)(g.dig[at] - '0') * 10u + (uint32_t)(g.dig[at + 1u] - '0'); }

static bool commit(void)
{
    const uint32_t y = num(0) * 100u + num(2), m = num(4), d = num(6), h = num(8), n = num(10);
    if (y < 2024u || y > 2099u || m < 1u || m > 12u || d < 1u || d > 31u || h > 23u || n > 59u) return false;
    uint32_t t[2] = { join(y, m, d), 0 };
    tm_t c;
    split(t[0], &c);
    if (c.month != m) return false;          /* 31 February */
    t[0] += h * 3600u + n * 60u - g.zone;
    A->k10_aprs(APP_K10_TIME, t, APP_K10_TIME_SET);
    return true;
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api)
{
    g.api = api;
    api->backlight_on();
    g.prevKey = api->get_key();
    uint32_t shown = 0xFFFFFFFFu;
    uint8_t batt = 0, up = 0;
    bool dirty = true;
    for (;;) {
        const uint8_t k = api->get_key();
        if (k != APP_KEY_INVALID) up = 0;
        else if (up < 3u) up++;
        if (k != g.prevKey && (k != APP_KEY_INVALID || up == 3u)) {     /* a bouncing key is one press */
            g.prevKey = k;
            if (k == APP_KEY_WAKE) dirty = true;
            if (k <= APP_KEY_EXIT || k == APP_KEY_K10_SIDE3) api->backlight_on();
            if (!g.edit) {
                if (k == APP_KEY_EXIT) return;
                if (k == APP_KEY_MENU) { begin(); dirty = true; }
            } else {
                const bool bad = g.bad;
                if (k != APP_KEY_INVALID) g.bad = false;
                if (k <= APP_KEY_9) { g.dig[g.pos] = (char)('0' + k); if (g.pos < 11u) g.pos++; }
                else if (k == APP_KEY_UP)   { if (g.pos) g.pos--; }
                else if (k == APP_KEY_DOWN) { if (g.pos < 11u) g.pos++; }
                else if (k == APP_KEY_MENU) { if (commit()) g.edit = false; else g.bad = true; }
                else if (k == APP_KEY_EXIT) g.edit = false;
                dirty |= k <= APP_KEY_EXIT || bad != g.bad;
            }
        }
        now();
        if (dirty || (!g.edit && g.utc != shown)) {
            dirty = false;
            shown = g.utc;
            if (k != APP_KEY_SAVER) draw();
        }
        if (!++batt) api->battery_sample();
        api->backlight_update();
        api->delay_ms(10);
    }
}
