/* Copyright 2023 Dual Tachyon
 * https://github.com/DualTachyon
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

/*
 * Freq Scan - the resident frequency counter / CTCSS-DCS detection screen
 * (App/app/scanner.c) as an overlay app, UV-K10 Pro only.
 *
 * Hold a transmitting radio close: the chip counts its frequency, three equal
 * results in a row are taken, then its CTCSS or DCS is looked for. The steps,
 * waits and limits are those of the resident screen.
 *
 * The launcher's message says what to do (APP_SCAN_*): count a frequency, look
 * for the tone on the current one, or the same for the menu, which takes the
 * tone back. From the Apps menu: count a frequency.
 *
 * Keys: MENU keep it: in the VFO, or in the memory chosen with the arrows or
 *       four digits when the radio is on a memory (or back to the menu);
 *       0 into the first free memory, * again, EXIT back or leave.
 */

#include <stdint.h>
#include <stdbool.h>
#include "../app_api.h"
#include "freqscan_assets.h"

#define REG_0D 0x0Du    /* frequency counter: bit 15 busy, 10..0 high part */
#define REG_0E 0x0Eu
#define REG_30 0x30u
#define REG_37 0x37u
#define REG_38 0x38u
#define REG_39 0x39u
#define REG_32 0x32u    /* counter: 0.2 s per result, bit 0 on */
#define REG_51 0x51u
#define REG_67 0x67u
#define REG_68 0x68u    /* CTCSS result */
#define REG_69 0x69u    /* CDCSS result, high and low 12 bits */
#define REG_6A 0x6Au
#define REG_32_ON      ((290u << 1) | 1u)
#define REG_32_OFF     (290u << 1)
#define REG_51_DETECT  0x0300u        /* as BK4819_SetScanFrequency */

#define STEP_MS        10u
#define WAIT_MS        210u           /* scan_delay_10ms */
#define VERIFY_MS      20u
#define TONE_LIMIT_MS  16500u         /* 33 half seconds */
#define SAME_HZ10      100            /* two counts are the same within 1 kHz */
#define VHF_LO         13700000u      /* BAND3 and BAND4 start, 10 Hz units */
#define VHF_HI         17400000u
#define NONE           0xFFu

enum { S_FREQ, S_FUND, S_HARM, S_TONE, S_DONE, S_FAIL, S_NOSAVE };
enum { P_NO, P_CHANNEL, P_SURE };     /* keeping it: not asked, which memory, "Save?" */
enum { CODE_OFF = 0, CODE_CTCSS = 1, CODE_DCS = 2 };
enum { STEP_2_5K = 0, STEP_6_25K = 2 };

static struct {
    const app_api_t *api;
    uint32_t freq;                    /* 10 Hz units */
    uint32_t due;                     /* ms: the next step */
    uint32_t tone0;                   /* ms: the tone search began */
    uint16_t fundRssi;
    uint32_t keyDue;                  /* ms: the held arrow repeats */
    uint16_t ch;                      /* the memory to keep it in */
    uint8_t  mode, state, hits, code, type, prevKey, prompt, digits;
    bool     found, running, dirty, blink;
} g;
#define A (g.api)

static void asset(uint16_t off, void *out, uint16_t n) { A->asset_read(off, out, n); }

/* v with n digits, leading zeros kept */
static char *digits(char *o, uint32_t v, uint8_t n)
{
    char *e = o + n;
    for (char *p = e; p != o; ) {
        const uint64_t qr = A->uidivmod(v, 10u);
        *--p = (char)('0' + (uint32_t)(qr >> 32));
        v = (uint32_t)qr;
    }
    return e;
}

/* frequency, matching antenna path, receiver on */
static void tune(uint32_t f)
{
    A->bk_write(REG_38, (uint16_t)f);
    A->bk_write(REG_39, (uint16_t)(f >> 16));
    A->radio_ctl(APP_RADIO_RX_PATH, f, 0);
    A->bk_write(REG_37, 0x9F1Fu);     /* as BK4819_RX_TurnOn */
    A->bk_write(REG_30, 0);
    A->bk_write(REG_30, 0xBFF1u);
}
static void after(uint16_t ms) { g.due = A->ticks_ms() + ms; }

