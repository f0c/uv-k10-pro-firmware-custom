/* Sat - working a satellite pass (UV-K10 Pro). The pass comes from the phone app's
 * satellite page (../sat_pass.h): times, frequencies, 24 points of the track. From
 * 30 s before AOS to 30 s after LOS, as the phone records, the receiver is heard on the downlink, squelch open, here
 * and on the phone, and PTT talks on the uplink. The Doppler comes
 * from the distances and the radio's clock: nothing has to come over Bluetooth during the
 * pass (the stock module stops taking commands when they meet the audio). A phone app that
 * tunes all the same (K10 BLE Plus up to 1.3.0) is left to it. Without an uplink PTT is locked, as it is outside a pass.
 *
 * The screen is the K1 APRS firmware's: a sky plot, north up and east to the
 * right, the horizon, 30 and 60 degrees; the track, thinned out where it is past,
 * and the satellite; around it name, mode, time to AOS / LOS, signal, azimuth,
 * elevation, distance, local time and both frequencies as tuned.
 *
 *   PTT  talk      3  speaker      1  squelch      EXIT  quit
 *   left / right   the passes taken along (../sat_list.h): MENU takes one, EXIT goes back
 *
 * Resident: the pass, the radio, the keys. Leaf 0 draws the sky,
 * leaf 2 the texts, leaf 1 the list. */
#include "sat.h"

sat_t g;
const app_api_t *A;

void *memset(void *d, int c, size_t n) { uint8_t *p = d; while (n--) *p++ = (uint8_t)c; return d; }
void *memcpy(void *d, const void *s, size_t n) { uint8_t *p = d; const uint8_t *q = s; while (n--) *p++ = *q++; return d; }
__attribute__((noinline)) uint64_t __aeabi_idivmod(int32_t n, int32_t d) { return A->idivmod(n, d); }
uint64_t __aeabi_idiv(int32_t n, int32_t d) __attribute__((alias("__aeabi_idivmod")));

/* ---- the pass ---- */
bool active(void) { return g.have && since() >= -EARLY && since() < len() + LATE; }
static void place(void) {
    int32_t t = since();
    if (t < 0) t = 0;
    if (t >= len()) t = len() - 1;
    const int32_t x = t * (int32_t)SEGS * 256 / len(), i = x >> 8, f = x & 255;
    const int32_t a = satSpeed(&g.p, i), b = satSpeed(&g.p, i + 1), v = mix(a, b, f);
    g.e = mix(g.p.p[i].e, g.p.p[i + 1].e, f);
    g.n = mix(g.p.p[i].n, g.p.p[i + 1].n, f);
    /* along the segment with the speeds at its ends: f s of 256 of len / SEGS s */
    g.km = g.p.p[i].km + (a + v) / 2 * f / 256 * len() / (int32_t)SEGS / 1000;
    g.v = v;
}
/* once a second: another pass from the phone (or while it is written) */
static void look(void) {
    /* the phone's own pass comes before one of the list */
    A->sys_storage_read(SAT_PASS_BASE, &g.q, sizeof g.q);
    const uint32_t sent = g.q.magic == SAT_PASS_MAGIC ? g.q.aos : 0;
    if (g.utc != g.first && sent && sent != g.sent) { g.src = 0; g.chosen = true; }     /* new: not the one found at the start */
    g.sent = sent;
    if (g.src) A->sys_storage_read(satAddr(g.src), &g.q, sizeof g.q);
    const uint8_t *a = (const uint8_t *)&g.p, *b = (const uint8_t *)&g.q;
    uint32_t i = 0;
    while (i < sizeof g.q && a[i] == b[i]) i++;
    if (i < sizeof g.q) {
        if (g.have && !g.src && g.q.magic == 0xFFFFFFFFu) g.running = false;     /* taken back on the phone */
        g.p = g.q;
        g.have = satOk(&g.p);
        g.tuned = false;
    }
    if (g.have) place();
}
/* The one that runs, else the next. A later one, such as a pass the phone armed for tomorrow and left
 * here, does not stand in the way of it; one chosen by hand does, until it is over. */
static void next(void) {
    if (!g.utc || (g.have && g.utc < g.p.los + SAT_LATE && (g.chosen || since() >= -NEAR)) || !A->leaf_load(LEAF_LIST)) return;
    g.chosen = false;
    const uint8_t i = listNext();
    if (i == 0xFFu || i == g.src) return;
    g.src = i;
    look();
}

