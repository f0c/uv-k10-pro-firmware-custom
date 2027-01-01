/* Copyright 2026 Armel F4HWN
 * https://github.com/armel
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *     Unless required by applicable law or agreed to in writing, software
 *     distributed under the License is distributed on an "AS IS" BASIS,
 *     WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *     See the License for the specific language governing permissions and
 *     limitations under the License.
 */
/* SSTV, the resident root: the receiver. UV-K10 Pro version: pictures are decoded
 * in colour, 320 pixels a line, and written to a picture container of the app
 * pool (../k10_pic.h) while they come in. After Armel F4HWN's SSTV app; the
 * receiver is tested by test/emu.py.
 *
 * The receiver audio is sampled at 9.6 kHz. Band-pass, then the ratio of the sums
 * p = y1 (y0 + y2) and q = y1^2 is 2 cos w for a tone of angular step w, whatever
 * its level: smoothed, it flags the VIS leader, the sync and the VIS bits; summed
 * over a pixel, it gives its value. Each period starts at its sync end, searched
 * +-10 ms around the prediction; the period follows the sender's clock.
 *
 * Between a period's last scan and the end of its sync (5.4 ms in Martin) the
 * line is converted, written to the flash and shown: g.w holds one line pair as
 * it is stored. The sector the next pair needs is erased meanwhile: the erase
 * runs on its own while the samples go on. */
#include "sstv.h"

#define CYC_PER_SAMPLE 5000u           /* 48 MHz / 9600 Hz */
#define HOUSE_EVERY    480u            /* samples between key/screen slots (50 ms) */
#define BUSY_MAX       60u             /* serve them anyway after 60 busy slots (3 s) */
#define REFRESH_MS     2000u           /* the frequency of a pass moves */
#define BP_B0       21424
#define BP_A1     (-10714)
#define BP_A2       5673
#define LEAD_MIN    384                /* leader run: 40 ms */
#define BUSY_LEAD   96
#define VIS_RUN     192                /* start bit run: 20 ms */
#define VIS_BIT     288                /* 30 ms */
#define SYNC_MIN    35                 /* a run that may be a sync: MODES has no shorter one but Martin's */
#define SYNC_WIN    96                 /* +-10 ms around the prediction */
#define MISS_MAX    20u                /* periods without a sync: lost */
#define RELOCK      3u                 /* periods without a sync: take one anywhere */
#define SECTOR      4096u

sstv_t g;

/* ---- freestanding helpers: GCC may turn loops into calls ---- */
void *memset(void *d, int c, size_t n) { uint8_t *p = d; while (n--) *p++ = (uint8_t)c; return d; }
void *memcpy(void *d, const void *s, size_t n) {
    uint8_t *p = d; const uint8_t *q = s; while (n--) *p++ = *q++; return d;
}
__attribute__((noinline)) uint64_t __aeabi_idivmod(int32_t n, int32_t d) { return g.A->idivmod(n, d); }
uint64_t __aeabi_idiv(int32_t n, int32_t d) __attribute__((alias("__aeabi_idivmod")));

/* ---- shared with the leaves ---- */
uint32_t clkCyc(void) { return g.A->cycles_48mhz(); }
void hunt(void) { g.st = H_HUNT; g.mid = 0; g.lead = 0; g.srun = 0; }
uint8_t *page(unsigned pg) { return pg ? g.A->fb[pg - 1u] : g.A->status_line; }
void toLcd(void) {
    memcpy(g.A->status_line, g.img, 128);
    memcpy(g.A->fb[0], g.img + 128, 896);
}
int32_t pic(uint8_t op, uint8_t slot, uint32_t off, void *buf, uint16_t n) {
    return g.A->k10_pic(op, K10_PIC_AT(slot, off), buf, n);
}
bool picHdr(uint8_t slot, k10_pic_hdr_t *h) {
    return pic(APP_K10_PIC_READ, slot, 0, h, sizeof *h) == 0 && h->magic == K10_PIC_MAGIC;
}
/* LCD row r from g.acc, each the sum of `scale` values 0..255: 1 = dark */
void putRow(uint8_t r, unsigned scale) {
    static const uint8_t BAYER[16] = { 0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5 };
    uint8_t *p = g.img + (r >> 3) * 128u;
    const uint8_t m = (uint8_t)(1u << (r & 7u)), *b = BAYER + (r & 3u) * 4u;
    for (unsigned x = 0; x < 128u; x++) {
        const unsigned t = g.bw ? 128u : b[x & 3u] * 16u + 8u;
        if (g.acc[x] < t * scale) p[x] |= m; else p[x] &= (uint8_t)~m;
        g.acc[x] = 0;
    }
}