static void toneTry(void)
{
    tune(g.freq);
    A->bk_write(REG_51, REG_51_DETECT);
    after(WAIT_MS);
}

static void toneStart(uint32_t f)
{
    g.freq = f;
    g.hits = 0;
    g.code = NONE;
    g.type = CODE_OFF;
    g.found = false;
    g.state = S_TONE;
    g.tone0 = A->ticks_ms();
    toneTry();
}

static void start(void)
{
    g.prompt = P_NO;
    A->bk_write(REG_32, REG_32_OFF);
    A->bk_write(REG_30, 0);
    if (g.mode != APP_SCAN_FREQ) {
        toneStart(A->rx_freq());
        return;
    }
    tune(A->rx_freq());               /* the VFO's antenna path stays */
    A->bk_write(REG_51, REG_51_DETECT);
    g.state = S_FREQ;
    g.freq = UINT32_MAX;
    g.hits = 0;
    g.found = false;
    g.type = CODE_OFF;
    A->bk_write(REG_32, REG_32_ON);
    after(WAIT_MS);
}

/* the second reading: the first may belong to the frequency before */
static uint16_t rssi(void)
{
    (void)A->bk_read(REG_67);
    return A->bk_read(REG_67) & 0x1FFu;
}

static void verify(uint8_t state, uint32_t f)
{
    g.state = state;
    tune(f);
    after(VERIFY_MS);
}

static void freqStep(void)
{
    const uint16_t hi = A->bk_read(REG_0D);
    if (hi & 0x8000u)
        return;
    const uint32_t f = (uint32_t)(hi & 0x7FFu) << 16 | A->bk_read(REG_0E);
    int32_t d = (int32_t)(f - g.freq);
    g.freq = f;
    if (d < 0)
        d = -d;
    g.hits = d < SAME_HZ10 ? (uint8_t)(g.hits + 1u) : 0u;
    A->bk_write(REG_32, REG_32_OFF);
    if (g.hits < 3u) {
        A->bk_write(REG_32, REG_32_ON);
        after(WAIT_MS);
    } else if (f >= 2u * VHF_LO && f < 2u * VHF_HI) {
        verify(S_FUND, f >> 1);       /* a VHF radio's second harmonic? */
    } else {
        toneStart(f);
    }
}

/* CTCSS_Options index nearest to t (0.1 Hz) within 5 Hz */
static uint8_t ctcssIndex(uint16_t t)
{
    uint16_t tab[CTCSS_COUNT];
    asset(CTCSS, tab, sizeof tab);
    uint8_t best = NONE;
    int32_t least = CTCSS_COUNT;
    for (uint8_t i = 0; i < CTCSS_COUNT; i++) {
        int32_t d = (int32_t)t - tab[i];
        if (d < 0)
            d = -d;
        if (d < least) {
            least = d;
            best = i;
        }
    }
    return best;
}

/* the 23 bit code word of a 9 bit DCS code, as DCS_GetGolayCodeWord */
static uint32_t golay(uint32_t code)
{
    uint32_t w = code + 0x800u, c = w;
    for (uint8_t i = 0; i < 12u; i++) {
        w <<= 1;
        if (w & 0x1000u)
            w ^= 0x08EAu;
    }
    return c | (w & 0x0FFEu) << 11;
}

/* index in the DCS table of a received word, at any rotation */
static uint8_t dcsIndex(uint32_t w)
{
    uint8_t low[DCS_COUNT];
    asset(DCS_LOW, low, sizeof low);
    for (uint8_t r = 0; r < 23u; r++) {
        if (((w >> 9) & 7u) == 4u && golay(w & 0x1FFu) == w)
            for (uint8_t i = 0; i < DCS_COUNT; i++)
                if ((low[i] | (i >= 64u ? 0x100u : 0u)) == (w & 0x1FFu))
                    return i;
        w = w >> 1 | (w & 1u) << 22;
    }
    return NONE;
}

