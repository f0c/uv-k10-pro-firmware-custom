/* The way the radio has gone, and the waypoints (UV-K10 Pro). Recorded in the background
 * from the built-in receiver, on the radio's own screens and under every overlay app that
 * polls the keys, without a phone. The app NAV and the phone read the flash themselves
 * (App/apps/nav, K10Track.swift):
 *   0x331000  waypoints, 128 x 32 B: app_k10_wp_t. The phone writes the sector whole; the radio
 *             only fills free records and clears the state of a deleted one
 *   0x332000  the track, 14 sectors of 256 x 16 B: app_k10_pt_t, a ring. The record after the
 *             newest is always free
 * All writes go past the sector cache: an app's code may be in it.
 *
 * A point: 100 m on, or 15 m on after a turn of 25 degrees or a minute. Nothing while it stands.
 *
 * The smart beacon (interval SMART of the app APRS): every minute from 90 km/h on, in
 * proportion below, half an hour standing; a turn sends one, 15 s after the last at the earliest. */

#include <string.h>
#include "app/k10_track.h"
#include "app/k10_aprs.h"
#include "app/k10_gps.h"
#include "apps/app_api.h"
#include "driver/py25q16.h"
#include "functions.h"
#include "misc.h"
#include "scheduler.h"
#include "settings.h"

#define TK_SLOTS  (APP_K10_TRACK_SECTORS * 256u)

static app_k10_pt_t sLast;              /* the newest point; utc 0: none since power-on */
static uint32_t sSeen;                  /* time of the last fix */
static uint16_t sHead;                  /* the next point goes there */
static uint16_t sTurn, sSentTurn;       /* the course at the last point, at the last beacon */
static uint32_t sSent;                  /* tick of the last beacon */
static bool     sOn, sSave;             /* recording; the setting is to be written */

static uint32_t at(uint16_t slot) { return APP_K10_TRACK_BASE + slot * (uint32_t)sizeof(app_k10_pt_t); }

void K10_TRACK_Init(void)
{
    uint32_t t, before = 0xFFFFFFFFu;
    PY25Q16_ReadBuffer(at(TK_SLOTS - 1u), &before, 4);
    for (uint16_t i = 0; i < TK_SLOTS; i++) {
        PY25Q16_ReadBuffer(at(i), &t, 4);
        if (before != 0xFFFFFFFFu) {
            if (t < before || t == 0xFFFFFFFFu)
                sHead = i;                      /* older than the one before: went off before the next sector was erased */
            if (t == 0xFFFFFFFFu)
                break;
        }
        before = t;
    }
}

static void erase(uint8_t sector) { PY25Q16_SectorErasePhysical(APP_K10_TRACK_BASE + sector * 0x1000u); }

static uint16_t turned(uint16_t a, uint16_t b)
{
    const uint16_t d = a > b ? a - b : b - a;
    return d > 180u ? 360u - d : d;
}

void K10_TRACK_Fix(void)
{
    app_k10_pt_t p;
    k10_gps_move_t m;
    if (!sOn || !K10_GPS_Epoch(&p.utc) || !K10_GPS_Pos(&p.lat, &p.lon))
        return;
    K10_GPS_Move(&m);
    const uint32_t dt = p.utc - sLast.utc;
    const bool first = !sLast.utc || p.utc - sSeen > 120u;      /* power-on, or no fix for 2 minutes */
    sSeen = p.utc;
    if (!first) {
        const uint32_t dy = (uint32_t)(p.lat < sLast.lat ? sLast.lat - p.lat : p.lat - sLast.lat);
        const uint32_t x  = (uint32_t)(p.lon < sLast.lon ? sLast.lon - p.lon : p.lon - sLast.lon);
        const uint32_t dx = x > 60000u ? x : (x * (uint32_t)K10_APRS_CosQ15(p.lat)) >> 15;
        const uint32_t d  = dy > dx ? dy + dx / 2u : dx + dy / 2u;          /* 0.11 m */
        if (dt < 5u || d < 135u || (d < 900u && dt < 60u && (m.kmh < 3u || turned(m.course, sTurn) < 25u)))
            return;
    }
    p.alt = m.alt;
    p.kmh = (uint8_t)(m.kmh > 255u ? 255u : m.kmh);
    p.tag = first ? APP_K10_PT_FIRST : APP_K10_PT;
    uint32_t was[4];
    PY25Q16_ReadBuffer(at(sHead), was, sizeof(was));
    if ((was[0] & was[1] & was[2] & was[3]) != 0xFFFFFFFFu) {   /* never erased, or broken off: on with a new sector */
        sHead = (uint16_t)((sHead + 255u) & ~255u) % TK_SLOTS;
        erase((uint8_t)(sHead >> 8));
    }
    PY25Q16_WriteBufferPhysical(at(sHead), &p, sizeof(p));
    sHead = (uint16_t)(sHead + 1u) % TK_SLOTS;
    if (!(sHead & 255u))
        erase((uint8_t)(sHead >> 8));
    sLast = p;
    sTurn = m.course;
}

