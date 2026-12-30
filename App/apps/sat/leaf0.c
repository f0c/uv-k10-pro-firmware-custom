/* Leaf 0: the sky plot; the texts are leaf 2. */
#include "sat.h"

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
void drawPlot(void) {
    A->display_clear();
    if (!g.have) return;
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
    int32_t best = -1;                       /* the direction with the most of it */
    for (int32_t d = 0; d < 360; d++) {
        const int32_t m = g.e * sin64(d) + g.n * sin64(d + 90), w = g.e * sin64(d + 90) - g.n * sin64(d);
        if (m > 0 && (best < 0 || (w < 0 ? -w : w) < best)) { best = w < 0 ? -w : w; g.az = (uint16_t)d; }
    }
    const uint8_t x = (uint8_t)(CX + g.e * 39 / 120), y = (uint8_t)(CY - g.n * RY / 120);
    for (int32_t k = 1; k < 24; k++)                 /* 5 x 5 without its corners */
        if (k != 4 && k != 20) px((uint32_t)(x + k % 5 - 2), (uint32_t)(y + k / 5 - 2));
}
