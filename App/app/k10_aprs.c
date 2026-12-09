/* UV-K10 Pro resident APRS, see k10_aprs.h. The log, the parsers, the distance
 * and the last-station rows come from the K10 BLE branch
 * (uv-k10-pro-ble-firmware app/k10_aprs.c); the log moved from stock 0x22000
 * to its own ring and records the direction. */
#include <string.h>
#include "app/k10_aprs.h"
#include "app/k10_aprs_rx.h"
#include "app/k10_clock.h"
#include "app/k10_gps.h"
#include "app/uart.h"
#include "apps/app_api.h"
#include "driver/keyboard.h"
#include "driver/py25q16.h"
#include "driver/st7565.h"
#include "driver/system.h"
#include "external/printf/printf.h"
#include "font.h"
#include "functions.h"
#include "misc.h"
#include "ui/helper.h"
#include "ui/ui.h"

/* --------------------------------------------------------------------- log */
/* Own ring in the K10 data area: 0x0E1000 + (seq % 240) * 256, 15 sectors up
 * to 0x0EFFFF (user, 2026-12-09: 240 records rather than stock's 64). The
 * record layout is stock 8.02.16's (as the K10 BLE branch keeps it at stock
 * 0x22000); a frame we sent has 'T' in the first padding byte (stock: 0x00). */
#define LOG_BASE   0x0E1000u
#define LOG_SLOT   256u
#define LOG_SLOTS  240u
#define LOG_FRAME  (LOG_SLOT - 0x18u - 1u)

typedef struct __attribute__((packed)) {
    uint32_t seq;           /* 0, 1, 2 ... (0xFFFFFFFF = empty) */
    uint32_t utc;           /* Unix seconds, 0 without a clock */
    char     call[12];      /* source "CALL-SS" */
    uint8_t  dir;           /* 0x00 received (stock), 'T' sent */
    uint8_t  pad[3];        /* FF FF FF */
    uint8_t  frame[LOG_SLOT - 0x18u];   /* AX.25 without FCS, 0x00-terminated */
} log_rec_t;
_Static_assert(sizeof(log_rec_t) == LOG_SLOT, "log record must fill a 256 B slot");

static log_rec_t gRec;      /* the one record buffer: log, last stations, screens */
static uint32_t gLogSeq;    /* seq of the newest record */
static uint16_t gLogCount;
static bool     gOneshot;

static uint8_t addr_text(const uint8_t *a, char *o)
{
    uint8_t k = 0;
    for (uint8_t i = 0; i < 6; i++) {
        const char c = (char)(a[i] >> 1);
        if (c != ' ') o[k++] = c;
    }
    const uint8_t ssid = (a[6] >> 1) & 0x0F;
    if (ssid) {
        o[k++] = '-';
        if (ssid >= 10) o[k++] = '1';
        o[k++] = (char)('0' + ssid % 10);
    }
    o[k] = 0;
    return k;
}

void K10_APRS_Init(void)
{
    gLogSeq = 0;
    gLogCount = 0;
    bool any = false;
    for (uint16_t i = 0; i < LOG_SLOTS; i++) {
        uint32_t seq;
        PY25Q16_ReadBuffer(LOG_BASE + (uint32_t)i * LOG_SLOT, &seq, sizeof(seq));
        if (seq == 0xFFFFFFFFu || (seq % LOG_SLOTS) != i)
            continue;
        gLogCount++;
        if (!any || seq > gLogSeq) { gLogSeq = seq; any = true; }
    }
}

uint16_t K10_APRS_LogCount(void) { return gLogCount; }

void K10_APRS_Log(char dir, const uint8_t *f, uint16_t n)
{
    log_rec_t *const rp = &gRec;
    #define r (*rp)
    if (n < 16)
        return;
    memset(&r, 0xFF, sizeof(r));
    uint16_t k = 0;                         /* the frame is 0x00-terminated: cut at a 0x00 */
    while (k < n && k < LOG_FRAME && (k < 16 || f[k] != 0))
        k++;
    r.seq = gLogCount ? gLogSeq + 1u : 0u;
    r.utc = K10_Clock_Valid() ? K10_Clock_Utc() : 0;
    memset(r.call, 0, sizeof(r.call));
    addr_text(f + 7, r.call);
    r.dir = dir == 'T' ? (uint8_t)'T' : 0u;
    memcpy(r.frame, f, k);
    r.frame[k] = 0;
    const uint16_t slot = (uint16_t)(r.seq % LOG_SLOTS);
    /* entering a sector: erase it once (it holds the 16 oldest records when the
     * ring is full), every append is then a plain page program */
    if ((slot % (4096u / LOG_SLOT)) == 0) {
        PY25Q16_SectorErase(LOG_BASE + (uint32_t)slot * LOG_SLOT);
        if (gLogCount > LOG_SLOTS - 4096u / LOG_SLOT)
            gLogCount = LOG_SLOTS - 4096u / LOG_SLOT;
    }
    PY25Q16_WriteBuffer(LOG_BASE + (uint32_t)slot * LOG_SLOT, &r, sizeof(r), false);
    gLogSeq = r.seq;
    if (gLogCount < LOG_SLOTS) gLogCount++;
    #undef r
}

