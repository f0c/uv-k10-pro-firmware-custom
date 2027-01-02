/* UV-K10 Pro resident APRS, see k10_aprs.h. The log, the parsers, the distance
 * and the last-station rows come from the companion K10 BLE firmware
 * (app/k10_aprs.c there); the log moved from stock 0x22000 to its own ring
 * and records the direction. */
#include <string.h>
#include "app/k10_aprs.h"
#include "app/k10_rflog.h"
#include "app/k10_track.h"
#include "app/k10_audio.h"
#include "app/k10_aprs_rx.h"
#include "app/k10_clock.h"
#include "app/k10_gps.h"
#include "app/uart.h"
#include "apps/app_api.h"
#include "apps/aprs_profile.h"
#include "driver/backlight.h"
#include "driver/py25q16.h"
#include "driver/st7565.h"
#include "driver/system.h"
#include "external/printf/printf.h"
#include "functions.h"
#include "misc.h"
#include "k10_lang.h"
#include "app/action.h"
#include "app/k10_proto.h"
#include "app/app.h"
#include "app/chFrScanner.h"
#include "app/scanner.h"
#include "apps/app_overlay.h"
#include "driver/bk4819.h"
#include "driver/bk1080.h"
#include "driver/gpio.h"
#include "frequencies.h"
#include "radio.h"
#include "scheduler.h"
#include "settings.h"
#include "ui/helper.h"
#include "ui/inputbox.h"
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
static uint8_t  gLevel[8];  /* -dBm of the frames received since power-on, by seq: not in the record */
static uint32_t gHeard;     /* frames received since power-on */
static uint16_t gPop;       /* 10 ms ticks the popup stays, 0 = none */
static uint32_t gPopSeq;    /* the record it shows: our ACK is logged after it */
static const char *gPopMsg; /* or this line instead */
static bool     gUnseen;
static uint8_t  gPopPage, gPopPages;    /* the page shown: the text, the rest of it, then path and time */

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
        PY25Q16_ReadBuffer(LOG_BASE + (uint32_t)i * LOG_SLOT, &gRec, 24);
        const uint32_t seq = gRec.seq;          /* the padding: not what another firmware left here */
        if (seq == 0xFFFFFFFFu || (seq % LOG_SLOTS) != i || (gRec.pad[0] & gRec.pad[1] & gRec.pad[2]) != 0xFFu)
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
     * ring is full), every append is then a plain page program. Physical calls
     * without the sector cache: APRS TX / APRS RX log frames while they run,
     * and the cache is then their code (the log is above 0x20000: no bank map). */
    if ((slot % (4096u / LOG_SLOT)) == 0) {
        PY25Q16_SectorErasePhysical(LOG_BASE + (uint32_t)slot * LOG_SLOT);
        if (gLogCount > LOG_SLOTS - 4096u / LOG_SLOT)
            gLogCount = LOG_SLOTS - 4096u / LOG_SLOT;
    }
    PY25Q16_WriteBufferPhysical(LOG_BASE + (uint32_t)slot * LOG_SLOT, &r, sizeof(r));
    gLevel[r.seq % sizeof(gLevel)] = 0;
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
/* microdegrees from degrees and 1/100 minutes */
static __attribute__((noinline)) int32_t udeg(uint32_t deg, uint32_t hun)
{
    return (int32_t)(deg * 1000000u + hun * 10000u / 60u);
}

/* "ddmm.hhN" (nd = 2) or "dddmm.hhE" (nd = 3), a space is a 0; north / east positive */
static __attribute__((noinline)) bool parse_axis(const char *s, uint8_t nd, int32_t *out)
{
    uint32_t v = 0;
    for (uint8_t i = 0; i < nd + 5u; i++) {
        char c = s[i];
        if (i == nd + 2u) {
            if (c != '.') return false;
            continue;
        }
        if (c == ' ') c = '0';
        if (c < '0' || c > '9') return false;
        v = v * 10u + (uint32_t)(c - '0');
    }
    const char h = s[nd + 5u];
    const bool lat = nd == 2u;
    if (h != (lat ? 'N' : 'E') && h != (lat ? 'S' : 'W')) return false;
    const uint32_t hun = v % 10000u;
    const int32_t r = udeg(v / 10000u, hun);
    if (hun >= 6000u || r > (lat ? 90000000 : 180000000)) return false;
    *out = h > 'N' ? -r : r;                /* S, W */
    return true;
}