/* ---- the picture being received ---- */
/* erase on to the sector holding byte `end`; only the last one runs on its own */
static void eraseTo(uint32_t end) {
    while (g.erased != (uint8_t)(end / SECTOR) && (g.erased == NONE || g.erased < end / SECTOR)) {
        g.erased++;                    /* NONE + 1 = 0 */
        pic(APP_K10_PIC_ERASE, g.dst, g.erased * SECTOR, NULL, 0);
    }
}
static void put(unsigned at, unsigned n) {      /* g.w[at..at + n) into its pair */
    const uint32_t off = K10_PIC_DATA + (uint32_t)(g.out >> 1) * K10_PIC_PAIR + at;
    if (g.dst == NONE) return;
    eraseTo(off + n - 1u);
    pic(APP_K10_PIC_WRITE, g.dst, off, g.w + at, (uint16_t)n);
}
/* G B R in g.w (320 each) -> Y at 0, Cb at 640, Cr at 800 */
static void rgb(void) {
    uint8_t *w = g.w;
    for (unsigned x = 0; x < 320u; x += 2u) {
        int32_t cb = 0, cr = 0;
        for (unsigned k = 0; k < 2u; k++) {
            const int32_t gg = w[x + k], b = w[320u + x + k], r = w[640u + x + k];
            const int32_t y = (77 * r + 150 * gg + 29 * b + 128) >> 8;
            w[x + k] = (uint8_t)y;
            cb += b - y; cr += r - y;
        }
        cb = 128 + ((cb * 72 + 128) >> 8);        /* 0.564 / 2 */
        cr = 128 + ((cr * 91 + 128) >> 8);        /* 0.713 / 2 */
        w[640u + (x >> 1)] = (uint8_t)(cb < 0 ? 0 : cb > 255 ? 255 : cb);
        w[320u + (x >> 1)] = (uint8_t)(cr < 0 ? 0 : cr > 255 ? 255 : cr);
    }
    memcpy(w + 800, w + 320, 160);
}
/* one stored line (Y at y) into the LCD rows */
static void lcdLine(const uint8_t *y) {
    for (unsigned x = 0; x < 128u; x++) g.acc[x] = (uint16_t)(g.acc[x] + y[(x * 5u) >> 1]);
    g.cnt++;
    g.racc = (uint16_t)(g.racc + 64u);
    if (g.racc >= g.m.lines && g.row < 64u) {
        g.racc = (uint16_t)(g.racc - g.m.lines);
        putRow(g.row, g.cnt);
        g.dirty = (uint8_t)((g.row >> 3) + 1u);
        g.cnt = 0;
        g.row++;
    }
}
/* the period just received (its number is g.line - 1) */
static void store(void) {
    uint8_t *w = g.w;
    const uint8_t lay = g.m.layout;
    if (g.out >= g.m.lines) return;
    if (lay == L_PD2) {
        put(0, 960);
        lcdLine(w); lcdLine(w + 320);
        g.out += 2;
    } else {
        if (lay == L_PD1) {
            if (g.m.periods > 256u && (g.line % 5u) == 0) return;      /* 308 -> 246 lines */
            for (unsigned x = 0; x < 320u; x++) w[x] = (uint8_t)((w[x] + w[320u + x] + 1u) >> 1);
        } else if (lay == L_RGB) rgb();
        lcdLine(w);
        if (!(g.out & 1u)) {           /* the even line: its chroma waits for the odd one */
            if (lay != L_R36) memcpy(g.hold, w + 640, 320);
            put(0, 320);
        } else {
            if (lay != L_R36)
                for (unsigned x = 0; x < 320u; x++) w[640u + x] = (uint8_t)((w[640u + x] + g.hold[x] + 1u) >> 1);
            memcpy(w + 320, w, 320);
            put(320, 640);
        }
        g.out++;
    }
    if (g.dst != NONE && !(g.out & 1u) && g.out < g.m.lines)   /* for the next pair */
        eraseTo(K10_PIC_DATA + (uint32_t)((g.out >> 1) + 1u) * K10_PIC_PAIR - 1u);
}