/* i = 0 is the newest record; frame without the terminating 0x00 */
static bool log_get(uint16_t i, log_rec_t *r, uint16_t *len)
{
    if (i >= gLogCount || i > gLogSeq)
        return false;
    const uint32_t seq = gLogSeq - i;
    PY25Q16_ReadBuffer(LOG_BASE + (seq % LOG_SLOTS) * LOG_SLOT, r, sizeof(*r));
    if (r->seq != seq)
        return false;
    uint16_t n = 0;
    while (n < LOG_FRAME && r->frame[n] != 0)
        n++;
    *len = n;
    return n >= 16;
}

/* ------------------------------------------------------------------ parse */
/* microdegrees, north / east positive */
static bool parse_plain(const char *s, int32_t *lat, int32_t *lon)
{
    for (int i = 0; i < 8; i++) if (!s[i]) return false;
    if (s[4] != '.' || (s[7] != 'N' && s[7] != 'S')) return false;
    if (s[14] != '.' || (s[17] != 'E' && s[17] != 'W')) return false;
    char t[19];
    memcpy(t, s, 18); t[18] = 0;
    for (int i = 0; i < 18; i++) if (t[i] == ' ') t[i] = '0';
    #define D(c) ((c) - '0')
    const int32_t la = (D(t[0]) * 10 + D(t[1])) * 1000000 +
        ((D(t[2]) * 1000 + D(t[3]) * 100 + D(t[5]) * 10 + D(t[6])) * 10000) / 60;
    const int32_t lo = (D(t[9]) * 100 + D(t[10]) * 10 + D(t[11])) * 1000000 +
        ((D(t[12]) * 1000 + D(t[13]) * 100 + D(t[15]) * 10 + D(t[16])) * 10000) / 60;
    #undef D
    *lat = t[7] == 'S' ? -la : la;
    *lon = t[17] == 'W' ? -lo : lo;
    return true;
}

static bool parse_compressed(const char *s, int32_t *lat, int32_t *lon)
{
    uint32_t y = 0, x = 0;
    for (int i = 1; i <= 4; i++) {
        if (s[i] < '!' || s[i] > '{' || s[i + 4] < '!' || s[i + 4] > '{') return false;
        y = y * 91 + (uint32_t)(s[i] - 33);
        x = x * 91 + (uint32_t)(s[i + 4] - 33);
    }
    const int32_t ly = (int32_t)(y / 380926u) * 1000000 + (int32_t)((y % 380926u) * 10000u / 380926u) * 100;
    const int32_t lx = (int32_t)(x / 190463u) * 1000000 + (int32_t)((x % 190463u) * 10000u / 190463u) * 100;
    *lat = 90000000 - ly;
    *lon = -180000000 + lx;
    return true;
}

static bool parse_mice(const uint8_t *dst, const char *info, uint16_t n, int32_t *lat, int32_t *lon)
{
    uint8_t d[6];
    for (int i = 0; i < 6; i++) {
        const char c = (char)(dst[i] >> 1);
        if (c >= '0' && c <= '9')      d[i] = (uint8_t)(c - '0');
        else if (c >= 'A' && c <= 'J') d[i] = (uint8_t)(c - 'A');
        else if (c >= 'P' && c <= 'Y') d[i] = (uint8_t)(c - 'P');
        else if (c == 'K' || c == 'L' || c == 'Z' || c == ' ') d[i] = 0;
        else return false;
    }
    const bool north = (char)(dst[3] >> 1) >= 'P';
    const bool lon100 = (char)(dst[4] >> 1) >= 'P';
    const bool west = (char)(dst[5] >> 1) >= 'P';
    const int32_t la = (d[0] * 10 + d[1]) * 1000000 +
        ((d[2] * 1000 + d[3] * 100 + d[4] * 10 + d[5]) * 10000) / 60;
    if (n < 4) return false;
    int deg = (uint8_t)info[1] - 28;
    if (lon100) deg += 100;
    if (deg >= 180 && deg <= 189) deg -= 80;
    else if (deg >= 190 && deg <= 199) deg -= 190;
    int min = (uint8_t)info[2] - 28;
    if (min >= 60) min -= 60;
    const int hun = (uint8_t)info[3] - 28;
    const int32_t lo = deg * 1000000 + ((min * 100 + hun) * 10000) / 60;
    *lat = north ? la : -la;
    *lon = west ? -lo : lo;
    return true;
}

