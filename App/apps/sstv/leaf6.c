/* Leaf 6: the start of a reception: when its VIS is in, or in the middle of a picture whose
 * VIS was not heard (noise, a fade, SSTV opened late). Such a picture is told by the distance
 * of its syncs. It fills the picture from the top. */
#include "sstv.h"
#define RELOCK 3u                      /* as sstv_app.c */
#define MID_BACK 8                     /* periods looked back, */
#define MID_HITS 5u                    /* syncs in place among them */
#define MID_TRY  6u                    /* periods watched before it is kept */
#define SLIP     6                     /* lines in a row that say it is the other one: believed. Fewer happen in noise */

/* The container for it: an empty "receive" one, else the oldest. */
static void openDst(void) {
    app_k10_pic_t c;
    k10_pic_hdr_t h;
    uint32_t oldest = 0xFFFFFFFFu;
    g.dst = NONE;
    g.seq = 0;
    for (int32_t s = 0; (s = g.A->k10_pic(APP_K10_PIC_NEXT, (uint32_t)s, &c, 0)) >= 0; s++) {
        if (!c.rx) continue;
        const bool used = picHdr((uint8_t)s, &h);
        const uint32_t q = used ? h.seq + 1u : 0u;
        if (q < oldest) { oldest = q; g.dst = (uint8_t)s; }
        if (q > g.seq) g.seq = q;
    }
    g.erased = NONE;
    g.armed = 0;
}
static void startImage(void) {
    g.line = g.out = g.racc = 0;
    g.row = g.cnt = 0;
    memset(g.acc, 0, 256);
    memset(g.img, 0, 1024);
    g.per = g.m.per0;
    g.miss = RELOCK;                   /* the first sync is taken anywhere (QSSTV starts 9 ms early) */
    g.c = g.pred = g.t0 + g.m.first;
    g.found = g.prevFound = 0;
    g.st = H_LINE;
    g.live = g.image = 1;
    g.status = ST_RX;
    g.sat->fresh = 0;
    g.sat->vote = 0;
    g.clr = 0;                         /* the LCD is cleared a page per period */
    openDst();
    g.A->backlight_on();
}
/* the VIS byte (parity included) picks the mode; the caller starts the period */
bool rxStart(void) {
    for (unsigned i = 0; i < MODE_COUNT; i++) {
        const uint16_t a = (uint16_t)(MODES + i * MODE_SIZE);
        g.A->asset_read(a, &g.m, MODE_RX);
        if (g.m.vis == g.code) {
            g.rxMode = (uint8_t)i;
            startImage();
            return true;
        }
    }
    return false;
}

/* syncs in place for periods of `per` (1/16 samples), counted back from the newest */
static unsigned hits(int32_t newest, int32_t per) {
    unsigned mask = 0, c = 0;
    for (unsigned j = 0; j < SYNCS; j++) {
        const int32_t d = newest - g.sat->sync[j];
        if (d <= 0 || d > per * (MID_BACK + 1) / 16) continue;
        const int32_t k = (d * 16 + per / 2) / per, e = d - k * per / 16;
        if (k >= 1 && k <= MID_BACK && e <= 8 + 2 * k && e >= -8 - 2 * k && !(mask >> k & 1u)) { mask |= 1u << k; c++; }
    }
    return c;
}
static void find(void) {
    const int32_t newest = g.sat->sync[(g.sat->hi - 1u) % SYNCS];
    mrx_t m;
    for (unsigned i = 0; i < MODE_COUNT; i++) {
        g.A->asset_read((uint16_t)(MODES + i * MODE_SIZE), &m, MODE_RX);
        if (m.vis == 12u || hits(newest, m.per0) < MID_HITS) continue;     /* not Robot 72: every other line of a weak Robot 36 */
        g.m = m;
        g.rxMode = (uint8_t)i;
        g.per = g.m.per0;
        g.c = newest;
        while (g.c <= g.n) g.c += g.per >> 4;
        g.pred = g.c;
        g.found = g.prevFound = g.miss = 0;
        g.line = 0;
        g.clr = 8; g.dirty = 0;                      /* the screen stays */
        g.mid = MID_TRY;
        g.sat->vote = 0;
        g.st = H_LINE;
        restart();
        return;
    }
}
bool rxLine(void) {
    sat_t *s = g.sat;
    const unsigned was = (g.line - 1u) & 1u;
    int8_t v = 0;                                    /* Robot 36, 1500 Hz before Cr, 2300 Hz before Cb: 1 the line it is taken for, -1 the other */
    if (!g.lineDone) {
        if (g.redraw == 2u) return false;            /* the last one has no header yet */
        s->fresh = 0;
        if (g.st == H_HUNT && g.n - s->hold >= 0) find();
        return false;
    }
    if (g.m.layout == L_R36) {
        uint8_t *c = g.w + (was ? 640 : 800);
        v = (c[0] > 128u) == was ? 1 : -1;
        const bool clear = (uint8_t)(c[0] - 48u) > 160u;     /* noise is in the middle */
        if (!g.mid && !(clear && g.prevFound)) v = 0;
        c[0] = c[1];                                 /* the separator is in the first pixels */
        g.w[0] = g.w[1];
    }
    if (!g.mid) {
        if (v > 0) s->vote = 0;
        if (v >= 0 || ++s->vote < SLIP) return true;
        s->vote = 0;                                 /* a fade took a line, or made one: red and blue would change places */
        g.line++;
        return false;                                /* this one is left out: the pairs are right again */
    }
    if (g.miss >= RELOCK) { hunt(); return false; }  /* it was none */
    s->vote = (int8_t)(s->vote + v);
    if (v && g.mid == 1u && was == (s->vote > 0 ? 0u : 1u)) return false;     /* the next one is a second line: one more */
    if (--g.mid) return false;
    const int32_t per = g.per, c = g.c;
    startImage();                                    /* kept from here on */
    g.per = per;
    g.c = g.pred = c;
    g.miss = 0;
    return false;
}