/* ---- receiver ---- */
static void scanStart(void) {
    const scan_t *s = &g.m.scan[g.sc];
    const int32_t e = g.per - g.m.per0;          /* |e| <= per0 / 16: no overflow */
    g.ys = g.c + s->off + s->off * e / g.m.per0;
    g.step = s->step - s->step * e / g.m.per0;
    g.px = 0;
    g.sp = g.sq = 0;
}
void restart(void) { g.sc = 0; scanStart(); }
/* 0..255 of a pixel: 1500 Hz 0, 2300 Hz 255 (R = 512 cos w, within 1 of linear) */
static uint8_t level(int32_t sp, int32_t sq) {
    while (sq >= (1 << 22)) { sp >>= 1; sq >>= 1; }
    const int32_t r = sp * 256 / sq;
    if ((uint32_t)(r + 100) > 500u) return r > 0 ? 0 : 255;
    const int32_t v = (72886 - 230 * r - ((47 * r * r) >> 9)) >> 8;
    return (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v);
}
static void endPicture(uint8_t st) { g.status = st; hunt(); g.redraw = 2; }
static void endLine(void) {
    if (!g.found && ++g.miss > MISS_MAX) { endPicture(ST_LOST); return; }
    ++g.line;
    g.lineDone = 1;                    /* store(), keys and screen before the sync ends */
    if (g.line >= g.m.periods) { endPicture(ST_OK); return; }
    g.c = g.pred = g.c + (g.per >> 4);
    g.prevFound = g.found;
    g.found = 0;
    restart();
}
static void sample(int32_t adc) {
    /* where each scan goes in g.w; Robot 36's chroma by the parity of its period */
    static const uint16_t DST[8] = { 0, 320, 640, 0, 320, 800, 640, 800 };
    int32_t x = adc - 2048;
    int32_t y = (BP_B0 * (x - g.x2) - BP_A1 * g.y1 - BP_A2 * g.y2) >> 14;
    int32_t y1 = g.y1;
    int32_t p = y1 * (y + g.y2), q = y1 * y1;
    g.x2 = g.x1; g.x1 = x; g.y2 = y1; g.y1 = y;
    int32_t P = g.P += (p - g.P) >> 3;
    int32_t Q = g.Q += (q - g.Q) >> 3;
    bool sync = 4 * P > 5 * Q;         /* below ~1360 Hz */
    int32_t n = g.n;

    if (g.st == H_HUNT) {
        if (2 * P > Q && 4 * P < 3 * Q) {          /* leader, ~1800-2020 Hz */
            if (++g.lead >= LEAD_MIN) g.leadAt = n;
        } else g.lead = 0;
        if (!sync) {
            if (g.srun >= SYNC_MIN) {              /* a line of a picture whose start was missed? leaf 6 */
                sat_t *s = g.sat;
                s->sync[s->hi++ % SYNCS] = n;
                s->fresh = 1;
            }
            g.srun = 0;
        }
        /* start bit: 20 ms below 1360 Hz, begun right after a leader */
        else if (++g.srun == VIS_RUN && n - VIS_RUN - g.leadAt < 48) {
            g.t0 = n - (VIS_RUN - 1);
            g.bit = g.code = g.votes = 0;
            g.st = H_VIS;
        }
        return;
    }
    if (g.st == H_VIS) {
        /* bit i: [t0 + 288 (i + 1), +288), votes below ~1210 Hz in its middle 20 ms */
        int32_t k = n - g.t0 - VIS_BIT * (g.bit + 1);
        if (k >= 48 && k < 240 && 32 * P > 45 * Q) g.votes++;
        if (k == 240) {
            if (g.votes > 96u) g.code |= (uint8_t)(1u << g.bit);
            g.votes = 0;
            if (++g.bit == 8u) {       /* the VIS byte (parity included) picks the mode */
                hunt();                /* the stop bit's 30 ms cover the leaf */
                if (g.A->leaf_load(LEAF_RX) && rxStart()) restart();
            }
        }
        return;
    }
    /* The sync end (1200 -> 1500 Hz) within +-10 ms of the prediction (re)starts
     * the period: the scans never read as a sync. */
    if (sync) g.srun++;
    else if (g.srun) {
        int32_t ln = g.srun;
        g.srun = 0;
        if (ln < g.m.syncMin) goto scan;
        /* a sender with a fast clock: the next sync ends before this period's
         * last scan is over, or it ran on the prediction: cut short here */
        int32_t e = n - (g.c + (g.per >> 4));
        if (e >= -SYNC_WIN && e <= SYNC_WIN) {
            endLine();
            if (g.st != H_LINE) return;
        }
        int32_t err = n - g.pred;
        if (!g.found) {
            bool in = err >= -SYNC_WIN && err <= SYNC_WIN;
            if (in) {
                if (g.prevFound) {     /* the period, 1/8 of the error, +-6 % */
                    int32_t per = g.per + err * 2, p0 = g.m.per0, lim = p0 >> 4;
                    if (per > p0 + lim) per = p0 + lim;
                    if (per < p0 - lim) per = p0 - lim;
                    g.per = per;
                }
                g.found = 1;
                g.miss = 0;
                if (g.dst != NONE && !g.armed) {   /* a real picture: its first sector */
                    g.armed = 1;
                    eraseTo(0);
                }
            }
            /* lock lost: after RELOCK periods on the prediction a sync anywhere
             * restarts the period (only one in the window clears miss) */
            if (in || g.miss >= RELOCK) {
                g.c = n;
                restart();
                return;
            }
        }
    }
scan:;
    int32_t d = n - g.ys;
    if (d < 0) {
        if (g.m.layout == L_R36 && (uint32_t)(d + 52) < 34u) { g.sp += p; g.sq += q; }     /* its separator: into the first pixel, read by leaf 6 */
        return;
    }
    unsigned k = (unsigned)((d * g.step) >> 16);
    if (k != g.px) {
        const uint8_t kind = g.m.scan[g.sc].kind;
        unsigned at = DST[kind];
        if (kind == K_RB && (g.line & 1u)) at = 640;
        g.w[at + g.px] = level(g.sp, g.sq);
        g.sp = g.sq = 0;
        g.px = (uint16_t)k;
        if (k >= (kind >= K_CR ? 160u : 320u)) {
            if (++g.sc >= g.m.nscan) endLine(); else scanStart();
            return;
        }
    }
    g.sp += p;
    g.sq += q;
}