static bool decode_pos(const uint8_t *f, uint16_t n, int32_t *lat, int32_t *lon)
{
    uint16_t p = 14;
    if (!(f[13] & 1)) {
        while (p + 7 <= n) { const bool last = f[p + 6] & 1; p += 7; if (last) break; }
    }
    p += 2;
    if (p >= n) return false;
    const char *info = (const char *)f + p;
    const uint16_t ilen = (uint16_t)(n - p);
    const char *pos = 0;
    switch (info[0]) {
        case '!': case '=': pos = info + 1; break;
        case '/': case '@': if (ilen > 8) pos = info + 8; break;
        case ';':           if (ilen > 18) pos = info + 18; break;
        case '`': case '\'': return parse_mice(f, info, ilen, lat, lon);
        default:  return false;
    }
    if (!pos || (uint16_t)(pos - info) + 10 > ilen)
        return false;
    if (pos[0] >= '0' && pos[0] <= '9')
        return (uint16_t)(pos - info) + 19 <= ilen && parse_plain(pos, lat, lon);
    return parse_compressed(pos, lat, lon);
}

/* --------------------------------------------------------------- distance */
static uint32_t isqrt(uint32_t v)
{
    uint32_t r = 0, b = 1u << 30;
    while (b > v) b >>= 2;
    while (b) { if (v >= r + b) { v -= r + b; r = (r >> 1) + b; } else r >>= 1; b >>= 2; }
    return r;
}

static int32_t cos_q15(int32_t lat_ude)
{
    if (lat_ude < 0) lat_ude = -lat_ude;
    const int32_t hi = (lat_ude / 1000) * 572;
    const int32_t x = hi / 1000 + ((hi % 1000) * 1000 + (lat_ude % 1000) * 572) / 1000000;
    const int32_t x2 = (x * x) >> 15;
    const int32_t x4 = (x2 * x2) >> 15;
    int32_t c = 32768 - x2 / 2 + x4 / 24 - ((x4 * x2) >> 15) / 720;
    return c < 0 ? 0 : c;
}

static void dist_bear(int32_t la1, int32_t lo1, int32_t la2, int32_t lo2, uint32_t *m, uint16_t *deg)
{
    const int32_t dy = (la2 - la1) / 100;
    int32_t dlo = lo2 - lo1;
    if (dlo > 180000000) dlo -= 360000000;
    if (dlo < -180000000) dlo += 360000000;
    const int32_t c = cos_q15((la1 + la2) / 2);
    const int32_t q = dlo / 100, aq = q < 0 ? -q : q;
    const int32_t lo = (aq & 0x7FFF) * c;
    const int32_t dx = q < 0 ? -((aq >> 15) * c + ((lo + 0x7FFF) >> 15)) : (aq >> 15) * c + (lo >> 15);
    const uint32_t ax = (uint32_t)(dx < 0 ? -dx : dx), ay = (uint32_t)(dy < 0 ? -dy : dy);
    uint32_t d4;
    if (ax < 46000u && ay < 46000u) d4 = isqrt(ax * ax + ay * ay);
    else d4 = isqrt((ax / 16) * (ax / 16) + (ay / 16) * (ay / 16)) * 16;
    *m = d4 * 11u + d4 * 1195u / 10000u;
    const uint32_t t = ax <= ay ? (ay ? ax * 1000u / ay : 0) : (ax ? ay * 1000u / ax : 0);
    const uint32_t corr = 156u * t / 10000u * (1000u - t) / 100u;
    const uint32_t big = ax <= ay ? ay : ax, sml = ax <= ay ? ax : ay;
    const uint32_t lin = big ? t * 45u + (sml * 1000u - t * big) * 45u / big : 0;
    const uint32_t a = ax <= ay ? lin + corr : 90000u - lin - corr;
    const uint32_t b = a / 1000u;
    if (dx >= 0 && dy >= 0)      *deg = (uint16_t)b;
    else if (dx >= 0 && dy < 0)  *deg = (uint16_t)(180u - b);
    else if (dx < 0 && dy < 0)   *deg = (uint16_t)(180u + b);
    else                         *deg = (uint16_t)((360u - b) % 360u);
}

static void dist_text(int32_t la, int32_t lo, char *dist)
{
    static const char *const cp[8] = { "N", "NE", "E", "SE", "S", "SW", "W", "NW" };
    int32_t ola, olo;
    dist[0] = 0;
    if (!K10_GPS_Pos(&ola, &olo) && !K10_GPS_PhonePos(&ola, &olo))
        return;                             /* no own position: no distance */
    uint32_t m; uint16_t deg;
    dist_bear(ola, olo, la, lo, &m, &deg);
    const char *c = cp[((deg + 22u) / 45u) % 8u];
    if (m < 1000u)          sprintf(dist, "%s%um", c, (unsigned)m);
    else if (m < 100000u)   sprintf(dist, "%s%u.%ukm", c, (unsigned)(m / 1000u), (unsigned)(m / 100u % 10u));
    else                    sprintf(dist, "%s%ukm", c, (unsigned)(m / 1000u));
}