static void toneStep(void)
{
    const uint16_t hi = A->bk_read(REG_69);
    if (!(hi & 0x8000u)) {
        const uint8_t c = dcsIndex((uint32_t)(hi & 0xFFFu) << 12 | (A->bk_read(REG_6A) & 0xFFFu));
        if (c != NONE) {
            g.code = c;
            g.type = CODE_DCS;
            g.found = true;
        }
    } else {
        const uint16_t lo = A->bk_read(REG_68);
        if (lo & 0x8000u)
            return;                   /* nothing yet */
        const uint8_t c = ctcssIndex((uint16_t)A->uidivmod((uint32_t)(lo & 0x1FFFu) * 4843u, 10000u));
        if (c != NONE) {
            if (c == g.code && g.type == CODE_CTCSS) {
                if (++g.hits >= 2u)
                    g.found = true;
            } else {
                g.hits = 0;
            }
            g.type = CODE_CTCSS;
            g.code = c;
        }
    }
    A->bk_write(REG_30, 0);
    if (g.found)
        g.state = S_DONE;
    else
        toneTry();
}

static void step(void)
{
    const uint32_t now = A->ticks_ms();
    const uint8_t was = g.state;
    if (was >= S_DONE || g.prompt)    /* asking where to keep it: the search waits */
        return;
    const bool b = (now >> 9) & 1u;   /* the title blinks while searching */
    if (b != g.blink) {
        g.blink = b;
        g.dirty = true;
    }
    if (was == S_TONE && now - g.tone0 >= TONE_LIMIT_MS) {
        g.state = g.mode == APP_SCAN_FREQ ? S_DONE : S_FAIL;
        g.dirty = true;
        return;
    }
    if ((int32_t)(now - g.due) < 0)
        return;
    switch (was) {
        case S_FREQ:
            freqStep();
            break;
        case S_FUND:
            g.fundRssi = rssi();
            verify(S_HARM, g.freq);
            break;
        case S_HARM: {
            const uint16_t h = rssi();
            toneStart(g.fundRssi >= h + 4u ? g.freq >> 1 : g.freq);
            break;
        }
        default:
            toneStep();
            break;
    }
    if (g.state != was)
        g.dirty = true;
}

/* to a multiple of the step; the nearer of 2.5 and 6.25 kHz. 2.5 on a tie */
static uint32_t rounded(uint8_t *stepSetting)
{
    const uint32_t f = g.freq;
    const uint32_t a = (uint32_t)A->uidivmod(f + 125u, 250u) * 250u;
    const uint32_t b = (uint32_t)A->uidivmod(f + 313u, 625u) * 625u;
    const uint32_t da = f > a ? f - a : a - f, db = f > b ? f - b : b - f;
    *stepSetting = da > db ? STEP_6_25K : STEP_2_5K;
    return da > db ? b : a;
}

/* nothing worth keeping yet: no frequency, or no tone where only it was asked */
static bool savable(void)
{
    return g.mode == APP_SCAN_FREQ ? g.state == S_TONE || g.state == S_DONE : g.state == S_DONE;
}

static bool used(uint16_t ch) { return A->mr(APP_MR_READ, ch, 0) >= 0; }

