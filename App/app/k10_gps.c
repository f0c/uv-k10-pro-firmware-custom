/* UV-K10 Pro built-in GNSS (CASIC AT6558-class module).
 *
 * Hardware (stock 8.02.16): module power = BK4829 GPIO6, NMEA on USART1
 * (PA9/PA10, shared with the K-port programming cable). The module talks at
 * 9600 baud (measured 2026-12-05: at 115200 only 0x00 bytes arrive, so no
 * sentence was ever parsed). Like stock, 1 s after power-on it gets
 * "$PCAS03,1,1,1,0,1,1,1,1*03" (no GSV, so 9600 is never full). USART1
 * goes back to 38400 for the K port when GPS is off.
 *
 * The status page is the overlay app GNSS (App/apps/gnss), which takes the
 * sentences through K10_GPS_Line(): GPS powered and USART1 at 9600 while it
 * runs, then back to the setting. */

#include <string.h>
#include "app/k10_gps.h"
#include "app/k10_track.h"
#include "app/uart.h"
#include "apps/app_overlay.h"
#include "driver/bk4819.h"
#include "driver/uart.h"
#include "misc.h"
#include "scheduler.h"
#include "settings.h"
#include "py32f071_ll_dma.h"

#define GPS_DMA_CHANNEL LL_DMA_CHANNEL_2   /* same channel as driver/uart.c */

typedef struct {
    char time[9];      /* hh:mm:ss */
    char date[9];      /* dd/mm/yy */
    char lat[13];      /* ddmm.mmmmm N */
    char lon[14];      /* dddmm.mmmmm E */
    char valid;        /* RMC status 'A' / 'V' */
    uint32_t sentences;
    k10_gps_move_t move;
} gps_info_t;

static gps_info_t gGps;
static uint32_t   gAt;                             /* 10 ms tick of the last RMC */
static char       gLine[APP_GNSS_LINE_MAX + 1u];   /* with its '$' */
static uint8_t    gLineLen;

static uint8_t hexval(char c)
{
    if (c >= '0' && c <= '9') return (uint8_t)(c - '0');
    if (c >= 'A' && c <= 'F') return (uint8_t)(c - 'A' + 10);
    return 0xFF;
}

/* Copy NMEA field n (0 = talker+type) of the current line into dst. */
static void field(unsigned n, char *dst, unsigned size)
{
    const char *p = gLine;
    while (n && *p) { if (*p++ == ',') n--; }
    unsigned i = 0;
    while (*p && *p != ',' && *p != '*' && i + 1 < size) dst[i++] = *p++;
    dst[i] = 0;
}

/* "hhmmss..." -> "hh:mm:ss" (sep ':') or "ddmmyy" -> "dd/mm/yy" */
static void split3(char *dst, const char *f, char sep)
{
    dst[0] = f[0]; dst[1] = f[1]; dst[2] = sep;
    dst[3] = f[2]; dst[4] = f[3]; dst[5] = sep;
    dst[6] = f[4]; dst[7] = f[5]; dst[8] = 0;
}

/* fields n, n + 1 -> "ddmm.mmmm N"; without a position the last one stays */
static void axis(char *dst, unsigned n, unsigned size)
{
    char v[12];
    field(n, v, size - 2u);
    if (!v[0])
        return;
    const size_t k = strlen(v);
    memcpy(dst, v, k);
    dst[k] = ' ';
    field(n + 1u, dst + k + 1u, 2);
}

/* the whole part of field n */
static int16_t whole(unsigned n)
{
    char f[7];
    int16_t v = 0;
    field(n, f, sizeof(f));
    for (const char *p = f + (f[0] == '-'); *p >= '0' && *p <= '9'; p++)
        v = (int16_t)(v * 10 + *p - '0');
    return f[0] == '-' ? (int16_t)-v : v;
}