/* ------------------------------------------- last two stations (main screen) */
static struct { bool seeded; uint8_t n; char call[2][12]; int32_t la[2], lo[2]; } gLast;

static void last_take(const char *call, int32_t la, int32_t lo)
{
    if (!gLast.n || strcmp(call, gLast.call[0]) != 0) {   /* a new station moves the newest down */
        memcpy(gLast.call[1], gLast.call[0], 12);
        gLast.la[1] = gLast.la[0]; gLast.lo[1] = gLast.lo[0];
        if (gLast.n < 2) gLast.n++;
    }
    strcpy(gLast.call[0], call);
    gLast.la[0] = la; gLast.lo[0] = lo;
}

bool K10_APRS_LastRow(uint8_t k, char *call, char *dist)
{
    if (!gLast.seeded) {                    /* after power-on: the two newest received */
        log_rec_t *const rp = &gRec;        /* stations with a position, from the log */
        #define r (*rp)
        gLast.seeded = true;
        uint16_t n;
        for (uint16_t i = 0; i < gLogCount && gLast.n < 2u && i < 64u; i++) {
            int32_t la, lo;
            if (!log_get(i, &r, &n))
                break;
            if (r.dir == 'T' || !decode_pos(r.frame, n, &la, &lo) ||
                (gLast.n && strcmp(r.call, gLast.call[0]) == 0))
                continue;
            memcpy(gLast.call[gLast.n], r.call, 11); gLast.call[gLast.n][11] = 0;
            gLast.la[gLast.n] = la; gLast.lo[gLast.n] = lo;
            gLast.n++;
        }
        #undef r
    }
    if (k >= gLast.n)
        return false;
    strcpy(call, gLast.call[k]);
    dist_text(gLast.la[k], gLast.lo[k], dist);
    return true;
}

/* ---------------------------------------------------------------------- RX */
static void pop_show_rx(void);

void K10_APRS_Service10ms(void)
{
    const uint16_t n = ARX_Pending();       /* bytes with the 2 FCS bytes */
    if (!n)
        return;
    const uint8_t *f = ARX_Frame();
    if (n >= 18u) {
        const uint16_t len = (uint16_t)(n - 2u);
        UART_K10_ForwardAprs(f, len);       /* stock 0x02E1 to the phone */
        K10_APRS_Log('R', f, len);
        int32_t la, lo;
        if (decode_pos(f, len, &la, &lo)) {
            char c[12];
            addr_text(f + 7, c);
            last_take(c, la, lo);
        }
        gUpdateDisplay = true;              /* the main-screen lines */
        pop_show_rx();                      /* stock: the frame pops up */
    }
    ARX_Release();
}

/* ------------------------------------------------------ the app's services */
void K10_APRS_SetOneshot(bool on) { gOneshot = on; }

int K10_APRS_AppService(uint8_t op, void *p, uint16_t n)
{
    switch (op) {
    case APP_K10_APRS_POSITION: {           /* the position to send, per menu APRSPs */
        int32_t la, lo;
        app_gps_position_t *o = (app_gps_position_t *)p;
        const bool ok = gSetting_k10_aprs_pos == K10_APRS_POS_GNSS ? K10_GPS_Pos(&la, &lo)
                      : gSetting_k10_aprs_pos == K10_APRS_POS_BT   ? K10_GPS_PhonePos(&la, &lo)
                      : false;              /* FIX: the app keeps its stored position */
        if (!ok)
            return 0;
        o->lat_cas = la / 25 * 9 + (la % 25) * 9 / 25;      /* x 0.36 without overflow */
        o->lon_cas = lo / 25 * 9 + (lo % 25) * 9 / 25;
        return 1;
    }
    case APP_K10_APRS_LOG_TX:               /* a frame the app sent, without FCS */
        K10_APRS_Log('T', (const uint8_t *)p, n);
        return 1;
    case APP_K10_APRS_ONESHOT: {
        const bool o = gOneshot;
        gOneshot = false;
        return o;
    }
    }
    return 0;
}

/* ----------------------------------------------- stock-style screens (fork2)
 * Stock K10 (photos 2026-11-25), as the K10 BLE branch draws them:
 *   popup (3)  a received frame: APRS(FIX)(type) / src->dst / pos: distance,
 *              direction and bearing / lon / lat / comment + compass; right =
 *              next page (t: date time and the whole text, 4 lines a page);
 *              closes after 12 x 500 ms, at once on a key; PTT closes it and
 *              still transmits.
 *   list (4)   the history, 6 lines: '>' + R/T + call, age on the right;
 *              left / right move, MENU opens the entry, EXIT / PTT leave.
 *   entry (5)  page 0 = the stock detail with (HIS), then the frame text 5
 *              lines a page; MENU / EXIT back to the list. */
#define W_TXT 21u                       /* 6 px font: 21 characters a line */