/* into memory ch, or into the VFO when ch is none */
static void save(uint16_t ch)
{
    app_beam_channel_t c, old;
    A->beam_get(&c);
    if (g.mode == APP_SCAN_FREQ) {
        c.rx_frequency = rounded(&c.step_setting);
        c.tx_offset_frequency = 0;
        c.tx_offset_direction = 0;
        c.frequency_reverse = 0;
        c.modulation = 0;             /* FM */
    }
    c.rx_codetype = c.tx_codetype = g.found ? g.type : CODE_OFF;
    c.rx_code = c.tx_code = g.found ? g.code : 0u;
    const bool keep = ch < APP_MR_COUNT && A->mr(APP_MR_READ_FULL, ch, &old) >= 0;
    for (uint8_t i = 0; i < sizeof c.name; i++)     /* a memory keeps its name and scan list */
        c.name[i] = keep ? old.name[i] : 0;
    c.scanlist = keep ? old.scanlist : 0;
    if (A->vfo_stage(&c) && (ch >= APP_MR_COUNT || A->k10_aprs(APP_K10_SAVE_CH, 0, ch)))
        g.running = false;
    else
        g.state = S_NOSAVE;           /* outside the receiver's range */
}

static void keyMenu(void)
{
    if (!savable())
        return;
    if (g.mode == APP_SCAN_MENU) {
        A->k10_aprs(APP_K10_SCAN_RESULT, 0, (uint16_t)(g.found ? g.type << 8 | g.code : 0));
        g.running = false;
    } else if (g.prompt == P_NO) {
        g.ch = (uint16_t)A->k10_aprs(APP_K10_SAVE_CH, 0, 0xFFFFu);
        g.digits = 0;
        g.prompt = g.ch < APP_MR_COUNT ? P_CHANNEL : P_SURE;
    } else if (g.prompt == P_CHANNEL) {
        if (!g.digits)
            g.prompt = P_SURE;
    } else {
        g.prompt = P_NO;
        save(g.ch);
    }
}

/* the first free memory, then as if chosen */
static void keyFree(void)
{
    if (!savable() || g.mode == APP_SCAN_MENU)
        return;
    for (uint16_t ch = 0; ch < APP_MR_COUNT; ch++)
        if (!used(ch)) {
            g.ch = ch;
            g.digits = 0;
            g.prompt = P_CHANNEL;
            return;
        }
}

static uint16_t gTyped;
static void keyDigit(uint8_t d)
{
    gTyped = (uint16_t)((g.digits ? gTyped * 10u : 0u) + d);
    if (++g.digits < 4u)
        return;
    g.digits = 0;
    if (gTyped >= 1u && gTyped <= APP_MR_COUNT)
        g.ch = (uint16_t)(gTyped - 1u);
}

static void keyArrow(int8_t dir)
{
    if (g.prompt != P_CHANNEL)
        return;
    g.digits = 0;
    g.ch = (uint16_t)(g.ch + dir) & (APP_MR_COUNT - 1u);
}
_Static_assert((APP_MR_COUNT & (APP_MR_COUNT - 1u)) == 0u, "the wrap-around masks");

static void line(const char *s, uint8_t at) { A->print_string(s, 2, 0, at, 8); }