/* true for a sentence with a valid checksum; RMC gives the position and the time */
static bool parse_line(void)
{
    /* checksum: "$....*hh" */
    char *star = strchr(gLine, '*');
    if (gLine[0] != '$' || !star || hexval(star[1]) > 15 || hexval(star[2]) > 15)
        return false;
    uint8_t sum = 0;
    for (const char *p = gLine + 1; p < star; p++) sum ^= (uint8_t)*p;
    if (sum != (uint8_t)(hexval(star[1]) << 4 | hexval(star[2])))
        return false;

    const char *type = gLine + 3;   /* skip "$GN" / "$GP" / "$BD" */
    char f[16];

    if (memcmp(type, "RMC", 3) == 0) {
        field(1, f, sizeof(f));
        if (strlen(f) >= 6)
            split3(gGps.time, f, ':');
        field(2, f, sizeof(f));
        gGps.valid = f[0];
        axis(gGps.lat, 3, sizeof(gGps.lat));
        axis(gGps.lon, 5, sizeof(gGps.lon));
        field(9, f, sizeof(f));
        if (strlen(f) >= 6)
            split3(gGps.date, f, '/');
        gGps.sentences++;
        gGps.move.kmh    = (uint16_t)((uint32_t)whole(7) * 1852u / 1000u);
        gGps.move.course = (uint16_t)whole(8) % 360u;
        gAt = SCHEDULER_GetTick10ms();
        K10_TRACK_Fix();
    } else if (memcmp(type, "GGA", 3) == 0)
        gGps.move.alt = whole(9);
    return true;
}

static bool feed(uint8_t c)
{
    if (c == '$') gLineLen = 0;
    if (c == '\r' || c == '\n') {
        gLine[gLineLen] = 0;
        const bool ok = gLineLen && parse_line();
        gLineLen = 0;
        return ok;
    }
    if (gLineLen < sizeof(gLine) - 1)
        gLine[gLineLen++] = (char)c;
    return false;
}

/* ---- background service: the "GPS" setting keeps the module on ---- */
static bool    gApplied;        /* hardware state currently applied */
static uint8_t gBoot;           /* 10 ms steps to the stock sentence setup */
static uint32_t gOnAt;          /* 10 ms tick of the power-on */
static bool    gSky;            /* GSV asked for, by the app that runs */
static bool    gLines;          /* the app that runs takes the sentences itself */
static uint8_t gRd;             /* our read index in the USART1 RX DMA ring */

static void apply(bool on)
{
    if (on == gApplied)
        return;
    gApplied = on;
    K10_GpsPower(on);
    UART_SetBaudRate(on ? 9600 : 38400);     /* GPS 9600 / K-port programming 38400 */
    gRd = (uint8_t)(sizeof(UART_DMA_Buffer) - LL_DMA_GetDataLength(DMA1, GPS_DMA_CHANNEL));
    gSky  = false;
    gOnAt = SCHEDULER_GetTick10ms();
    if (on) {
        memset(&gGps, 0, sizeof(gGps));
        gLineLen = 0;
        gBoot = 100;
    }
}

static bool ring_pending(void)
{
    return gRd != (uint8_t)(sizeof(UART_DMA_Buffer) - LL_DMA_GetDataLength(DMA1, GPS_DMA_CHANNEL));
}

void K10_GPS_SetEnabled(bool on)
{
    gSetting_k10_gps = on;
    apply(on);
}

void K10_GPS_Release(void) { apply(false); }

/* GPS on and NMEA coming (status bar "G") */
bool K10_GPS_Active(void)
{
    return gApplied && gGps.sentences != 0;
}

bool K10_GPS_HasFix(void)
{
    return gApplied && gGps.valid == 'A' && SCHEDULER_GetTick10ms() - gAt < 500u;
}

static int32_t ddmm_to_ude(uint32_t v)   /* ddmm.mmmm x 10000 -> microdegrees */
{
    return (int32_t)((v / 1000000u) * 1000000u + (v % 1000000u) * 10u / 6u);
}

/* "ddmm.mmmm N" with any number of decimals */
static int32_t fine(const char *s)
{
    uint32_t v = 0;
    uint8_t dec = 0;
    bool dot = false;
    for (; *s && *s != ' '; s++) {
        if (*s == '.') { dot = true; continue; }
        if (dec >= 4u) continue;
        v = v * 10u + (uint8_t)(*s - '0');
        dec += dot;
    }
    for (; dec < 4u; dec++) v *= 10u;
    return s[0] && (s[1] == 'S' || s[1] == 'W') ? -ddmm_to_ude(v) : ddmm_to_ude(v);
}

