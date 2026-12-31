/* Leaf 3: the keys, and the end of a reception.
 *
 *   MENU   send the selected picture      left / right  previous / next picture
 *   1      TX mode (F then 1: back)       2  1-bit / dithered     3  speaker
 *   4      picture / info screen          EXIT  back, then quit
 *   5      the passes taken along (leaf 4): left / right, MENU takes one, or leaves the one
 *          taken, EXIT goes back */
#define SAT_LIST_STEP
#include "sstv.h"
#include "../sat_list.h"

/* Reception over: a picture of 16 lines or more gets its header, written last. */
void uiFinish(void) {
    k10_pic_hdr_t h;
    uint32_t t[2] = { 0, 0 };
    if (g.status == ST_RXABORT) g.sat->hold = g.n + 40 * 9600;      /* the rest of it is not wanted */
    if (g.status == ST_LOST) {                       /* its end is noise: the periods without a sync */
        const unsigned bad = g.m.layout == L_PD2 ? 40u : 20u;
        g.out = g.out > bad ? (uint16_t)(g.out - bad) : 0u;
    }
    if (g.dst != NONE && g.out >= KEEP_MIN) {
        memset(&h, 0, sizeof h);
        h.magic = K10_PIC_MAGIC;
        h.lines = g.m.lines;
        h.got = g.out;
        h.seq = g.seq;
        g.A->k10_aprs(APP_K10_TIME, t, 8);
        h.utc = t[0];
        h.freq = g.A->rx_freq();
        g.A->asset_read((uint16_t)(T_NAMES + g.rxMode * T_NAMES_STRIDE), h.mode, sizeof h.mode);
        pic(APP_K10_PIC_WRITE, g.dst, 0, &h, sizeof h);
        g.sel = g.dst;
    }
    g.dst = NONE;
}

static void select(bool next) {
    k10_pic_hdr_t h;
    int32_t want = -1;                 /* -1: the logo, before the first and after the last */
    for (int32_t s = 0; (s = g.A->k10_pic(APP_K10_PIC_NEXT, (uint32_t)s, NULL, 0)) >= 0; s++) {
        if (!picHdr((uint8_t)s, &h)) continue;
        if (next) { if (g.sel == NONE || s > g.sel) { want = s; break; } }
        else if (g.sel == NONE || s < g.sel) want = s;
    }
    g.sel = want < 0 ? NONE : (uint8_t)want;
    g.image = 1;
    g.live = 0;
}

static void passKey(uint8_t key) {
    if (key == APP_KEY_UP || key == APP_KEY_DOWN) { g.lsel = satStep(g.A, g.lsel, key == APP_KEY_DOWN); return; }
    if (key == APP_KEY_MENU && g.lsel) g.want = g.pass == g.lsel + 1u ? 1u : (uint8_t)(g.lsel + 2u);    /* leaf 5: record + 1, 0 none */
    if (key == APP_KEY_MENU || key == APP_KEY_EXIT) { g.list = 0; g.image = 0; }
}

void uiKey(uint8_t key) {
    if (g.list) { passKey(key); return; }
    const bool back = g.fArm;
    if (key == APP_KEY_F) { g.fArm ^= 1u; return; }
    g.fArm = 0;
    if (key == APP_KEY_EXIT) { if (g.image) g.image = 0; else g.running = false; }
    else if (key == APP_KEY_MENU) g.redraw = 3;         /* the root loads the transmitter */
    else if (key == APP_KEY_UP || key == APP_KEY_DOWN) select(key == APP_KEY_DOWN);
    else if (key == APP_KEY_1) {
        if (back) g.txMode = (uint8_t)(g.txMode ? g.txMode - 1u : MODE_COUNT - 1u);
        else if (++g.txMode >= MODE_COUNT) g.txMode = 0;
        g.image = 0;
    }
    else if (key == APP_KEY_2) { g.bw ^= 1u; if (g.sel != NONE) g.live = 0; }
    else if (key == APP_KEY_3) { g.spk ^= 1u; g.A->audio_path(g.spk); }
    else if (key == APP_KEY_4) g.image ^= 1u;
    else if (key == APP_KEY_5) { g.list = 1; g.lsel = g.pass > 1u ? (uint8_t)(g.pass - 1u) : satStep(g.A, 0, true); return; }
    else return;
    const uint8_t c[4] = { g.bw, g.txMode, g.spk, g.sel };
    g.A->cfg_save(c, 4);
}