static uint8_t  gPop;                   /* 0 none, 3 popup, 4 list, 5 entry */
static uint8_t  gPop500ms;
static uint16_t gPopIdx;                /* log index, 0 = newest */
static uint8_t  gPopPage;
static bool     gPopHis;

/* i = 0 newest, into gRec; length of the frame */
static bool rec(uint16_t i, uint16_t *n) { return log_get(i, &gRec, n); }

static const char *info_field(const uint8_t *f, uint16_t n, uint16_t *len)
{
    uint16_t p = 14;
    if (!(f[13] & 1)) while (p + 7 <= n) { const bool last = f[p + 6] & 1; p += 7; if (last) break; }
    p += 2;
    if (p > n) p = n;
    *len = (uint16_t)(n - p);
    return (const char *)f + p;
}

/* stock type names */
static const char *type_name(const uint8_t *f, uint16_t n)
{
    uint16_t tl;
    const char c = *info_field(f, n, &tl);
    if (!tl) return "?";
    switch (c) {
        case '!': case '=': case '/': case '@': return "POS";
        case '`': case '\'': return "MIC-E";
        case ':': return "MSG";
        case ';': return "OBJ";
        case ')': return "ITEM";
        case '_': return "WX";
        case '$': return "NMEA";
        case '>': return "STAT";
        default:  return "?";
    }
}

/* course/speed/altitude: uncompressed "ccc/sss" after the symbol, "/A=aaaaaa",
 * Mic-E bytes 4..6; returns where the comment starts (or NULL) */
static const char *comment(const uint8_t *f, uint16_t n)
{
    uint16_t len;
    const char *in = info_field(f, n, &len);
    if (!len) return 0;
    if ((in[0] == '`' || in[0] == '\'') && len >= 9) return in + 9;
    const char *pos = 0;
    if (in[0] == '!' || in[0] == '=') pos = in + 1;
    else if ((in[0] == '/' || in[0] == '@') && len > 8) pos = in + 8;
    else if (in[0] == ';' && len > 18) pos = in + 18;
    if (pos && pos[0] >= '0' && pos[0] <= '9' && (uint16_t)(pos - in) + 19 <= len) {
        const char *rest = pos + 19;
        if ((uint16_t)(rest - in) + 7 <= len && rest[3] == '/' &&
            rest[0] >= '0' && rest[0] <= '9' && rest[4] >= '0' && rest[4] <= '9')
            rest += 7;                      /* course / speed */
        return rest;
    }
    if (pos && (uint16_t)(pos - in) + 13 <= len) return pos + 13;
    if (in[0] == ':' || in[0] == '>') return in + 1;
    return 0;
}

/* stock: E103°47'01" / N36°05'43" */
static void fmt_deg(char *o, int32_t v, char pos, char neg)
{
    const char h = v < 0 ? neg : pos;
    if (v < 0) v = -v;
    const uint32_t d = (uint32_t)v / 1000000u;
    const uint32_t sec = ((uint32_t)v % 1000000u) * 36u / 10000u;
    sprintf(o, "%c%u%c%02u'%02u\"", h, (unsigned)d, 0x7F, (unsigned)(sec / 60u), (unsigned)(sec % 60u));
}

/* ---- stock-style compass (bottom right of the detail) ---- */
static void px(int16_t x, int16_t y)
{
    if (x >= 0 && x < 128 && y >= 0 && y < 56)
        gFrameBuffer[y >> 3][x] |= (uint8_t)(1u << (y & 7));
}

static int16_t isin64(int16_t d)            /* sin(deg) * 64 */
{
    static const uint8_t t[19] = {0,6,11,17,22,27,32,37,41,45,49,52,55,58,60,62,63,64,64};
    d %= 360; if (d < 0) d += 360;
    int16_t sign = 1;
    if (d >= 180) { d -= 180; sign = -1; }
    if (d > 90) d = 180 - d;
    const int16_t i = d / 5, r = d % 5;
    return sign * (int16_t)(r ? t[i] + ((t[i + 1] - t[i]) * r) / 5 : t[i]);   /* d = 90: i = 18, no t[19] */
}

static void glyph(int16_t x, int16_t y, const uint8_t g[5])
{
    for (int16_t r = 0; r < 5; r++)
        for (int16_t c = 0; c < 3; c++)
            if (g[r] & (4u >> c)) px(x + c, y + r);
}