/* ---- radio ---- */
bool uplink(void) { return A->tx_freq() != A->rx_freq(); }      /* as tuned: maybe another transponder, by the phone */
static void audio(void) {
    const bool on = g.spk && active() && (!g.sql || g.open);
    if (on != g.audio) { g.audio = on; A->audio_path(on); }
}
static void tune(void) {
    const uint8_t act = active();                    /* heard, here and by the phone, only then */
    if (act != g.act) { g.act = act; g.tuned = false; }
    if (g.tuned && g.tune == g.utc) return;
    g.tune = g.utc;
    const uint32_t d = g.p.down + (act ? (uint32_t)-satDoppler(g.p.down, g.v) : 0u), u = g.p.up ? g.p.up + (act ? (uint32_t)satDoppler(g.p.up, g.v) : 0u) : d;
    if (!g.tuned || d != g.down) {
        const app_k10_tune_t k = { d * 10u, u * 10u, g.p.r, 0u, act };
        g.tuned = A->k10_tune(&k);
        g.down = d;
    }
    if ((A->bk_read(0x47) >> 8 & 15u) != APP_AF_FM)  /* the phone's tuning may have set the receiver up anew */
        A->set_af(APP_AF_FM);
    g.audio = 2;                                     /* neither: set it whatever it was */
    audio();
}
static void clock(void) {
    uint32_t t[2];
    A->k10_aprs(APP_K10_TIME, t, 8);
    g.utc = t[0];
    g.zone = (int32_t)t[1];
}

void draw(bool tx) {
    if (A->leaf_load(LEAF_PLOT)) drawPlot();
    if (A->leaf_load(LEAF_TEXT)) drawText(tx);
}

/* ---- transmitter ---- */
static void talk(void) {
    const uint8_t why = !active() ? 1u : !g.tuned ? 2u : !uplink() ? 3u : A->tx_state() ? (uint8_t)(3u + A->tx_state()) : 0u;
    if (why) { g.why = (uint8_t)(why - 1u); g.denied = g.utc + 3u; return; }
    A->audio_path(false);
    A->tx_set_params();                              /* carrier, microphone, CTCSS */
    const uint32_t start = A->ticks_ms(), f0 = A->tx_freq(), base = f0 - (uint32_t)satDoppler(f0, g.v);
    uint32_t drawn = 0;
    uint8_t up = 0;
    while (up < 3u && A->ticks_ms() - start < TX_MAX_MS) {
        A->delay_ms(10);
        up = A->get_key() == APP_KEY_PTT ? 0u : (uint8_t)(up + 1u);
        clock();
        if (g.utc == drawn) continue;
        drawn = g.utc;                               /* the uplink's Doppler, once a second */
        place();
        const uint32_t f = base + (uint32_t)satDoppler(base, g.v);
        A->bk_write(0x38, (uint16_t)f);
        A->bk_write(0x39, (uint16_t)(f >> 16));
        const uint16_t r = A->bk_read(0x30);         /* a new VCO calibration takes it */
        A->bk_write(0x30, r & 0x7FFFu);
        A->bk_write(0x30, r);
        draw(true);
    }
    A->tx_end();                                     /* back to the VFO's receiver */
    g.tuned = false;
}

static void keys(void) {
    const uint8_t k = A->get_key();
    if (k == g.prevKey) return;
    g.prevKey = k;
    if (k == APP_KEY_INVALID) return;
    A->backlight_on();
    if (k == APP_KEY_UP || k == APP_KEY_DOWN || (g.list && (k == APP_KEY_MENU || k == APP_KEY_EXIT))) {
        if (A->leaf_load(LEAF_LIST) && listKey(k)) { g.chosen = true; look(); }
        return;
    }
    g.list = 0;
    if (k == APP_KEY_EXIT) g.running = false;
    else if (k == APP_KEY_PTT) talk();
    else if (k == APP_KEY_3) g.spk ^= 1u;
    else if (k == APP_KEY_1) g.sql ^= 1u;
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api) {
    A = api;
    uint32_t shown = 0, seen = 0;
    g.spk = 1;
    g.prevKey = APP_KEY_INVALID;
    g.running = true;
    const app_k10_tune_t hello = { 0 };
    api->k10_tune(&hello);                           /* the phone may work with the radio */
    api->backlight_on();
    while (g.running) {
        clock();
        if (g.utc != seen) { seen = g.utc; if (!g.first) g.first = seen; look(); if (!(seen & 7u) || !shown) next(); }
        if (g.have && g.utc) tune();
        const bool open = (api->bk_read(0x0C) & 2u) != 0;
        g.open = open;
        audio();
        if (g.utc != shown || g.prevKey != APP_KEY_INVALID || !shown) {
            shown = g.utc ? g.utc : 1u;
            api->battery_sample();
            if (!g.list) draw(false);
            else if (api->leaf_load(LEAF_LIST)) listDraw();
        }
        keys();
        api->delay_ms(5);                            /* get_key sends the audio to the phone, a frame every 40 ms */
        api->backlight_update();
    }
    api->audio_path(false);
    api->set_af(APP_AF_MUTE);
}