static void draw(void)
{
    char s[32], *o;
    const bool search = g.state < S_DONE;
    A->display_clear();
    A->status_clear();
    asset(g.mode == APP_SCAN_FREQ ? T_TITLE : T_TITLE + T_TITLE_STRIDE, s, T_TITLE_STRIDE);
    A->print_inverse(s, 2, 0, true, true, 38);
    A->draw_battery();

    if (g.prompt == P_SURE) {
        asset(T_SURE, s, sizeof s);
        line(s, 0);
    } else if (g.prompt == P_CHANNEL) {
        asset(T_SAVE, s, sizeof s);
        o = s;
        while (*o) o++;
        if (g.digits) {
            o = digits(o, gTyped, g.digits);
            for (uint8_t i = g.digits; i < 4u; i++)
                *o++ = '-';
        } else {
            if (used(g.ch)) {
                *o++ = 'C';
                *o++ = 'H';
                *o++ = '-';
            }
            o = digits(o, g.ch + 1u, 4);
        }
        *o = 0;
        line(s, 0);
    } else if (!search || !g.blink) {
        const uint8_t t = g.state <= S_HARM ? 0u : (uint8_t)(g.state - S_TONE + 1u);
        asset((uint16_t)(T_STATE + t * T_STATE_STRIDE), s, T_STATE_STRIDE);
        line(s, 0);
    }

    if (g.state <= S_HARM) {
        asset(T_NOFREQ, s, sizeof s);
    } else {
        const uint64_t qr = A->uidivmod(g.freq, 100000u);
        o = A->append_u32(s, (uint32_t)qr);
        *o++ = '.';
        *digits(o, (uint32_t)(qr >> 32), 5) = 0;
    }
    line(s, 2);

    if (search || g.state == S_FAIL) {
        asset(T_NOTONE, s, sizeof s);
    } else if (!g.found) {
        asset(T_NONE, s, sizeof s);
    } else if (g.type == CODE_CTCSS) {
        uint16_t t;
        asset((uint16_t)(CTCSS + 2u * g.code), &t, sizeof t);
        const uint64_t qr = A->uidivmod(t, 10u);
        asset(T_CTCSS, s, sizeof s);
        o = s;
        while (*o) o++;
        o = A->append_u32(o, (uint32_t)qr);
        *o++ = '.';
        *digits(o, (uint32_t)(qr >> 32), 1) = 0;
    } else {
        uint8_t low;
        asset((uint16_t)(DCS_LOW + g.code), &low, 1);
        const uint16_t c = (uint16_t)(low | (g.code >= 64u ? 0x100u : 0u));
        asset(T_DCS, s, sizeof s);
        o = s;
        while (*o) o++;
        for (int8_t b = 6; b >= 0; b -= 3)
            *o++ = (char)('0' + ((c >> b) & 7u));
        *o++ = 'N';
        *o = 0;
    }
    line(s, 4);

    asset(g.prompt ? T_KEYS_SAVE : g.mode == APP_SCAN_MENU ? T_KEYS_MENU : T_KEYS, s, sizeof s);
    A->print_tiny(s, 4, 50, false, true);
    A->blit_status();
    A->blit_full();
}

static void keys(void)
{
    const uint8_t k = A->get_key();
    const int8_t dir = A->nav_dir(k);
    const uint32_t now = A->ticks_ms();
    if (k == g.prevKey) {
        if (!dir || (int32_t)(now - g.keyDue) < 0)
            return;
        g.keyDue = now + 60u;
    } else {
        g.keyDue = now + 500u;
    }
    g.prevKey = k;
    if (k == APP_KEY_INVALID)
        return;
    if (dir)
        keyArrow(dir);
    else if (k == APP_KEY_EXIT) {
        if (g.digits)
            g.digits--, gTyped = (uint16_t)A->uidivmod(gTyped, 10u);
        else if (g.prompt)
            g.prompt = P_NO;
        else
            g.running = false;
    } else if (k == APP_KEY_MENU)
        keyMenu();
    else if (k == APP_KEY_STAR)
        start();
    else if (k <= APP_KEY_9) {
        if (g.prompt == P_CHANNEL)
            keyDigit(k);
        else if (k == APP_KEY_0 && !g.prompt)
            keyFree();
    }
    g.dirty = true;
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api)
{
    uint8_t mode;
    g.api = api;
    g.mode = api->handoff_read(&mode, 1, 0) == 1 && mode <= APP_SCAN_MENU ? mode : APP_SCAN_FREQ;
    api->backlight_on();
    api->set_af(APP_AF_MUTE);
    api->audio_path(false);
    /* the key that opened the app is still down: not one of its keys */
    g.prevKey = api->get_key();
    start();
    g.running = g.dirty = true;
    uint8_t batt = 0;
    while (g.running) {
        step();
        if (g.dirty) {
            g.dirty = false;
            draw();
        }
        keys();
        if (!++batt)
            api->battery_sample();
        api->backlight_update();
        api->delay_ms(STEP_MS);
    }
    api->bk_write(REG_32, REG_32_OFF);
}