static void draw_compass(uint16_t bearing)
{
    /* the K10 LCD pixels are ~1.5x taller than wide: an ellipse that looks round */
    static const uint8_t gN[5] = {5,7,7,7,5}, gS[5] = {7,4,7,1,7}, gE[5] = {7,4,6,4,7}, gW[5] = {5,5,7,7,5};
    const int16_t cx = 108, cy = 39, RY = 13, RX = 19;
    #define EX(d, r) (cx + (isin64(d) * (r) * RX) / (64 * RY))
    #define EY(d, r) (cy - (isin64((d) + 90) * (r)) / 64)
    for (int16_t d = 0; d < 360; d += 3)
        px(EX(d, RY), EY(d, RY));
    for (int16_t d = 45; d < 360; d += 90)
        for (int16_t k = RY - 3; k < RY; k++)
            px(EX(d, k), EY(d, k));
    glyph(cx - 1, cy - RY + 2, gN);
    glyph(cx - 1, cy + RY - 6, gS);
    glyph(cx + RX - 6, cy - 2, gE);
    glyph(cx - RX + 4, cy - 2, gW);
    const int16_t L = RY - 4;
    for (int16_t k = -3; k <= L; k++)
        px(EX((int16_t)bearing, k), EY((int16_t)bearing, k));
    const int16_t hx = EX((int16_t)bearing, L), hy = EY((int16_t)bearing, L);
    for (int16_t k = 1; k <= 3; k++) {
        px(hx - (isin64((int16_t)bearing + 30) * k * RX) / (64 * RY), hy + (isin64((int16_t)bearing + 120) * k) / 64);
        px(hx - (isin64((int16_t)bearing - 30) * k * RX) / (64 * RY), hy + (isin64((int16_t)bearing + 60) * k) / 64);
    }
    #undef EX
    #undef EY
}

static uint8_t text_pages(uint16_t tlen)
{
    const uint16_t lines = (uint16_t)((tlen + 5u + W_TXT - 1u) / W_TXT);   /* "TEXT:" prefix */
    return (uint8_t)(1u + (lines + 3u) / 4u);
}

/* the popup / entry page 0, and its text pages */
static void draw_detail(void)
{
    char s[40];
    uint16_t n;
    if (!rec(gPopIdx, &n)) {
        UI_PrintString("LIST EMPTY", 0, 127, 3, 8);
        return;
    }
    const uint8_t *f = gRec.frame;
    int32_t la = 0, lo = 0, ola = 0, olo = 0;
    const bool hp = decode_pos(f, n, &la, &lo);
    const bool fix = K10_GPS_Pos(&ola, &olo);
    const bool own = fix || K10_GPS_PhonePos(&ola, &olo);
    char src[12], dst[12];
    addr_text(f + 7, src);
    addr_text(f, dst);
    uint16_t tlen;
    const char *txt = info_field(f, n, &tlen);
    const uint8_t pages = text_pages(tlen);
    if (gPopPage >= pages) gPopPage = (uint8_t)(pages - 1u);

    sprintf(s, "APRS%s(%s)%s%s", fix ? "(FIX)" : "", type_name(f, n), gPopHis ? "(HIS)" : "",
            gRec.dir == 'T' ? "TX" : "");
    UI_PrintStringSmallNormal(s, 0, 127, 0);
    sprintf(s, "%s->%s", src, dst);
    s[W_TXT] = 0;
    UI_PrintStringSmallNormal(s, 0, 0, 1);

    if (gPopPage == 0) {
        uint8_t line = 2;
        bool comp = false;
        uint16_t bearing = 0;
        if (hp) {
            if (own) {
                static const char *const cp[8] = { "N", "NE", "E", "SE", "S", "SW", "W", "NW" };
                uint32_t m; uint16_t deg;
                dist_bear(ola, olo, la, lo, &m, &deg);
                bearing = deg;
                comp = true;
                if (m >= 1000)
                    sprintf(s, "pos:%ukm %s%u%c", (unsigned)(m / 1000), cp[((deg + 22u) / 45u) % 8u], (unsigned)deg, 0x7F);
                else
                    sprintf(s, "pos:%um %s%u%c", (unsigned)m, cp[((deg + 22u) / 45u) % 8u], (unsigned)deg, 0x7F);
            } else {
                strcpy(s, "pos:unlock");
            }
            UI_PrintStringSmallNormal(s, 0, 0, line++);
            char a[16];
            fmt_deg(a, lo, 'E', 'W');
            sprintf(s, "lon:%s", a);
            UI_PrintStringSmallNormal(s, 0, 0, line++);
            fmt_deg(a, la, 'N', 'S');
            sprintf(s, "lat:%s", a);
            UI_PrintStringSmallNormal(s, 0, 0, line++);
        }
        /* message text or comment on the remaining rows */
        const bool msg = tlen && txt[0] == ':';
        const char *c = (msg && tlen > 10) ? txt + 10 : (hp ? comment(f, n) : txt);
        const char *end = (const char *)f + n;
        const uint8_t w = comp ? 15u : W_TXT;
        while (c && c < end && line < 7) {
            uint8_t k = 0;
            while (c < end && k < w) {
                const char ch = *c++;
                if (msg && ch == '{') { c = end; break; }
                s[k++] = (ch >= ' ' && ch <= '~') ? ch : '.';
            }
            s[k] = 0;
            if (k) UI_PrintStringSmallNormal(s, 0, 0, line++);
            if (hp) break;                  /* stock: one comment line beside the compass */
        }
        if (comp)
            draw_compass(bearing);
    } else {
        if (gRec.utc) {
            k10_tm_t tm;
            K10_Clock_Split(K10_Clock_ToLocal(gRec.utc), &tm);
            sprintf(s, "t:%04u-%02u-%02u %02u:%02u:%02u", tm.year, tm.month, tm.day, tm.hour, tm.min, tm.sec);
        } else {
            strcpy(s, "t:--");
        }
        UI_PrintStringSmallNormal(s, 0, 0, 2);
        const uint16_t first = (uint16_t)(gPopPage - 1u) * 4u;   /* "TEXT:" + info, 4 lines a page */
        for (uint8_t r = 0; r < 4; r++) {
            const uint16_t ln = first + r;
            uint8_t k = 0;
            for (uint16_t i = 0; i < W_TXT; i++) {
                const uint16_t pos = (uint16_t)(ln * W_TXT + i);
                char ch;
                if (pos < 5u) ch = "TEXT:"[pos];
                else if (pos - 5u < tlen) ch = txt[pos - 5u];
                else break;
                s[k++] = (ch >= ' ' && ch <= '~') ? ch : '.';
            }
            s[k] = 0;
            if (!k) break;
            UI_PrintStringSmallNormal(s, 0, 0, (uint8_t)(3 + r));
        }
    }
}

