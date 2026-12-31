/* Leaf 2: the start of the app, and of a transmission. */
#include "sstv.h"
#include "tone.h"

void appStart(void) {
    const app_api_t *A = g.A;
    uint8_t c[4];
    memset(g.acc, 0, 256);
    g.prevKey = APP_KEY_INVALID;
    g.leadAt = -(1 << 20);
    g.sel = g.dst = NONE;
    g.sat->vfo = A->rx_freq(); g.sat->t = 0; g.sat->about[0] = 0; g.sat->fresh = g.sat->hi = 0; g.sat->hold = 0;
    memset(g.sat->sync, 0x80, sizeof g.sat->sync);    /* long ago */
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