/* own position in microdegrees (fix only) */
bool K10_GPS_Pos(int32_t *lat_ude, int32_t *lon_ude)
{
    if (!K10_GPS_HasFix() || !gGps.lat[0] || !gGps.lon[0])
        return false;
    *lat_ude = fine(gGps.lat);
    *lon_ude = fine(gGps.lon);
    return true;
}

void K10_GPS_Move(k10_gps_move_t *m)
{
    memset(m, 0, sizeof(*m));
    if (K10_GPS_HasFix())
        *m = gGps.move;
}

/* "ddmm.mmN" / "dddmm.mmE" -> microdegrees */
bool K10_GPS_ParseAprs(const char *la, const char *lo, int32_t *lat_ude, int32_t *lon_ude)
{
    if (la[4] != '.' || lo[5] != '.' || (la[7] != 'N' && la[7] != 'S') || (lo[8] != 'E' && lo[8] != 'W'))
        return false;
    #define D(c) ((c) - '0')
    int32_t a = (D(la[0]) * 10 + D(la[1])) * 1000000 + ((D(la[2]) * 1000 + D(la[3]) * 100 + D(la[5]) * 10 + D(la[6])) * 10000) / 60;
    int32_t b = (D(lo[0]) * 100 + D(lo[1]) * 10 + D(lo[2])) * 1000000 + ((D(lo[3]) * 1000 + D(lo[4]) * 100 + D(lo[6]) * 10 + D(lo[7])) * 10000) / 60;
    #undef D
    *lat_ude = la[7] == 'S' ? -a : a;
    *lon_ude = lo[8] == 'W' ? -b : b;
    return true;
}

/* UTC hh mm ss of the last RMC (fix only) */
bool K10_GPS_Utc(uint8_t hms[3])
{
    if (!K10_GPS_HasFix() || gGps.time[2] != ':')
        return false;
    hms[0] = (uint8_t)((gGps.time[0] - '0') * 10 + gGps.time[1] - '0');
    hms[1] = (uint8_t)((gGps.time[3] - '0') * 10 + gGps.time[4] - '0');
    hms[2] = (uint8_t)((gGps.time[6] - '0') * 10 + gGps.time[7] - '0');
    return true;
}

/* Unix seconds from the last RMC (fix, date and time); not from an old one: the clock is set by it */
bool K10_GPS_Epoch(uint32_t *t)
{
    uint8_t hms[3];
    if (!K10_GPS_Utc(hms) || SCHEDULER_GetTick10ms() - gAt >= 150u || gGps.date[2] != '/' || gGps.date[5] != '/')
        return false;
    uint32_t d = (uint32_t)((gGps.date[0] - '0') * 10 + gGps.date[1] - '0');
    uint32_t m = (uint32_t)((gGps.date[3] - '0') * 10 + gGps.date[4] - '0');
    int32_t  y = 2000 + (gGps.date[6] - '0') * 10 + gGps.date[7] - '0';
    if (m < 1 || m > 12 || d < 1 || d > 31 || y < 2024)
        return false;
    y -= m <= 2;
    const uint32_t yoe = (uint32_t)(y - 2000);            /* era 5 starts in 2000 */
    const uint32_t doy = (153 * (m > 2 ? m - 3 : m + 9) + 2) / 5 + d - 1;
    const uint32_t doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    const uint32_t days = 5u * 146097u + doe - 719468u;
    *t = days * 86400u + hms[0] * 3600u + hms[1] * 60u + hms[2];
    return true;
}

static void drain(void)
{
    while (ring_pending())
        (void)feed(UART_DMA_Buffer[gRd++]);
}

/* while an app runs, from its key polls: the position and the time go on */
void K10_GPS_AppPoll(void)
{
    if (gApplied && !gLines)
        drain();
}