void K10_TRACK_Tick500ms(void)
{
    const uint8_t o = SETTINGS_FetchAprsOptions();
    if (sSave && gCurrentFunction != FUNCTION_TRANSMIT) {
        sSave = false;
        SETTINGS_SaveAprsOptions((uint8_t)((o & ~APRS_OPT_TRACK) | (sOn ? APRS_OPT_TRACK : 0u)));
    } else if (!sSave)
        sOn = (o & APRS_OPT_TRACK) != 0u;       /* the phone may have changed it */
    if (!sOn)
        sLast.utc = 0;
}

int K10_TRACK_App(void *p, uint16_t n)
{
    const uint8_t arg = (uint8_t)(n >> 8);
    switch ((uint8_t)n) {
    case APP_K10_TRACK_LIVE: {
        app_k10_live_t *const o = p;
        k10_gps_move_t m;
        K10_GPS_AppPoll();
        K10_GPS_Move(&m);
        o->head = sHead;
        o->kmh = m.kmh; o->course = m.course; o->alt = m.alt;
        o->on = sOn;
        o->fix = K10_GPS_HasFix();
        return K10_GPS_BestPos(&o->lat, &o->lon);
    }
    case APP_K10_TRACK_ON:
        sOn = arg != 0u;
        sSave = true;
        if (sOn && !gSetting_k10_gps) {
            K10_GPS_SetEnabled(true);
            gRequestSaveSettings = true;        /* no flash write through the cache under an app */
        }
        return sOn;
    case APP_K10_TRACK_CLEAR:
        for (uint8_t i = 0; i < APP_K10_TRACK_SECTORS; i++)
            erase(i);
        sHead = 0;
        sLast.utc = 0;
        return 1;
    case APP_K10_TRACK_MARK:                    /* p = app_k10_wp_t; its number, -1: full */
        for (uint8_t i = 0; i < APP_K10_WP_MAX; i++) {
            uint8_t s;
            const uint32_t a = APP_K10_WP_BASE + i * (uint32_t)sizeof(app_k10_wp_t);
            PY25Q16_ReadBuffer(a, &s, 1);
            if (s == 0xFFu) {
                ((app_k10_wp_t *)p)->state = APP_K10_WP;
                PY25Q16_WriteBufferPhysical(a, p, sizeof(app_k10_wp_t));
                return i;
            }
        }
        return -1;
    case APP_K10_TRACK_UNMARK: {
        const uint8_t gone = 0;
        if (arg >= APP_K10_WP_MAX)
            return 0;
        PY25Q16_WriteBufferPhysical(APP_K10_WP_BASE + arg * (uint32_t)sizeof(app_k10_wp_t), &gone, 1);
        return 1;
    }
    case APP_K10_TRACK_BEACON:
        return K10_TRACK_BeaconDue();
    }
    return 0;
}

bool K10_TRACK_BeaconDue(void)
{
    k10_gps_move_t m;
    const uint32_t s = (SCHEDULER_GetTick10ms() - sSent) / 100u;
    K10_GPS_Move(&m);
    if (!K10_GPS_HasFix() || m.kmh < 5u)
        return s >= 1800u;
    return s >= (m.kmh >= 90u ? 60u : 5400u / m.kmh) ||
           (s >= 15u && turned(m.course, sSentTurn) > 28u + 240u / m.kmh);
}

void K10_TRACK_Beaconed(void)
{
    k10_gps_move_t m;
    K10_GPS_Move(&m);
    sSent = SCHEDULER_GetTick10ms();
    sSentTurn = m.course;
}
