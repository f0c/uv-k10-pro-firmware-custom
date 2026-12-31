/* Leaf 2: the texts around the sky plot, and what is sent to the display. */
#include "sat.h"

static uint32_t isqrt(uint32_t n) {
    uint32_t r = 0, b = 1u << 30;
    while (b > n) b >>= 2;
    for (; b; b >>= 2) { if (n >= r + b) { n -= r + b; r = (r >> 1) + b; } else r >>= 1; }
    return r;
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
void drawText(bool tx) {
    char s[32], *o;
    A->status_clear();
    A->print_inverse("SAT", 2, 0, true, true, 14);
    if (tx) A->print_inverse("TX", 40, 0, true, true, 48);
    else if (g.utc < g.denied) {
        A->asset_read((uint16_t)(T_WHY + g.why * T_WHY_STRIDE), s, T_WHY_STRIDE);
        uint8_t n = 0;
        while (s[n]) n++;
        A->print_inverse(s, 40, 0, true, true, (uint8_t)(40u + 4u * n));
    }
    else if (g.have && !active()) A->print_tiny("WAIT", 40, 1, true, true);     /* silent until 30 s before AOS */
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
    const int32_t t = since(), n = len();
    int32_t el = 90 - (int32_t)isqrt((uint32_t)(g.e * g.e + g.n * g.n)) * 3 / 4;
    if (el < 0) el = 0;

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
    num(put(s, "AZ "), g.az); tiny(s, false, 38);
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

