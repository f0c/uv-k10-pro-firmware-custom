/* Leaf 1: the transmitter, after txStart() in leaf 2. The selected picture (320 x lines, YCbCr 4:2:0) in the
 * chosen mode, or the boot logo (128 x 64, 1 bit). The tones come from the BK4829
 * tone generator: REG_71 written at each change, timed to the cycle. The picture
 * is on the LCD, each row inverted once sent, during a sync, where EXIT is read. */
#include "sstv.h"

#include "tone.h"

void txSend(void) {
    const app_api_t *A = g.A;
    mode_t md;
    k10_pic_hdr_t h;
    h.lines = 0;
    A->asset_read((uint16_t)(MODES + g.txMode * MODE_SIZE), &md, MODE_SIZE);
    const bool color = g.sel != NONE && picHdr(g.sel, &h);
    uint8_t *w = g.w;
    unsigned loaded = 0xFFFFu;
    unsigned row = 0, racc = 0, inv = 0;
    for (unsigned per = 0; per < md.rx.periods; per++) {
        const uint8_t *p = page(row >> 3), m = (uint8_t)(1u << (row & 7u));
        unsigned y0 = 0;
        if (color) {
            const unsigned ln = (unsigned)((int32_t)(per * h.lines) / (int32_t)md.rx.periods);
            if (md.rx.lpp == 1u) y0 = (ln & 1u) * 320u;
            if (ln >> 1 != loaded) {
                loaded = ln >> 1;
                if (ln < h.got) pic(APP_K10_PIC_READ, g.sel, K10_PIC_DATA + loaded * K10_PIC_PAIR, w, K10_PIC_PAIR);
                else { memset(w, 0, 640); memset(w + 640, 128, 320); }
            }
        }
        for (unsigned s = 0; s < md.rx.nseg; s++) {
            const seg_t *sg = &md.seg[s];
            uint16_t code = sg->code;
            if (code < K_ALT) {
                if (code == K_RB) code = (per & 1u) ? K_CB : K_CR;
                if (!color) {
                    if (code >= K_CR) { tone(F1900, sg->dur); continue; }
                    for (unsigned x = 0; x < 128u; x++) tone((p[x] & m) ? F1500 : F2300, sg->dur >> 7);
                    continue;
                }
                static const int16_t KB[3] = { 0, -88, 454 }, KR[3] = { 359, -183, 0 };   /* R G B, x 256 */
                const uint32_t pc = (uint32_t)((int32_t)sg->dur / 320);
                const bool rgb = code >= K_R && code <= K_B;
                const int32_t kb = rgb ? KB[code - K_R] : 0, kr = rgb ? KR[code - K_R] : 0;
                const uint8_t *l = code == K_CR ? w + 800 : code == K_CB ? w + 640 : code == K_Y1 ? w + 320 : w + y0;
                for (unsigned x = 0; x < 320u; x++) {
                    int32_t v = l[code >= K_CR ? x >> 1 : x];
                    if (rgb) {
                        v += (kb * ((int32_t)w[640u + (x >> 1)] - 128) + kr * ((int32_t)w[800u + (x >> 1)] - 128) + 128) >> 8;
                        if (v < 0) v = 0; else if (v > 255) v = 255;
                    }
                    tone((uint16_t)(F1500 + (((uint32_t)v * 8291u + 128u) >> 8)), pc);
                }
                g.next += sg->dur - pc * 320u;
                continue;
            }
            if (code == K_ALT) code = (per & 1u) ? F2300 : F1500;      /* Robot 36's separator */
            tone(code, sg->dur);
            if (code == F1200) {       /* in the sync (4.8 ms at least) */
                if (inv < row) {
                    uint8_t *q = page(inv >> 3), k = (uint8_t)(1u << (inv & 7u));
                    for (unsigned x = 0; x < 128u; x++) q[x] ^= k;
                    A->blit_page((uint8_t)(inv >> 3));
                    inv++;
                }
                const uint8_t key = A->get_key();
                if (key == APP_KEY_EXIT) { g.status = ST_ABORT; g.prevKey = key; goto out; }
            }
        }
        racc += 64u;
        if (racc >= md.rx.periods) { racc -= md.rx.periods; row++; }
    }
out:
    while ((int32_t)(clkCyc() - g.next) < 0) {}
    A->tx_mute(true);
    A->tx_end();
    A->set_af(APP_AF_FM);
    A->audio_path(g.spk);
    g.image = 0;
    hunt();
}