static bool parse_plain(const char *s, int32_t *lat, int32_t *lon)
{
    return parse_axis(s, 2, lat) && parse_axis(s + 9, 3, lon);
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
    uint32_t v = 0;
    uint8_t hi = 0;                         /* P..Y: north, longitude + 100, west */
    if (n < 4) return false;
    for (uint8_t i = 1; i < 4; i++)
        if ((uint8_t)(info[i] - 28) > 99u) return false;
    for (uint8_t i = 0; i < 6; i++) {
        uint8_t c = dst[i] >> 1;
        hi = (uint8_t)(hi << 1 | (c >= 'P'));
        if (c == 'K' || c == 'L' || c == 'Z' || c == ' ') c = '0';
        if (c >= 'P') c -= 'P' - '0';
        else if (c >= 'A') c -= 'A' - '0';
        if (c < '0' || c > '9') return false;
        v = v * 10u + c - '0';
    }
    const int32_t la = udeg(v / 10000u, v % 10000u);
    if (v % 10000u >= 6000u || la > 90000000) return false;
    int deg = (uint8_t)info[1] - 28;
    if (hi & 2u) deg += 100;
    if (deg >= 180 && deg <= 189) deg -= 80;
    else if (deg >= 190 && deg <= 199) deg -= 190;
    int min = (uint8_t)info[2] - 28;
    if (min >= 60) min -= 60;
    const int32_t lo = udeg((uint32_t)deg, (uint32_t)(min * 100 + (uint8_t)info[3] - 28));
    *lat = hi & 4u ? la : -la;
    *lon = hi & 1u ? -lo : lo;
    return true;
}

/* where the info field starts (n or more: none) */
static uint16_t info_at(const uint8_t *f, uint16_t n)
{
    uint16_t p = 14;
    if (!(f[13] & 1)) {
        while (p + 7 <= n) { const bool last = f[p + 6] & 1; p += 7; if (last) break; }
    }
    return p + 2;
}