/* ---- a satellite pass: the frequency follows the Doppler worked out by leaf 5 ---- */
static void track(void) {
    const app_api_t *A = g.A;
    sat_t *s = g.sat;
    const uint32_t t = A->ticks_ms();
    if (!g.pass || t - s->t < 250u) return;
    s->t = t;
    int32_t x = (int32_t)(t - s->at);
    const int32_t seg = (int32_t)s->seg;
    const int16_t *d = s->dop;
    if (x < 0) x = 0;
    while (x > seg && d < s->dop + 22) { x -= seg; d++; }
    if (x > seg) x = seg;
    const uint32_t f = s->down + (uint32_t)(d[0] + (d[1] - d[0]) * (x >> 4) / (seg >> 4));
    if (f == s->f) return;
    s->f = f;
    A->bk_write(0x38, (uint16_t)f);
    A->bk_write(0x39, (uint16_t)(f >> 16));
    const uint16_t r = A->bk_read(0x30);       /* a new VCO calibration takes it */
    A->bk_write(0x30, r & 0x7FFFu);
    A->bk_write(0x30, r);
}

/* ---- keys and screen ---- */
static void keys(void) {
    uint8_t key = g.A->get_key();
    if (key == APP_KEY_PTT) key = APP_KEY_INVALID;     /* reject UART-coupled PTT pulses */
    if (key == APP_KEY_INVALID || key == g.prevKey) { g.prevKey = key; return; }
    g.prevKey = key;
    g.A->backlight_on();
    if (g.st == H_LINE) {              /* a picture comes in: no time for a leaf */
        if (key == APP_KEY_EXIT) endPicture(ST_RXABORT);
        else if (key == APP_KEY_2) g.bw ^= 1u;
        else if (key == APP_KEY_3) { g.spk ^= 1u; g.A->audio_path(g.spk); }
        return;
    }
    if (!g.A->leaf_load(LEAF_KEYS)) return;
    uiKey(key);
    if (g.redraw == 3u && g.A->leaf_load(LEAF_START) && txStart() && g.A->leaf_load(LEAF_TX)) txSend();
    if (g.want && g.A->leaf_load(LEAF_TAKE)) passTake((uint8_t)(g.want - 1u));
    g.want = 0;
    g.redraw = 1;
}
static void house(void) {
    const app_api_t *A = g.A;
    const bool rx = g.st == H_LINE;
    if ((g.lineDone || g.sat->fresh) && A->leaf_load(LEAF_RX) && rxLine()) store();     /* in a picture the leaf is there already */
    g.lineDone = 0;
    track();
    /* in a picture keys and LCD take turns: together they would hide a sync */
    if (!rx || (g.line & 1u)) keys();
    if (!g.running) return;
    if (rx) {
        if (!(g.line & 1u)) {          /* one page (1.5 ms): a new row, else one to clear */
            unsigned pg = 8u;
            if (g.dirty) pg = g.dirty - 1u;
            else if (g.clr < 8u) pg = g.clr++;
            if (pg < 8u) { memcpy(page(pg), g.img + pg * 128u, 128); A->blit_page((uint8_t)pg); }
            g.dirty = 0;
        }
        return;
    }
    A->backlight_update();
    const uint32_t t = A->ticks_ms();
    if (!g.image && t - g.tDraw >= REFRESH_MS) { g.redraw = 1; A->battery_sample(); }
    if (!g.redraw) return;
    if (g.redraw == 2u) {              /* a picture has ended: its header */
        if (A->leaf_load(LEAF_KEYS)) uiFinish();
        g.list = 0;
    }
    g.redraw = 0;
    g.tDraw = t;
    if (g.list) { if (A->leaf_load(LEAF_PASS)) passShow(); }
    else if (A->leaf_load(LEAF_UI)) uiShow();
}
static void listen(void) {
    uint16_t (*const adc)(void) = g.A->af_capture_sample;
    g.next = clkCyc();
    while (g.running) {
        while ((int32_t)(clkCyc() - g.next) < 0) {}
        g.next += CYC_PER_SAMPLE;
        g.n++;
        sample(adc());
        if (!g.lineDone) {             /* in a picture: after each period only */
            if (g.st == H_LINE) continue;
            if (++g.hc < HOUSE_EVERY) continue;
            g.hc = 0;
            if ((g.st == H_VIS || g.lead >= BUSY_LEAD || (g.srun && g.n - g.leadAt < VIS_RUN + 48))
                && ++g.busyFor < BUSY_MAX) continue;
            g.busyFor = 0;
        }
        house();
        while ((int32_t)(clkCyc() - g.next) >= 0) { g.next += CYC_PER_SAMPLE; g.n++; }   /* the slots it took */
    }
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api) {
    uint8_t img[1024], w[K10_PIC_PAIR], hold[320];     /* on the stack */
    uint16_t acc[128];
    sat_t sat;
    g.A = api;
    g.sat = &sat;
    g.img = img; g.w = w; g.hold = hold; g.acc = acc;
    if (!api->leaf_load(LEAF_START)) return;
    appStart();
    if (api->leaf_load(LEAF_TAKE)) passStart();
    listen();
    api->af_capture_close();
    api->set_af(APP_AF_MUTE);
    api->audio_path(false);
}
