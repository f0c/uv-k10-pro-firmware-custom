/* Leaf 5: a satellite pass of the list (../sat_list.h) is taken. SSTV tunes through it by
 * itself: here the Doppler at the points of the pass is worked out, the root only follows
 * it (track() in sstv_app.c), between two lines of a picture. */
#define SAT_LIST_NEXT
#include "sstv.h"
#include "../sat_list.h"

static void clock(uint32_t *t) { t[0] = t[1] = 0; g.A->k10_aprs(APP_K10_TIME, t, 8); }

void passTake(uint8_t i) {
    if (!i) {                          /* the VFO's frequency again, as the app started */
        g.pass = 0; g.sat->about[0] = 0;
        const app_k10_tune_t k = { g.sat->vfo * 10u, g.sat->vfo * 10u, 0u, 0u, 0u };
        g.A->k10_tune(&k); g.A->set_af(APP_AF_FM); g.A->audio_path(g.spk);
        return;
    }
    i--;
    const app_api_t *A = g.A;
    sat_pass_t p;
    uint32_t t[2];
    clock(t);
    A->sys_storage_read(satAddr(i), &p, sizeof p);
    if (!t[0] || !satOk(&p) || p.los + SAT_LATE <= t[0]) {            /* said on the screen; one followed goes on */
        if (!g.pass) memcpy(g.sat->about, t[0] ? "PASS IS OVER" : "NO CLOCK SET", 13);
        return;
    }
    const app_k10_tune_t k = { p.down * 10u, p.down * 10u, 0u, 0u, 0u };
    if (!A->k10_tune(&k)) return;                    /* receive only; undone when the app ends */
    A->set_af(APP_AF_FM);
    g.spk = 1;                                       /* a pass is heard, however SSTV was left; 3 mutes it */
    A->audio_path(true);
    for (unsigned n = 0; n < SAT_PASS_POINTS; n++)
        g.sat->dop[n] = (int16_t)-satDoppler(p.down, satSpeed(&p, (int32_t)n));
    g.sat->down = p.down;
    g.sat->f = 0;
    g.sat->seg = (uint32_t)((int32_t)((p.los - p.aos) * 1000u) / (int32_t)SAT_SEGS);
    g.sat->at = A->ticks_ms() + (p.aos - t[0]) * 1000u;
    /* "SONATE-2 AOS 18:05" */
    char *o = g.sat->about;
    for (unsigned n = 0; n < 8u && p.name[n]; n++) *o++ = p.name[n];
    const int32_t h = (int32_t)(p.aos + t[1]) % 86400;
    *o++ = ' '; *o++ = 'A'; *o++ = 'O'; *o++ = 'S'; *o++ = ' ';
    o = sat2(o, h / 3600); *o++ = ':';
    o = sat2(o, h / 60 % 60);
    *o = 0;
    g.pass = (uint8_t)(i + 1u);
}
/* a pass with pictures that runs, or begins within the hour */
void passStart(void) {
    uint32_t t[2];
    clock(t);
    if (!t[0]) return;
    const uint8_t i = satNext(g.A, t[0], 3600u, SAT_PASS_SSTV);
    if (i != 0xFFu) passTake((uint8_t)(i + 1u));
}
