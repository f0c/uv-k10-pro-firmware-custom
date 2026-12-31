/* Leaf 2: the start of the app, and of a reception once its VIS is in. */
#include "sstv.h"
#include "tone.h"
#define RELOCK 3u                      /* as sstv_app.c */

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

void appStart(void) {
    const app_api_t *A = g.A;
    uint8_t c[4];
    memset(g.acc, 0, 256);
    g.prevKey = APP_KEY_INVALID;
    g.leadAt = -(1 << 20);
    g.sel = g.dst = NONE;
    g.sat->vfo = A->rx_freq(); g.sat->t = 0; g.sat->about[0] = 0;
    A->af_capture_open();
    A->backlight_on();
    A->cfg_load(c, 4);               /* rendering, TX mode, speaker, picture; erased: 0xFF */
    g.bw = c[0] == 1u;
    if (c[1] < MODE_COUNT) g.txMode = c[1];
    g.spk = c[2] == 1u;
    k10_pic_hdr_t h;
    if (c[3] != NONE && picHdr(c[3], &h)) g.sel = c[3];
    A->audio_path(g.spk);
    A->set_af(APP_AF_FM);
    A->delay_ms(50);
    g.running = true;
    g.redraw = 1;
}

/* A transmission begins: the picture on the LCD, the carrier, the VIS. Leaf 1 goes on
 * while the last tone lasts (30 ms). */
bool txStart(void) {
    const app_api_t *A = g.A;
    mode_t md;
    if (A->tx_state()) { g.status = ST_DENIED; g.image = 0; return false; }
    A->asset_read((uint16_t)(MODES + g.txMode * MODE_SIZE), &md, MODE_SIZE);
    toLcd();                           /* rendered by the UI leaf */
    A->blit_status();
    A->blit_full();
    A->tx_set_params();
    A->bk_write(REG_51, 0);            /* no CTCSS/DCS under the picture */
    A->tx_tone(1900);
    g.f = F1900;
    g.next = clkCyc();
    tone(F1900, MS(LEAD_IN + 300u)); tone(F1200, MS(10)); tone(F1900, MS(300)); tone(F1200, MS(30));
    for (unsigned i = 0; i < 8u; i++) tone(((md.rx.vis >> i) & 1u) ? F1100 : F1300, MS(30));
    tone(F1200, MS(30));
    if (md.pre) tone(F1200, md.pre);
    g.status = ST_SENT;
    return true;
}