/* list: one line per entry, 6 a screen; '>' + R/T + call, age on the right */
static void age_text(uint32_t utc, char *o)
{
    const uint32_t now = K10_Clock_Utc();
    if (!utc || !now) { strcpy(o, "--"); return; }
    const uint32_t min = now > utc ? (now - utc) / 60u : 0u;
    const unsigned d = (unsigned)(min / 1440u), h = (unsigned)(min / 60u % 24u), m = (unsigned)(min % 60u);
    if (d)      sprintf(o, "%uD%uh", d > 99u ? 99u : d, h);
    else if (h) sprintf(o, "%uh%um", h, m);
    else        sprintf(o, "%um", m);
}

static void draw_list(void)
{
    char s[16];
    if (gLogCount == 0) {
        UI_PrintStringSmallNormal("LIST EMPTY", 0, 127, 3);
        return;
    }
    for (uint8_t k = 0; k < 6; k++) {
        const uint16_t i = (uint16_t)(gPopIdx / 6u * 6u + k);
        uint16_t n;
        if (!rec(i, &n))
            break;
        const bool sel = i == gPopIdx;
        void (*const print)(const char *, uint8_t, uint8_t, uint8_t) =
            sel ? UI_PrintStringSmallBold : UI_PrintStringSmallNormal;
        s[0] = sel ? '>' : ' ';
        s[1] = gRec.dir == 'T' ? 'T' : 'R';
        s[2] = 0;
        print(s, 0, 0, k);
        gRec.call[11] = 0;
        print(gRec.call, 16, 0, k);
        age_text(gRec.utc, s);
        print(s, (uint8_t)(127u - (sel ? 7u : FONT_SMALL_PITCH) * strlen(s)), 0, k);
    }
    sprintf(s, "%u/%u", (unsigned)(gPopIdx + 1u), (unsigned)gLogCount);
    GUI_DisplaySmallest(s, (uint8_t)(128u - 4u * strlen(s)), 50, false, true);
}

/* the whole frame as text lines: "SRC>DST:" then the info field from a new line */
static uint16_t log_line(const uint8_t *f, uint16_t n, uint16_t line, char *o)
{
    char head[40], src[12], dst[12];
    addr_text(f + 7, src);
    addr_text(f, dst);
    sprintf(head, "%s>%s:", src, dst);
    const uint16_t hl = (uint16_t)((strlen(head) + W_TXT - 1u) / W_TXT);
    uint16_t tl;
    const char *txt = info_field(f, n, &tl);
    const uint16_t lines = (uint16_t)(hl + (tl + W_TXT - 1u) / W_TXT);
    if (o) {
        o[0] = 0;
        if (line < hl) {
            strncpy(o, head + line * W_TXT, W_TXT);
            o[W_TXT] = 0;
        } else if (line < lines) {
            const uint16_t p = (uint16_t)((line - hl) * W_TXT);
            uint8_t k = 0;
            for (; k < W_TXT && p + k < tl; k++)
                o[k] = (txt[p + k] >= ' ' && txt[p + k] <= '~') ? txt[p + k] : '.';
            o[k] = 0;
        }
    }
    return lines;
}

