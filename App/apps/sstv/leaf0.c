/* Leaf 0: the info screen and the picture view. */
#include "sstv.h"

static char *puts_(char *o, const char *s) { while (*s) *o++ = *s++; *o = 0; return o; }

/* the picture g.sel into g.img (nothing for the boot logo) */
void uiRender(void) {
    k10_pic_hdr_t h;
    uint8_t *y = g.w;
    memset(g.img, 0, 1024);
    if (g.sel == NONE) {
        g.A->sys_storage_read(0x011008u, g.img, 1024);      /* ui/welcome.c, LCD layout */
        return;
    }
    if (!picHdr(g.sel, &h)) return;
    for (uint8_t r = 0; r < 64u; r++) {
        const unsigned ln = (unsigned)((int32_t)(r * h.lines) >> 6);
        if (ln >= h.got) break;
        pic(APP_K10_PIC_READ, g.sel, K10_PIC_DATA + (ln >> 1) * K10_PIC_PAIR + (ln & 1u) * 320u, y, 320);
        for (unsigned x = 0; x < 128u; x++) {
            const unsigned i = (x * 5u) >> 1;
            g.acc[x] = (uint16_t)(y[i] + y[i + 1u]);
        }
        putRow(r, 2);
    }
}

static void name(uint8_t slot, char *o) {
    app_k10_pic_t c;
    if (g.A->k10_pic(APP_K10_PIC_NEXT, slot, &c, 0) == slot) { memcpy(o, c.name, 7); o[7] = 0; }
}
static void caps(const char *s, uint8_t x, uint8_t ln, bool status) {
    unsigned n = 0;
    while (s[n]) n++;
    if (x == NONE) x = (uint8_t)(125u - n * 4u);
    g.A->print_inverse(s, x, ln, status, true, (uint8_t)(x + n * 4u));
}

static void info(void) {
    const app_api_t *A = g.A;
    char s[UI_SIZE] __attribute__((aligned(4))), nm[T_NAMES_STRIDE], str[40], *o;
    k10_pic_hdr_t h;
    A->asset_read(0, s, UI_SIZE);
    A->display_clear();
    A->status_clear();
    caps(s + T_TITLE, 2, 0, true);
    if (g.status == ST_WAIT) caps(s + T_WAIT, 40, 0, true);
    if (g.spk) A->asset_read(BMP_SPK, A->status_line + 59, BMP_SPK_LEN);
    if (g.fArm) A->asset_read(BMP_F, A->status_line + 70, BMP_F_LEN);
    A->draw_battery();
    A->asset_read((uint16_t)(T_NAMES + g.txMode * T_NAMES_STRIDE), nm, T_NAMES_STRIDE);
    for (o = nm; *o; o++) if (*o >= 'a') *o = (char)(*o - 32);
    caps(nm, 2, 0, false);
    caps(g.bw ? s + T_1BIT : s + T_DITHER, NONE, 0, false);
    /* the picture MENU sends */
    if (g.sel == NONE) puts_(str, s + T_LOGO);
    else {
        name(g.sel, str);
        for (o = str; *o; o++) {}
        if (picHdr(g.sel, &h)) {
            *o++ = ' ';
            h.title[13] = 0; h.mode[11] = 0;
            puts_(o, h.title[0] && h.title[0] != (char)0xFF ? h.title : h.mode);
        }
    }
    A->print_bold(str, 0, 0, 1);
    /* the last thing that happened */
    o = str;
    if (g.status >= ST_RX && g.status <= ST_LOST) {
        A->asset_read((uint16_t)(T_NAMES + g.rxMode * T_NAMES_STRIDE), str, T_NAMES_STRIDE);
        while (*o) o++;
        *o++ = ' ';
    }
    A->asset_read((uint16_t)(T_ST + g.status * T_ST_STRIDE), o, T_ST_STRIDE);
    A->print_normal(str, 0, 0, 2);
    A->draw_frequency(g.pass && g.sat->f ? g.sat->f : A->rx_freq(), 0, 3);     /* in a pass as tuned, Doppler included */
    app_k10_pic_t c;
    int32_t i = 0;
    while ((i = A->k10_pic(APP_K10_PIC_NEXT, (uint32_t)i, &c, 0)) >= 0 && !c.rx) i++;
    A->print_tiny(i < 0 ? s + T_NOBOX : s + T_HELP, 1, 42, false, true);
    A->print_tiny(g.sat->about[0] ? g.sat->about : s + T_HELP2, 1, 49, false, true);
}

void uiShow(void) {
    if (g.image) {
        if (!g.live) uiRender();
        toLcd();
        if (!g.live && g.sel != NONE) { char s[8]; name(g.sel, s); caps(s, 2, 0, true); }
    } else info();
    g.A->blit_status();
    g.A->blit_full();
}