static bool decode_pos(const uint8_t *f, uint16_t n, int32_t *lat, int32_t *lon)
{
    const uint16_t p = info_at(f, n);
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

int32_t K10_APRS_CosQ15(int32_t lat_ude)
{
    if (lat_ude < 0) lat_ude = -lat_ude;
    const int32_t hi = (lat_ude / 1000) * 572;
    const int32_t x = hi / 1000 + ((hi % 1000) * 1000 + (lat_ude % 1000) * 572) / 1000000;
    const int32_t x2 = (x * x) >> 15;
    const int32_t x4 = (x2 * x2) >> 15;
    int32_t c = 32768 - x2 / 2 + x4 / 24 - ((x4 * x2) >> 15) / 720;
    return c < 0 ? 0 : c;
}

static void dist_bear(int32_t la1, int32_t lo1, int32_t la2, int32_t lo2, uint32_t *m, uint8_t *dir)
{
    const int32_t dy = (la2 - la1) / 100;
    int32_t dlo = lo2 - lo1;
    if (dlo > 180000000) dlo -= 360000000;
    if (dlo < -180000000) dlo += 360000000;
    const int32_t c = K10_APRS_CosQ15((la1 + la2) / 2);
    const int32_t q = dlo / 100, aq = q < 0 ? -q : q;
    const int32_t lo = (aq & 0x7FFF) * c;
    const int32_t dx = q < 0 ? -((aq >> 15) * c + ((lo + 0x7FFF) >> 15)) : (aq >> 15) * c + (lo >> 15);
    const uint32_t ax = (uint32_t)(dx < 0 ? -dx : dx), ay = (uint32_t)(dy < 0 ? -dy : dy);
    uint32_t d4;
    if (ax < 46000u && ay < 46000u) d4 = isqrt(ax * ax + ay * ay);
    else d4 = isqrt((ax / 16) * (ax / 16) + (ay / 16) * (ay / 16)) * 16;
    *m = d4 * 11u + d4 * 1195u / 10000u;
    /* one of 8 directions, 0 = N clockwise: tan 22.5 deg = 29 / 70 */
    if (ax * 70u < ay * 29u)      *dir = dy < 0 ? 4 : 0;
    else if (ay * 70u < ax * 29u) *dir = dx < 0 ? 6 : 2;
    else                             *dir = dx < 0 ? (dy < 0 ? 5 : 7) : (dy < 0 ? 3 : 1);
}

static void dist_text(int32_t la, int32_t lo, char *dist)
{
    static const char *const cp[8] = { "N", "NE", "E", "SE", "S", "SW", "W", "NW" };
    int32_t ola, olo;
    dist[0] = 0;
    if (!K10_GPS_BestPos(&ola, &olo))
        return;                             /* no own position: no distance */
    uint32_t m; uint8_t dir;
    dist_bear(ola, olo, la, lo, &m, &dir);
    const char *c = cp[dir];
    if (m < 1000u)          sprintf(dist, "%s%um", c, (unsigned)m);
    else if (m < 100000u)   sprintf(dist, "%s%u.%ukm", c, (unsigned)(m / 1000u), (unsigned)(m / 100u % 10u));
    else                    sprintf(dist, "%s%ukm", c, (unsigned)(m / 1000u));
}

/* ------------------------------------------- last two stations (main screen) */
static struct { bool seeded; uint8_t n; char call[2][12]; int32_t la[2], lo[2]; } gLast;

static void last_take(const char *call, int32_t la, int32_t lo)
{
    if (gLast.n) {                          /* shift newest down without callsign dedup */
        memcpy(gLast.call[1], gLast.call[0], 12);
        gLast.la[1] = gLast.la[0]; gLast.lo[1] = gLast.lo[0];
    }
    if (gLast.n < 2) gLast.n++;
    strcpy(gLast.call[0], call);
    gLast.la[0] = la; gLast.lo[0] = lo;
}

bool K10_APRS_LastRow(uint8_t k, char *call, char *dist)
{
    if (!gLast.seeded) {                    /* after power-on: the two newest received */
        log_rec_t *const rp = &gRec;        /* packets with a position, from the log */
        #define r (*rp)
        gLast.seeded = true;
        uint16_t n;
        for (uint16_t i = 0; i < gLogCount && gLast.n < 2u && i < 64u; i++) {
            int32_t la, lo;
            if (!log_get(i, &r, &n))
                break;
            if (r.dir == 'T' || !decode_pos(r.frame, n, &la, &lo))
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

/* ------------------------------------- automatic ACK, background beacon, jobs */
/* After upstream's resident APRS (app/aprs.c), on this port's receiver and log. The app
 * APRS builds and sends every frame: itself while it is open (TAKE_ACK), else as a silent
 * service started from here with one job.
 * ACK (menu AprsAk): a message for this station with an identifier is answered
 * "ackNNNNN", once in 30 s for the same one, dropped after 30 s without a clear channel.
 * Only on a simplex channel: the answer goes where the message was heard.
 * Beacon (menu AprsBn): at the interval set on the APRS TX screen.
 * Phone (menu AprsPh): a frame it gave (0x02DD), kept in flash, dropped after 30 s too. */
#define ACK_REPEAT 3000u                /* 10 ms */
#define ACK_EXPIRE 3000u
#define ACK_CLEAR  30u
#define ACK_SLOT   10u
#define JOB_RETRY  500u
static struct {
    bool     ack, beacon;               /* waiting to be sent */
    uint8_t  phone, phone_len;          /* the phone's frame: PH_*, its length */
    uint32_t phone_end, polled;         /* until when; when the open app APRS last asked for one */
    uint8_t  job;                       /* APP_APRS_TX_JOB_*: the silent service runs, 0 = no */
    bool     taken, sent;
    uint32_t due, expires, heard;       /* heard: when the last message came, 0 = none */
    uint8_t  to[7], id_len, id[5];      /* its sender's address, its identifier */
    uint8_t  acked;                     /* the newest frame is "ackNN" for us: NN, else 0 */
    uint8_t  minutes;                   /* the beacon's interval as last seen, 0 = off */
    uint32_t beaconDue, look, last;
} gTx;

enum { PH_NONE, PH_WAIT, PH_SENT, PH_DROPPED, PH_TAKEN };
static uint32_t tx_now(void) { return SCHEDULER_GetTick10ms(); }

/* "CALL-SS" into an address field, without its end bit */
static void addr_put(uint8_t *o, const char *s)
{
    uint8_t ssid = 0;
    for (uint8_t i = 0; i < 6; i++)
        *o++ = (uint8_t)((*s && *s != '-' ? *s++ : ' ') << 1);
    if (*s == '-')
        while (*++s >= '0' && *s <= '9')
            ssid = (uint8_t)(ssid * 10u + (uint8_t)(*s - '0'));
    *o = (uint8_t)(0x60u | (ssid & 15u) << 1);
}

/* a message for this station? */
static void message_look(const uint8_t *f, uint16_t n)
{
    uint16_t p = info_at(f, n);
    uint8_t to[7], route, k;
    char own[12];
    gTx.acked = 0;
    memcpy(to, f + 7, sizeof(to));
    if (p < n && f[p] == '}') {         /* from the Internet: "}SENDER>PATH:" before the message */
        char call[10];
        for (k = 0, p++; p < n && f[p] != '>'; p++)
            if (k < 9) call[k++] = (char)f[p];
        call[k] = 0;
        addr_put(to, call);
        while (p < n && f[p] != ':') p++;
        p++;
    }
    if (p + 13u > n || f[p] != ':' || f[p + 10] != ':' || !APP_AprsStation(own, &route))
        return;
    uint8_t a[7];
    addr_put(a, own);
    a[6] |= (uint8_t)((route & 15u) << 1);
    for (k = addr_text(a, own); k < 9; k++)
        own[k] = ' ';
    if (memcmp(f + p + 1, own, 9) != 0)
        return;
    p += 11;
    if (p + 5u <= n && !memcmp(f + p, "ack", 3)) {
        const uint8_t t = (uint8_t)(f[p + 3] - '0'), u = (uint8_t)(f[p + 4] - '0');
        if (t < 10u && u < 10u)
            gTx.acked = (uint8_t)(t * 10u + u);
    }
    if (!(SETTINGS_FetchAprsOptions() & APRS_OPT_ACK) ||
        gRxVfo->pRX->Frequency != gTxVfo->pTX->Frequency)
        return;
    uint8_t id[5];                      /* after the last '{', up to 5 characters or a '}' */
    uint16_t at = 0;
    for (; p < n; p++)
        if (f[p] == '{') at = p + 1u;
    if (!at)
        return;                         /* no answer wanted, or an ack itself */
    for (k = 0; k < 5 && at < n && f[at] > ' ' && f[at] < 0x7F && f[at] != '}'; at++)
        id[k++] = f[at];
    const uint32_t now = tx_now();
    to[6] &= 0x1Eu;                     /* the SSID alone: the other bits change on the way */
    if (!k || (gTx.heard && now - gTx.heard < ACK_REPEAT && k == gTx.id_len &&
               !memcmp(id, gTx.id, k) && !memcmp(to, gTx.to, sizeof(to))))
        return;
    memcpy(gTx.to, to, sizeof(to));
    memcpy(gTx.id, id, k);
    gTx.id_len  = k;
    gTx.heard   = now | 1u;
    gTx.expires = now + ACK_EXPIRE;
    gTx.due     = now + ACK_CLEAR;
    gTx.ack     = true;
}

/* too late, or the app that took it is gone without a word */
static void phone_clock(uint32_t now)
{
    if ((gTx.phone == PH_WAIT || gTx.phone == PH_TAKEN) && (int32_t)(now - gTx.phone_end) >= 0)
        gTx.phone = PH_DROPPED;
}

/* Channel access as upstream: clear for 300 ms, then one chance in four per 100 ms. */
static bool channel_clear(void)
{
    const uint32_t now = tx_now();
    if (gTx.ack && (int32_t)(now - gTx.expires) >= 0)
        gTx.ack = false;
    phone_clock(now);
    if (!gTx.ack && !gTx.beacon && gTx.phone != PH_WAIT)
        return false;
    if ((BK4819_ReadRegister(BK4819_REG_0C) & 2u) || ARX_Busy()) {      /* squelch open */
        gTx.due = now + ACK_CLEAR;
        return false;
    }
    if ((int32_t)(now - gTx.due) < 0)
        return false;
    if ((BK4819_ReadRegister(BK4819_REG_67) ^ now) & 3u) {
        gTx.due = now + ACK_SLOT;
        return false;
    }
    return true;
}

static bool tx_allowed(void)
{
    return gBatteryDisplayLevel != 0 && gBatteryDisplayLevel <= 6 && !gPttIsPressed && !GPIO_IsPttPressed() &&
           gTxVfo->Modulation == MODULATION_FM &&
           !TX_refused(gTxVfo->pTX->Frequency, gTxVfo->TX_LOCK);
}

static int32_t job_fill(app_aprs_tx_job_t *o, uint8_t kind)
{
    memset(o, 0, sizeof(*o));
    o->kind = kind;
    if (kind == APP_APRS_TX_JOB_ACK) {
        o->id_len = gTx.id_len;
        memcpy(o->source, gTx.to, sizeof(o->source));
        memcpy(o->id, gTx.id, sizeof(o->id));
    } else if (kind == APP_APRS_TX_JOB_PHONE) {
        o->id_len = gTx.phone_len;
        gTx.phone = PH_TAKEN;
        gTx.phone_end = tx_now() + JOB_RETRY;
    }
    return (int32_t)sizeof(*o);
}

static bool job_run(uint8_t kind)
{
    gTx.job   = kind;
    gTx.taken = gTx.sent = false;
    const bool ok = APP_RunNamedService(APRS_APP_NAME) == APP_OK && gTx.sent;
    gTx.job   = 0;
    gTx.last  = tx_now();
    if (kind == APP_APRS_TX_JOB_BEACON)
        K10_TRACK_Beaconed();
    if (kind == APP_APRS_TX_JOB_PHONE && gTx.phone != PH_SENT)
        gTx.phone = PH_DROPPED;
    gUpdateStatus  = true;
    gUpdateDisplay = true;
    return ok;
}

/* side-key action "APRS": one beacon, now; the screen says for 2 s what became of it */
bool K10_APRS_Beacon(void)
{
    char own[8];
    uint8_t route;
    bool ok = false;
    if (gScanStateDir != SCAN_OFF || K10_PROTO_CalTxActive())
        gPopMsg = "STOP THE SCAN";
    else if (!APP_OverlayShortcutInstalled(APP_SHORTCUT_APRS))
        gPopMsg = "INSTALL APP APRS";
    else if (!APP_AprsStation(own, &route))
        gPopMsg = "SET MyCall (MENU)";
    else if (!tx_allowed())
        gPopMsg = "NO TX HERE";
    else {
        K10_PROTO_Wake();
        ok = job_run(APP_APRS_TX_JOB_BEACON);
        gPopMsg = ok ? "BEACON SENT" : "NOT SENT";
    }
    gPop = 200;
    gPopPage = 0;
    gUpdateDisplay = true;
    return ok;
}

uint8_t K10_APRS_Phone(const uint8_t *f, uint16_t n, uint8_t *state)
{
    char own[12];
    uint8_t a[7], route, r = K10_PHONE_OK;
    phone_clock(tx_now());
    if (!n)
        ;
    else if (gTx.phone == PH_WAIT || gTx.phone == PH_TAKEN)
        r = K10_PHONE_BUSY;
    else if (!(SETTINGS_FetchAprsOptions() & APRS_OPT_PHONE))
        r = K10_PHONE_OFF;
    else if (n > APP_K10_APRS_OUT_MAX || n < 17u || info_at(f, n) >= n)
        r = K10_PHONE_FRAME;
    else if (APP_OverlayRunning() ? !gTx.polled || tx_now() - gTx.polled > 200u : !APP_OverlayShortcutInstalled(APP_SHORTCUT_APRS))
        r = APP_OverlayRunning() ? K10_PHONE_IN_APP : K10_PHONE_NO_APP;
    else if (!APP_AprsStation(own, &route) || (addr_put(a, own), memcmp(a, f + 7, 6) != 0))
        r = K10_PHONE_CALL;
    else if (!tx_allowed())
        r = K10_PHONE_NO_TX;
    else {
        /* past the sector cache, an app may run in it */
        PY25Q16_SectorErasePhysical(APP_K10_APRS_OUT);
        PY25Q16_WriteBufferPhysical(APP_K10_APRS_OUT, f, n);
        gTx.phone     = PH_WAIT;
        gTx.phone_len = (uint8_t)n;
        gTx.phone_end = tx_now() + ACK_EXPIRE;
        gTx.due       = tx_now() + ACK_CLEAR;
    }
    *state = gTx.phone == PH_TAKEN ? PH_WAIT : gTx.phone;
    return r;
}

static void beacon_clock(uint32_t now)
{
    const bool back = now - gTx.last > 200u;        /* an app ran, or the first time: the interval anew */
    gTx.last = now;
    if (!back && (int32_t)(now - gTx.look) < 0)
        return;
    gTx.look = now + 500u;
    const uint8_t m = SETTINGS_FetchAprsOptions() & APRS_OPT_BEACON ? APP_AprsInterval() : 0u;
    if (back || m != gTx.minutes) {
        gTx.minutes   = m;
        gTx.beaconDue = now + m * 6000u;
        gTx.beacon    = false;
    }
    if (m == APRS_SMART ? K10_TRACK_BeaconDue() : m && (int32_t)(now - gTx.beaconDue) >= 0) {
        gTx.beaconDue = now + m * 6000u;
        gTx.beacon    = true;
        gTx.due       = now + ACK_CLEAR;
    }
}

void K10_APRS_AckPoll(void)
{
    beacon_clock(tx_now());
    if (!gTx.ack && !gTx.beacon && gTx.phone != PH_WAIT)
        return;
    if (gCurrentFunction == FUNCTION_POWER_SAVE) {      /* the chip sleeps: its squelch says nothing */
        K10_PROTO_Wake();
        gTx.due = tx_now() + ACK_CLEAR;
        return;
    }
    if (!channel_clear())
        return;
    const bool split = gRxVfo->pRX->Frequency != gTxVfo->pTX->Frequency;    /* dual watch: on the other channel now */
    if (gScreenToDisplay != DISPLAY_MAIN || SerialConfigInProgress() || gScanStateDir != SCAN_OFF ||
        gInputBoxIndex || gWasFKeyPressed || K10_PROTO_CalTxActive() ||
        gCurrentFunction != FUNCTION_FOREGROUND || !tx_allowed() || (gTx.ack && split)) {
        gTx.due = tx_now() + ACK_CLEAR;
        return;
    }
    const bool ack = gTx.ack, phone = !ack && gTx.phone == PH_WAIT;
    const bool ok = job_run(ack ? APP_APRS_TX_JOB_ACK : phone ? APP_APRS_TX_JOB_PHONE : APP_APRS_TX_JOB_BEACON);
    if (phone)
        ;                               /* job_run says what became of it */
    else if (ack)
        gTx.ack = false;                /* also if the app is not installed, or MyCall is no callsign */
    else
        gTx.beacon = false;             /* else at the next interval */
    if (!ok)
        gTx.due = tx_now() + JOB_RETRY;
}

/* ---------------------------------------------------------------------- RX */
/* a frame received, without FCS: here or in an app */
static void rx_frame(const uint8_t *f, uint16_t n)
{
    const int16_t dbm = BK4819_GetRSSI_dBm();
    UART_K10_ForwardAprs(f, n);             /* stock 0x02E1 to the phone */
    K10_APRS_Log('R', f, n);
    gLevel[gLogSeq % sizeof(gLevel)] = dbm < 0 ? (uint8_t)-dbm : 0u;
    gHeard++;
    message_look(f, n);
    int32_t la, lo;
    if (decode_pos(f, n, &la, &lo)) {
        char c[12];
        addr_text(f + 7, c);
        last_take(c, la, lo);
    }
}

static bool rx_take(void)
{
    const uint16_t n = ARX_Pending();       /* bytes with the 2 FCS bytes */
    if (!n)
        return false;
    uint8_t f[ARX_MAX];
    const uint16_t copy_n = n <= ARX_MAX ? n : ARX_MAX;
    memcpy(f, ARX_Frame(), copy_n);
    ARX_Release();                          /* free RX slot before BLE/Flash I/O */
    if (copy_n < 18u)
        return false;
    rx_frame(f, (uint16_t)(copy_n - 2u));
    return true;
}

void K10_APRS_Service10ms(void)
{
    if (gPop && --gPop == 0)
        gUpdateDisplay = true;
    if (!rx_take())
        return;
    gUpdateDisplay = true;                  /* the main-screen lines */
    gUnseen = true;
    gUpdateStatus = true;
    if (gPop && gPopPage)
        return;                             /* the one before is being read */
    gPopSeq = gLogSeq;
    if (gScreenToDisplay == DISPLAY_MAIN && !gInputBoxIndex && !gWasFKeyPressed) {
        gPop = 600;                         /* 6 s, from the newest frame */
        gPopMsg = NULL;
        gPopPage = 0;
        BACKLIGHT_TurnOn();
    }
}

/* ------------------------------------------- the service aprs_ctl of the app APRS */
/* The app's log is the received part of ours: record `back` of it (0 the newest) into
 * *out, or with out NULL the number of them. */
static int32_t rx_log(uint16_t back, app_aprs_frame_t *out)
{
    int32_t k = 0;
    if (out)
        out->len = 0;
    for (uint16_t i = 0; i < gLogCount && i <= gLogSeq; i++) {
        struct { uint32_t seq, utc; char call[12]; uint8_t dir; } h;
        const uint32_t seq = gLogSeq - i;
        PY25Q16_ReadBuffer(LOG_BASE + (seq % LOG_SLOTS) * LOG_SLOT, &h, sizeof(h));
        if (h.seq != seq)
            break;
        if (h.dir == 'T')
            continue;
        if (!out || k++ < back) {
            k += !out;
            continue;
        }
        uint16_t n;
        if (!log_get(i, &gRec, &n))
            break;
        if (!gTx.job)                       /* read on the screen, not to send */
            gUnseen = false;
        uint16_t crc = 0xFFFFu;
        memcpy(out->buf, gRec.frame, n);
        for (uint16_t b = 0; b < n; b++) {
            crc ^= out->buf[b];
            for (uint8_t j = 0; j < 8u; j++)
                crc = (uint16_t)(crc & 1u ? crc >> 1 ^ 0x8408u : crc >> 1);
        }
        crc = (uint16_t)~crc;
        out->buf[n]      = (uint8_t)crc;
        out->buf[n + 1u] = (uint8_t)(crc >> 8);
        out->len  = (uint16_t)(n + 2u);
        out->rssi = i < sizeof(gLevel) ? (int16_t)-gLevel[seq % sizeof(gLevel)] : 0;    /* 0: not known */
        return out->len;
    }
    return out ? APP_APRS_ERROR : k;
}

int32_t K10_APRS_Ctl(uint8_t op, uint32_t arg, void *out)
{
    switch (op) {
    case APP_APRS_POLL:
        if (arg & APP_APRS_POLL_RESET_RX)
            K10_AUDIO_Decode(false);
        K10_AUDIO_Decode(true);
        rx_take();
        return (int32_t)gHeard;
    case APP_APRS_BUSY:
        return ARX_Busy();
    case APP_APRS_COUNT:
        return rx_log(0, NULL);
    case APP_APRS_READ:
        return arg < LOG_SLOTS && out ? rx_log((uint16_t)arg, out) : APP_APRS_ERROR;
    case APP_APRS_CLEAR:
        for (uint32_t a = LOG_BASE; a < LOG_BASE + LOG_SLOTS * LOG_SLOT; a += 4096u)
            PY25Q16_SectorErasePhysical(a);
        gLogSeq   = 0;
        gLogCount = 0;
        gUnseen   = false;
        gLast.n   = 0;
        gTx.acked = 0;
        return 0;
    case APP_APRS_TX_JOB:
        if (!gTx.job || gTx.taken || !out)
            return APP_APRS_ERROR;
        gTx.taken = true;
        return job_fill(out, gTx.job);
    case APP_APRS_TX_GUARD:
        return gTx.job && gTx.taken && tx_allowed();
    case APP_APRS_TX_DONE:
        if (!gTx.job || !gTx.taken)
            return APP_APRS_ERROR;
        gTx.sent = arg != 0u;
        return 0;
    case APP_APRS_RX_STOP:
        K10_AUDIO_Decode(false);
        return 0;
    case APP_APRS_ACK_ID:
        return gTx.acked;
    case APP_APRS_TAKE_ACK:
        gTx.polled = tx_now();
        if ((!gTx.ack && gTx.phone != PH_WAIT) || gTx.job || !out || !tx_allowed() || !channel_clear())
            return APP_APRS_ERROR;
        if (gTx.ack) {
            gTx.ack = false;
            return job_fill(out, APP_APRS_TX_JOB_ACK);
        }
        return gTx.phone == PH_WAIT ? job_fill(out, APP_APRS_TX_JOB_PHONE) : APP_APRS_ERROR;
    }
    return APP_APRS_ERROR;
}

/* ------------------------------------------------------ the app's services */
int K10_APRS_AppService(uint8_t op, void *p, uint16_t n)
{
    switch (op) {
    case APP_K10_APRS_POSITION: {           /* unified priority: 1) GNSS fix, 2) BLE/phone, 3) stored fixed */
        int32_t la, lo;
        app_gps_position_t *o = (app_gps_position_t *)p;
        if (!K10_GPS_BestPos(&la, &lo))
            return 0;                       /* fallback: APRS TX keeps its stored fixed position */
        o->lat_cas = la / 25 * 9 + (la % 25) * 9 / 25;      /* x 0.36 without overflow */
        o->lon_cas = lo / 25 * 9 + (lo % 25) * 9 / 25;
        return 1;
    }
    case APP_K10_APRS_LOG_TX:               /* a frame the app sent, without FCS */
        K10_APRS_Log('T', (const uint8_t *)p, n);
        if (gTx.phone == PH_TAKEN)
            gTx.phone = PH_SENT;
        else if (gTx.job != APP_APRS_TX_JOB_ACK)
            K10_TRACK_Beaconed();
        return 1;
    case APP_K10_SI: {
        APP_PhoneSw();
        K10_AUDIO_App(!(n & APP_K10_SI_QUIET));
        if (n & APP_K10_SI_TUNED)
            K10_AUDIO_Hold(true);
        return K10_PROTO_SiService(p, n);
    }
#ifdef ENABLE_FMRADIO
    case APP_K10_FM: {
        if (n <= 63u)
            BK1080_WriteRegister(BK1080_REG_05_SYSTEM_CONFIGURATION2,
                                 (uint16_t)((BK1080_ReadRegister(BK1080_REG_05_SYSTEM_CONFIGURATION2) & 0xFFF0u) | n >> 2));
        ((uint8_t *)p)[0] = (uint8_t)BK1080_REG_10_GET_RSSI(BK1080_ReadRegister(BK1080_REG_10));
        ((uint8_t *)p)[1] = (uint8_t)BK1080_REG_07_GET_SNR(BK1080_ReadRegister(BK1080_REG_07));
        return 1;
    }
#endif
    case APP_K10_APRS_LOG_COUNT:
        return gLogCount;
    case APP_K10_TIME: {                    /* p = uint32_t: UTC Unix seconds and the zone */
        uint32_t *o = (uint32_t *)p;
        if (n == APP_K10_TIME_SET)
            K10_Clock_FromHost(o[0]);
        o[0] = K10_Clock_Valid() ? K10_Clock_Utc() : 0u;    /* never set: it counts from power-on */
        if (n >= 8u) o[1] = K10_Clock_ToLocal(0);
        return o[0] != 0;
    }
    case APP_K10_APRS_LOG_GET: {            /* n = index, 0 = newest */
        app_k10_aprs_rec_t *o = (app_k10_aprs_rec_t *)p;
        uint16_t len;
        if (!log_get(n, &gRec, &len))
            return 0;
        gUnseen = false;
        memset(o, 0, sizeof(*o));
        if (gRec.utc)
            K10_Clock_ShortText(o->when, gRec.utc);
        o->dir = gRec.dir == 'T' ? 'T' : 'R';
        if (len > sizeof(o->frame)) len = sizeof(o->frame);
        o->len = len;
        memcpy(o->frame, gRec.frame, len);
        return 1;
    }
    case APP_K10_APRS_LOG_RX:               /* a frame the app decoded, without FCS */
        if (n < 16u)
            return 0;
        rx_frame((const uint8_t *)p, n);
        return 1;
    case APP_K10_GNSS:
        if (n) {
            gSetting_k10_gps     = !gSetting_k10_gps;
            gRequestSaveSettings = true;    /* no flash write under an app */
        }
        return gSetting_k10_gps;
    case APP_K10_SCAN_RESULT:
        gScanCssResultType = (DCS_CodeType_t)(n >> 8);
        gScanCssResultCode = (uint8_t)n;
        gScanUseCssResult  = true;
        return 1;
    case APP_K10_RFLOG:
        return K10_RFLOG_App(n);
    case APP_K10_TRACK:
        return K10_TRACK_App(p, n);
#ifdef ENABLE_K10_LANG
    case APP_K10_TEXT:
        return ACTION_AppText(p, n);
#endif
    case APP_K10_SAVE_CH:
        return APP_StagedChannel(n);
    }
    return 0;
}

/* ------------------------------------------------------------------ popup */
uint8_t *K10_APRS_Scratch(void) { return (uint8_t *)&gRec; }

bool K10_APRS_Unseen(void) { return gUnseen; }
bool K10_APRS_PopupOn(void) { return gPop && gScreenToDisplay == DISPLAY_MAIN; }

void K10_APRS_PopupClose(void)
{
    if (gPop && !gPopMsg && !gPopPage)      /* on a later page: seen when it was turned to */
        gUnseen = false;
    gUpdateStatus = true;
    gPop = 0;
    gPopPage = 0;
    gUpdateDisplay = true;
}

void K10_APRS_PopupTurn(int8_t d)
{
    if (gPopMsg) {
        K10_APRS_PopupClose();
        return;
    }
    if (!gPopPage)
        gUnseen = false;
    gUpdateStatus = true;
    const uint8_t p = (uint8_t)(gPopPage + d);
    if (p < gPopPages)                      /* -1: 255 */
        gPopPage = p;
    gPop = 1500;
    gUpdateDisplay = true;
}

/* the last page: path, time and signal */
static void popup_path(const uint8_t *f)
{
    char s[24];
    uint8_t k = 0, line = 2;
    for (uint8_t a = 0;; a = a ? (uint8_t)(a + 7u) : 14u) {        /* the destination, then the digipeaters */
        char c[13];
        uint8_t n = 1;
        c[0] = a ? ',' : '>';
        n += addr_text(f + a, c + 1);
        if (a && (f[a + 6u] & 0x80u))
            c[n++] = '*';                   /* went through this one */
        c[n] = 0;
        if (k + n > 21u) {
            UI_PrintStringSmallNormal(s, 0, 0, line++);
            k = 0;
        }
        strcpy(s + k, c);
        k += n;
        if (f[a ? a + 6u : 13u] & 1u || line > 4u)
            break;
    }
    UI_PrintStringSmallNormal(s, 0, 0, line);
    if (gRec.utc) {
        K10_Clock_ShortText(s, gRec.utc);
        UI_PrintStringSmallNormal(s, 0, 0, 6);
    }
    const uint8_t dbm = gLogSeq - gPopSeq < sizeof(gLevel) ? gLevel[gPopSeq % sizeof(gLevel)] : 0u;
    if (dbm) {
        sprintf(s, "-%udBm", dbm);
        UI_PrintStringSmallNormal(s, (uint8_t)(128u - 6u * strlen(s)), 0, 6);
    }
}

/* source, distance, position, then the info field as text (Mic-E: its text), 105 characters a page */
bool K10_APRS_PopupDraw(void)
{
    uint16_t n;
    if (gPop && gPopMsg) {
        UI_DisplayClear();
        UI_PrintStringSmallBold("APRS", 0, 127, 2);
        char text[33];
        UI_PrintStringSmallNormal(K10_LANG_Text(K10_LANG_MSG, gPopMsg, text, sizeof(text)), 0, 127, 4);
        ST7565_BlitFullScreen();
        return true;
    }
    if (!gPop || !log_get((uint16_t)(gLogSeq - gPopSeq), &gRec, &n))
        return false;
    char s[34];
    int32_t la, lo;
    uint16_t p = info_at(gRec.frame, n);
    UI_DisplayClear();
    UI_PrintStringSmallBold(gRec.call, 0, 0, 0);
    if (decode_pos(gRec.frame, n, &la, &lo)) {
        dist_text(la, lo, s);
        UI_PrintStringSmallNormal(s, (uint8_t)(128u - 6u * strlen(s)), 0, 0);
        const int32_t a = la < 0 ? -la : la, o = lo < 0 ? -lo : lo;
        sprintf(s, "%d.%06d%c %d.%06d%c", (int)(a / 1000000), (int)(a % 1000000), la < 0 ? 'S' : 'N',
                (int)(o / 1000000), (int)(o % 1000000), lo < 0 ? 'W' : 'E');
        GUI_DisplaySmallest(s, 0, 9, false, true);
        if (gRec.frame[p] == '`' || gRec.frame[p] == '\'')
            p += 9;
    }
#ifdef ENABLE_K10_LANG
    /* lines of whole characters, as many as fit; five a page, and the path after the last page */
    uint16_t line = 0;
    while (p < n) {
        char     t[64];
        uint8_t  k = 0, w = 0;
        while (p < n && k < sizeof(t) - 5u) {
            char c[5] = { 0 };
            memcpy(c, gRec.frame + p, n - p < 4u ? n - p : 4u);
            const uint8_t m = K10_LANG_Size(c);
            if (m == 1u && ((uint8_t)c[0] < ' ' || (uint8_t)c[0] > '~'))
                c[0] = '.';
            c[m] = 0;
            const uint8_t v = K10_LANG_Width(c, 6);
            if (w + v > 127u)
                break;
            memcpy(t + k, c, m);
            k += m; w += v; p += m;
        }
        t[k] = 0;
        if (line / 5u == gPopPage)
            UI_PrintStringSmallNormal(t, 0, 0, (uint8_t)(2u + line % 5u));
        line++;
    }
    gPopPages = (uint8_t)(2u + (line ? (line - 1u) / 5u : 0u));
    sprintf(s, "%u/%u", gPopPage + 1u, gPopPages);
    GUI_DisplaySmallest(s, 116, 9, false, true);
    if (gPopPage + 1u == gPopPages)
        popup_path(gRec.frame);
#else
    gPopPages = (uint8_t)(2u + (n > p ? (n - p - 1u) / 105u : 0u));
    sprintf(s, "%u/%u", gPopPage + 1u, gPopPages);
    GUI_DisplaySmallest(s, 116, 9, false, true);
    if (gPopPage + 1u == gPopPages) {
        popup_path(gRec.frame);
        n = 0;
    }
    p += gPopPage * 105u;
    for (uint8_t line = 2; line < 7 && p < n; line++) {
        uint8_t k = 0;
        for (; k < 21 && p < n; p++) {
            const char c = (char)gRec.frame[p];
            s[k++] = c < ' ' || c > '~' ? '.' : c;
        }
        s[k] = 0;
        UI_PrintStringSmallNormal(s, 0, 0, line);
    }
#endif
    ST7565_BlitFullScreen();
    return true;
}