static void draw_log_detail(void)
{
    char s[32];
    uint16_t n;
    sprintf(s, "LOG %u/%u", (unsigned)(gPopIdx + 1), (unsigned)gLogCount);
    UI_PrintStringSmallBold(s, 0, 0, 0);
    if (!rec(gPopIdx, &n))
        return;
    const char dir = gRec.dir == 'T' ? 'T' : 'R';
    gRec.call[11] = 0;
    if (gRec.utc) {
        k10_tm_t tm;
        K10_Clock_Split(K10_Clock_ToLocal(gRec.utc), &tm);
        sprintf(s, "%02u-%02u", tm.month, tm.day);
        UI_PrintStringSmallNormal(s, 128 - 5 * FONT_SMALL_PITCH, 0, 0);
        uint8_t m = (uint8_t)sprintf(s, "%c %s", dir, gRec.call);
        while (m < 12) s[m++] = ' ';
        sprintf(s + m, "%02u:%02u:%02u", tm.hour, tm.min, tm.sec);
    } else {
        sprintf(s, "%c %s", dir, gRec.call);
    }
    UI_PrintStringSmallNormal(s, 0, 0, 1);
    const uint16_t lines = log_line(gRec.frame, n, 0, NULL);
    for (uint8_t r = 0; r < 5; r++) {
        const uint16_t v = (uint16_t)((gPopPage - 1u) * 5u + r);   /* page 0 is the detail */
        if (v >= lines) break;
        log_line(gRec.frame, n, v, s);
        UI_PrintStringSmallNormal(s, 0, 0, (uint8_t)(2 + r));
    }
}

bool K10_APRS_PopupActive(void) { return gPop != 0; }

void K10_APRS_DrawPopup(void)
{
    UI_DisplayClear();
    if (gPop == 4) {
        draw_list();
    } else if (gPop == 5 && gPopPage) {
        draw_log_detail();
    } else {
        gPopHis = gPop == 5;
        draw_detail();
    }
    ST7565_BlitFullScreen();
}

static void pop_show(uint8_t state, uint16_t idx, bool his, uint8_t t500)
{
    if (state != 3 || idx != gPopIdx) gPopPage = 0;
    gPop = state;
    gPopIdx = idx;
    gPopHis = his;
    gPop500ms = t500;
    gUpdateDisplay = true;
}

/* main-screen key hook: true = consumed. K10 left = KEY_DOWN, right = KEY_UP. */
bool K10_APRS_PopupKey(KEY_Code_t key, bool pressed, bool held)
{
    if (!gPop)
        return false;
    if (!pressed || held)
        return true;
    uint16_t n;
    if (gPop == 4) {                              /* the list */
        if (key == KEY_UP && gPopIdx + 1u < gLogCount)  gPopIdx++;   /* right: older */
        else if (key == KEY_DOWN && gPopIdx > 0)        gPopIdx--;   /* left: newer */
        else if (key == KEY_MENU && gLogCount) { gPop = 5; gPopPage = 0; }
        else if (key == KEY_EXIT || key == KEY_PTT) { pop_show(0, 0, false, 0); return key != KEY_PTT; }
        gUpdateDisplay = true;
        return true;
    }
    if (gPop == 5) {                              /* an entry: detail, then 5 text lines a screen */
        const uint16_t lines = rec(gPopIdx, &n) ? log_line(gRec.frame, n, 0, NULL) : 0;
        if (key == KEY_UP) {
            if (gPopPage * 5u < lines) gPopPage++;
            else if (gPopIdx + 1u < gLogCount) { gPopIdx++; gPopPage = 0; }
        } else if (key == KEY_DOWN) {
            if (gPopPage) gPopPage--;
            else if (gPopIdx > 0) { gPopIdx--; gPopPage = 0; }
        } else if (key == KEY_MENU || key == KEY_EXIT) {
            gPop = 4;
        } else if (key == KEY_PTT) {
            pop_show(0, 0, false, 0);
            return false;
        }
        gUpdateDisplay = true;
        return true;
    }
    /* the popup of a received frame */
    gPop500ms = 60;                               /* a key keeps it up (30 s) */
    if (key == KEY_UP || key == KEY_DOWN) {       /* right / left: text pages */
        if (key == KEY_DOWN) { if (gPopPage) gPopPage--; }
        else if (rec(gPopIdx, &n)) {
            uint16_t tl;
            info_field(gRec.frame, n, &tl);
            if (gPopPage + 1u < text_pages(tl)) gPopPage++;
        }
        gUpdateDisplay = true;
        return true;
    }
    pop_show(0, 0, false, 0);
    return key != KEY_PTT;                        /* PTT closes it and still keys up */
}

void K10_APRS_ShowHistory(void)
{
    pop_show(4, 0, true, 0);
}

void K10_APRS_PopupTick500ms(void)
{
    if (gPop == 3 && gPop500ms && --gPop500ms == 0)
        pop_show(0, 0, false, 0);
}

static void pop_show_rx(void)
{
    if (gScreenToDisplay != DISPLAY_MAIN || gPop == 4 || gPop == 5)
        return;                                   /* browsing the history: leave it */
    gPopPage = 0;
    pop_show(3, 0, false, 12);                    /* stock: 12 x 500 ms */
}
