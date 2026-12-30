#ifndef APPS_SAT_LIST_H
#define APPS_SAT_LIST_H

/* The passes taken along: up to eight, sent ahead by the phone (K10 BLE Plus 2.0, "Passes on
 * the radio"; tools/k10_sat.py list) for days without it. One record of SAT_PASS_BYTES each,
 * as the single pass at SAT_PASS_BASE (sat_pass.h: magic, then the data of 0x07D4), in the
 * order of their start, at SAT_LIST_BASE. The phone writes them with 0x02C5; unused ones are
 * erased. Sat and SSTV choose from them; the phone's single pass counts as record 0. */
#include "app_api.h"
#include "sat_pass.h"
#define SAT_LIST_BASE  0x00321000u
#define SAT_LIST_MAX   8u
#define SAT_PASS_SSTV  0x10u           /* flags: it sends pictures */
#define SAT_LATE       30u             /* s after LOS it is over */
#define SAT_SEGS       (SAT_PASS_POINTS - 1u)

typedef struct {                       /* sat_pass.h */
    uint32_t magic;
    uint8_t  flags, n; uint16_t r;     /* r: CTCSS */
    uint32_t aos, los, down, up;       /* 10 Hz */
    char     name[8];
    struct { int8_t e, n; uint16_t km; } p[SAT_PASS_POINTS];
} sat_pass_t;
_Static_assert(sizeof(sat_pass_t) == SAT_PASS_BYTES, "sat_pass.h");

/* record i: 0 the phone's, 1..SAT_LIST_MAX the list; false: none there */
static inline uint32_t satAddr(uint8_t i) { return i ? SAT_LIST_BASE + (i - 1u) * SAT_PASS_BYTES : SAT_PASS_BASE; }
static inline bool satOk(const sat_pass_t *p) {
    const uint32_t len = p->los - p->aos;
    return p->magic == SAT_PASS_MAGIC && p->n == SAT_PASS_POINTS && len >= SAT_SEGS && len < 5400u;
}
/* m/s going away at a point: the distances before and after it */
__attribute__((unused)) static int32_t satSpeed(const sat_pass_t *p, int32_t i) {
    const int32_t len = (int32_t)(p->los - p->aos);
    if (i <= 0) return 2 * (p->p[1].km - p->p[0].km) * 1000 * (int32_t)SAT_SEGS / len - satSpeed(p, 1);
    if (i >= (int32_t)SAT_SEGS) return 2 * (p->p[SAT_SEGS].km - p->p[SAT_SEGS - 1u].km) * 1000 * (int32_t)SAT_SEGS / len - satSpeed(p, (int32_t)SAT_SEGS - 1);
    return (p->p[i + 1].km - p->p[i - 1].km) * 500 * (int32_t)SAT_SEGS / len;
}
static inline int32_t satDoppler(uint32_t f, int32_t v) { return (int32_t)f / 1000 * v / 299792; }     /* f signed: no unsigned division in the apps */

#if defined SAT_LIST_NEXT              /* each in one leaf of an app */
/* the pass to take: the one that runs, else the next; 0xFF: none starts before now + ahead */
static uint8_t satNext(const app_api_t *A, uint32_t now, uint32_t ahead, uint8_t flags) {
    uint8_t best = 0xFFu;
    uint32_t at = now + ahead;
    sat_pass_t p;
    for (uint8_t i = 0; i <= SAT_LIST_MAX; i++) {
        A->sys_storage_read(satAddr(i), &p, sizeof p);
        if (satOk(&p) && (p.flags & flags) == flags && p.los + SAT_LATE > now && p.aos < at) { at = p.aos; best = i; }
    }
    return best;
}
#endif
#if defined SAT_LIST_NEXT || defined SAT_LIST_UI
static char *sat2(char *o, int32_t v) { *o++ = (char)('0' + v / 10); *o++ = (char)('0' + v % 10); return o; }     /* signed: the apps divide with idivmod */
#endif
#ifdef SAT_LIST_UI
/* one line each: name, date and time, highest elevation, what it is; `used` is marked */
static void satListDraw(const app_api_t *A, uint8_t sel, uint8_t used, uint32_t now, int32_t zone, const char *none) {
    uint8_t y = 0;
    A->display_clear();
    for (uint8_t i = 1; i <= SAT_LIST_MAX; i++) {
        sat_pass_t p;
        char s[34], *o = s;
        A->sys_storage_read(satAddr(i), &p, sizeof p);
        if (!satOk(&p)) continue;
        for (unsigned k = 0; k < 32u; k++) s[k] = ' ';
        s[0] = i == sel ? '>' : ' ';
        s[1] = i == used ? '*' : ' ';
        for (unsigned k = 0; k < 8u && p.name[k]; k++) s[2u + k] = p.name[k];
        const int32_t t = (int32_t)p.aos + zone;
        int32_t d = t / 86400 - 11016, m = 0;          /* days from 2000-03-01 */
        d %= 1461;                                     /* 2001 to 2099: every fourth year is a leap year */
        d = d == 1460 ? 365 : d % 365;                 /* from the 1st of March */
        m = (5 * d + 2) / 153;
        o = sat2(s + 11, m < 10 ? m + 3 : m - 9); *o++ = '-';
        o = sat2(o, d - (153 * m + 2) / 5 + 1); o++;
        o = sat2(o, t / 3600 % 24); *o++ = ':';
        o = sat2(o, t / 60 % 60); o++;
        if (p.los + SAT_LATE <= now) { *o++ = 'O'; *o++ = 'V'; *o++ = 'E'; *o++ = 'R'; }
        else {
            int32_t near = 14400;
            for (unsigned k = 0; k < SAT_PASS_POINTS; k++) {
                const int32_t r = p.p[k].e * p.p[k].e + p.p[k].n * p.p[k].n;
                if (r < near) near = r;
            }
            int32_t r = 0;
            while ((r + 1) * (r + 1) <= near) r++;
            o = sat2(o, 90 - r * 3 / 4); o++;
            if (p.flags & SAT_PASS_SSTV) { *o++ = 'S'; *o++ = 'S'; *o++ = 'T'; *o++ = 'V'; }
        }
        *o = 0;
        A->print_tiny(s, 0, y, false, true);
        y = (uint8_t)(y + 7u);
    }
    if (!y) A->print_tiny(none, 8, 20, false, true);
}
#endif
#ifdef SAT_LIST_STEP
/* the next record there is from sel, up or down; sel itself when there is no other */
static uint8_t satStep(const app_api_t *A, uint8_t sel, bool down) {
    sat_pass_t p;
    for (uint8_t k = 0, i = sel; k < SAT_LIST_MAX; k++) {
        i = down ? (i >= SAT_LIST_MAX ? 1u : (uint8_t)(i + 1u)) : (i <= 1u ? SAT_LIST_MAX : (uint8_t)(i - 1u));
        A->sys_storage_read(satAddr(i), &p, sizeof p);
        if (satOk(&p)) return i;
    }
    return sel;
}
#endif
#endif
