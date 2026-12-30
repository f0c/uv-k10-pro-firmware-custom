/* UV-K10 Pro clock, as stock 8.02.16 (0x8019a4c / 0x8019a38 / 0x801997c):
 * the MCU RTC on the 32.768 kHz LSE crystal, prescaler 32767 = 1 Hz, counting
 * UTC Unix seconds. The K10 "power off" only enters STOP mode, so the backup
 * domain keeps running while the battery is in. Set from:
 *   - the overlay app Clock (App/apps/clock; the menu entry "Clock" opens it),
 *   - the programming handshake 0x0514 (its timestamp is Unix seconds, stock
 *     writes the RTC from it too),
 *   - the GPS (RMC date + time, whenever it differs by more than 2 s).
 * The time zone (half hours) is kept next to the APRS config in external flash. */

#include <string.h>
#include "app/k10_clock.h"
#include "app/k10_gps.h"
#include "driver/py25q16.h"
#include "external/printf/printf.h"
#include "misc.h"
#include "py32f071_ll_bus.h"
#include "py32f071_ll_pwr.h"
#include "py32f071_ll_rcc.h"
#include "py32f071_ll_rtc.h"

#define TZ_ADDR    0x0E0F00u            /* in the APRS config sector */
#define TZ_MAGIC   0x5A54u              /* "TZ" */
#define EPOCH_MIN  1704067200u          /* 2024-01-01: anything earlier = not set */

uint8_t gK10TzIdx = 24 + 16;            /* menu value: (idx - 24) half hours, default UTC+8 */
static uint8_t gTzSaved;
static bool    gRtcOk;

/* ---------------------------------------------------------- date maths */
void K10_Clock_Split(uint32_t t, k10_tm_t *tm)
{
    const uint32_t days = t / 86400u, s = t % 86400u;
    tm->hour = (uint8_t)(s / 3600u);
    tm->min  = (uint8_t)((s / 60u) % 60u);
    tm->sec  = (uint8_t)(s % 60u);
    const uint32_t z = days + 719468u;
    const uint32_t era = z / 146097u, doe = z - era * 146097u;
    const uint32_t yoe = (doe - doe / 1460u + doe / 36524u - doe / 146096u) / 365u;
    const uint32_t doy = doe - (365u * yoe + yoe / 4u - yoe / 100u);
    const uint32_t mp = (5u * doy + 2u) / 153u;
    tm->day   = (uint8_t)(doy - (153u * mp + 2u) / 5u + 1u);
    tm->month = (uint8_t)(mp < 10u ? mp + 3u : mp - 9u);
    tm->year  = (uint16_t)(yoe + era * 400u + (tm->month <= 2u));
}

static int32_t tz_seconds(void)
{
    return ((int32_t)gK10TzIdx - 24) * 1800;
}

/* ------------------------------------------------------------- RTC */
void K10_Clock_Init(void)
{
    struct { uint16_t magic; uint8_t tz; } b;
    PY25Q16_ReadBuffer(TZ_ADDR, &b, sizeof(b));
    if (b.magic == TZ_MAGIC && b.tz <= 52)
        gK10TzIdx = b.tz;
    gTzSaved = gK10TzIdx;

    LL_APB1_GRP1_EnableClock(LL_APB1_GRP1_PERIPH_PWR);
    LL_APB1_GRP1_EnableClock(LL_APB1_GRP1_PERIPH_RTC);
    LL_PWR_EnableBkUpAccess();

    if (LL_RCC_IsEnabledRTC() && LL_RCC_GetRTCClockSource() == LL_RCC_RTC_CLKSOURCE_LSE && LL_RCC_LSE_IsReady()) {
        gRtcOk = true;                  /* kept running through power-off / reset */
        return;
    }
    LL_RCC_ForceBackupDomainReset();
    LL_RCC_ReleaseBackupDomainReset();
    LL_RCC_LSE_Enable();
    for (uint32_t n = 0; !LL_RCC_LSE_IsReady(); n++)
        if (n > 3000000u)               /* ~2 s: no crystal, give up */
            return;
    LL_RCC_SetRTCClockSource(LL_RCC_RTC_CLKSOURCE_LSE);
    LL_RCC_EnableRTC();
    while (!LL_RTC_IsActiveFlag_RTOF(RTC)) {}
    LL_RTC_DisableWriteProtection(RTC);
    LL_RTC_SetAsynchPrescaler(RTC, 32767u);
    LL_RTC_TIME_Set(RTC, 0);
    LL_RTC_EnableWriteProtection(RTC);
    while (!LL_RTC_IsActiveFlag_RTOF(RTC)) {}
    gRtcOk = true;
}

uint32_t K10_Clock_Utc(void)
{
    if (!gRtcOk)
        return 0;
    uint32_t a, b;
    do { a = LL_RTC_TIME_Get(RTC); b = LL_RTC_TIME_Get(RTC); } while (a != b);
    return a;
}

bool K10_Clock_Valid(void)
{
    return K10_Clock_Utc() >= EPOCH_MIN;
}

uint32_t K10_Clock_Local(void)
{
    return (uint32_t)((int32_t)K10_Clock_Utc() + tz_seconds());
}

uint32_t K10_Clock_ToLocal(uint32_t utc)
{
    return (uint32_t)((int32_t)utc + tz_seconds());
}

void K10_Clock_SetUtc(uint32_t t)
{
    if (!gRtcOk)
        return;
    while (!LL_RTC_IsActiveFlag_RTOF(RTC)) {}
    LL_RTC_DisableWriteProtection(RTC);
    LL_RTC_TIME_Set(RTC, t);
    LL_RTC_EnableWriteProtection(RTC);
    while (!LL_RTC_IsActiveFlag_RTOF(RTC)) {}
}

void K10_Clock_FromHost(uint32_t t)
{
    if (t >= EPOCH_MIN && t < 2524608000u)     /* to 2050: some tools send any number as their session */
        K10_Clock_SetUtc(t);
}

void K10_Clock_Tick500ms(void)
{
    uint32_t g;
    if (K10_GPS_Epoch(&g)) {
        const uint32_t r = K10_Clock_Utc();
        if (r + 2u < g || g + 2u < r)
            K10_Clock_SetUtc(g);
    }
    if (gK10TzIdx > 52)
        gK10TzIdx = 24;
    if (gK10TzIdx != gTzSaved) {
        struct { uint16_t magic; uint8_t tz; } b = { TZ_MAGIC, gK10TzIdx };
        PY25Q16_WriteBuffer(TZ_ADDR, &b, sizeof(b), false);
        gTzSaved = gK10TzIdx;
    }
}

void K10_Clock_TzText(char *s, uint8_t idx)
{
    const int8_t h2 = (int8_t)idx - 24;
    const int8_t a = h2 < 0 ? -h2 : h2;
    sprintf(s, "UTC%c%d%s", h2 < 0 ? '-' : '+', a / 2, (a & 1) ? ":30" : "");
}

/* "MM-DD hh:mm" (local) or "--" */
void K10_Clock_ShortText(char *s, uint32_t utc)
{
    if (utc < EPOCH_MIN) { strcpy(s, "--"); return; }
    k10_tm_t tm;
    K10_Clock_Split(K10_Clock_ToLocal(utc), &tm);
    sprintf(s, "%02u-%02u %02u:%02u", tm.month, tm.day, tm.hour, tm.min);
}