void K10_GPS_Service10ms(void)
{
    gLines = false;
#ifdef ENABLE_FEAT_F4HWN_OVERLAY_APPS
    if (gApplied && !gSetting_k10_gps) {           /* the GNSS app ran, or the setting went off: keep the last fix */
        int32_t la, lo;
        if (K10_GPS_Pos(&la, &lo))
            APP_ScheduleAprsPosUpdate(la, lo, true);
    }
#endif
#ifdef ENABLE_FEAT_F4HWN_SLEEP
    apply(gSetting_k10_gps && !gWakeUp);      /* follows the menu / side-key setting, off in deep sleep */
#else
    apply(gSetting_k10_gps);      /* follows the menu / side-key setting */
#endif
    if (gApplied) {
        if (gSky) {                 /* the app has ended: the sentences of before */
            gSky  = false;
            gBoot = 1;
        }
        if (gBoot && --gBoot == 0) {
            static const char pcas[] = "$PCAS03,1,1,1,0,1,1,1,1*03\r\n";
            UART_Send(pcas, sizeof(pcas) - 1);
        }
        drain();
#ifdef ENABLE_FEAT_F4HWN_OVERLAY_APPS
        int32_t la, lo;
        if (K10_GPS_Pos(&la, &lo))
            APP_ScheduleAprsPosUpdate(la, lo, false);
#endif
    }
#ifdef ENABLE_FEAT_F4HWN_OVERLAY_APPS
    APP_FlushAprsPosUpdate(false);
#endif
    {   /* status-bar "G" icon: redraw when NMEA starts or the fix changes */
        static uint8_t shown = 0xFF;
        const uint8_t now = (uint8_t)(K10_GPS_Active() | (K10_GPS_HasFix() << 1));
        if (now != shown) { shown = now; gUpdateStatus = true; }
    }
}

/* APP_RADIO_GNSS_LINE (app_api.h), for the GNSS app: the next sentence, the
 * receiver powered until the service above goes back to the setting. */
int32_t K10_GPS_Line(char *out, bool sky)
{
    apply(true);
    gLines = true;
    if (sky && !gSky && SCHEDULER_GetTick10ms() - gOnAt >= 100u) {
        /* the satellites every third second: at 9600 baud a full sky each second is too much */
        static const char pcas[] = "$PCAS03,1,0,1,3,1,0,0,0*00\r\n";
        UART_Send(pcas, sizeof(pcas) - 1);
        gSky = true;
    }
    if (!out) {                     /* a new start */
        gSky = false;
        return 0;
    }
    while (ring_pending())
        if (feed(UART_DMA_Buffer[gRd++]))
            return (int32_t)strlen(strcpy(out, gLine + 1));
    return 0;
}

/* ------------------------------------------------ position for the apps */
static bool    gPhoneValid;
static int32_t gPhoneLat, gPhoneLon;     /* microdegrees */

void K10_GPS_SetPhonePos(uint32_t lat, char ns, uint32_t lon, char ew)
{
    if (lat > 90000000u || lon > 180000000u)
        return;
    gPhoneLat = ddmm_to_ude(lat);
    gPhoneLon = ddmm_to_ude(lon);
    if (ns == 'S') gPhoneLat = -gPhoneLat;
    if (ew == 'W') gPhoneLon = -gPhoneLon;
    gPhoneValid = true;
#ifdef ENABLE_FEAT_F4HWN_OVERLAY_APPS
    if (!APP_OverlayRunning() && !K10_GPS_HasFix())     /* no stack to spare under an app */
        APP_ScheduleAprsPosUpdate(gPhoneLat, gPhoneLon, false);
#endif
}

bool K10_GPS_PhonePos(int32_t *lat_ude, int32_t *lon_ude)
{
    if (!gPhoneValid)
        return false;
    *lat_ude = gPhoneLat;
    *lon_ude = gPhoneLon;
    return true;
}

bool K10_GPS_BestPos(int32_t *lat_ude, int32_t *lon_ude)
{
    if (K10_GPS_Pos(lat_ude, lon_ude))
        return true;
    if (K10_GPS_PhonePos(lat_ude, lon_ude))
        return true;
#ifdef ENABLE_FEAT_F4HWN_OVERLAY_APPS
    if (APP_GetAprsFixedPos(lat_ude, lon_ude))
        return true;
#endif
    return false;
}

bool K10_GPS_AppPos(int32_t *lat_cas, int32_t *lon_cas)
{
    int32_t la, lo;
    K10_GPS_AppPoll();
    if (!K10_GPS_BestPos(&la, &lo))
        return false;
    *lat_cas = la / 25 * 9 + (la % 25) * 9 / 25;   /* x 0.36 without overflow */
    *lon_cas = lo / 25 * 9 + (lo % 25) * 9 / 25;
    return true;
}
