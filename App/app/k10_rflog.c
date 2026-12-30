/* RF Log of the UV-K10 Pro (menu RfLog): what was received and sent, in the ring of
 * upstream's app/rxtx_log.c, 1024 x 32 B at 0x018000 (0x0D8000 on this radio). The firmware
 * only writes a record when a reception or transmission has ended; the RF Log app and the phone read
 * the ring themselves (App/apps/rflog, K10RfLog.swift). A record of rxtx_log.c differs in
 * `ver` (0xFF), has no time but a count of its own there, an S meter value, the
 * lowest battery voltage and a CRC; such records stay readable.
 * While an app runs, only what it sends is recorded: at its next transmission, or when it ends. */

#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include "app/k10_rflog.h"
#include "app/k10_clock.h"
#include "driver/py25q16.h"
#include "functions.h"
#include "misc.h"
#include "radio.h"
#include "settings.h"
#include "ui/multiboot.h"

#define RL_BASE   0x018000u
#define RL_SLOTS  1024u
#define RL_SECTOR 128u              /* records */

typedef struct {
    uint32_t freq;                  /* 10 Hz */
    uint32_t utc;                   /* its start, Unix seconds; 0: the clock was not set */
    uint16_t seconds;               /* 1.. */
    uint16_t channel;               /* 0..; 0xFFFF: VFO */
    uint8_t  flags;                 /* 1 sent, 4 monitor; bits 5-7 settings bank + 1 */
    uint8_t  level;                 /* received: -dBm at best, 255 not measured; sent: power (OUTPUT_POWER_*) */
    uint8_t  none;
    uint8_t  ver;                   /* 1 */
    uint32_t seq;
    uint8_t  free[11];
    uint8_t  done;                  /* 0xA5, the last byte written */
} rec_t;
_Static_assert(sizeof(rec_t) == 32u, "a record is 32 bytes");

extern int16_t gK10VfoRssi[2];

static rec_t    sRec;               /* the one that goes on */
static uint16_t sTicks;             /* 100 ms, 0: none does */
static uint32_t sBegan, sEnded;     /* an app's transmission, on the clock (set or not) */
static uint16_t sSlot;              /* the next one goes there */
static uint32_t sSeq;

static void rl_read(uint16_t slot, rec_t *r) { PY25Q16_ReadBuffer(RL_BASE + slot * sizeof(*r), r, sizeof(*r)); }

void K10_RFLOG_Init(void)
{
    rec_t r;
    for (uint16_t i = 0; i < RL_SLOTS; i++) {
        rl_read(i, &r);
        if (r.done == 0xA5u && r.seq + 1u > sSeq) {      /* +1: 0xFFFFFFFF is none */
            sSeq  = r.seq + 1u;
            sSlot = (uint16_t)(i + 1u) % RL_SLOTS;
        }
    }
    rl_read(sSlot, &r);
    if (r.freq != 0xFFFFFFFFu)      /* the power went while it was written: on in the next sector */
        sSlot = (uint16_t)((sSlot + RL_SECTOR - 1u) & ~(RL_SECTOR - 1u)) % RL_SLOTS;
}

static void rl_erase(uint8_t sector)            /* past the sector cache: an app runs in it */
{
    PY25Q16_SectorErasePhysical(PY25Q16_MapAddress(RL_BASE + sector * 0x1000u));
}

/* for the app: the settings bank, whose channel names it can read; n = 1 erases the log first */
int K10_RFLOG_App(uint16_t n)
{
    if (n) {
        for (uint8_t i = 0; i < RL_SLOTS / RL_SECTOR; i++)
            rl_erase(i);
        sSlot = 0;
        sSeq  = 0;
    }
    return MB_GetActiveBank();
}

static void rl_write(void)
{
    if (!(SETTINGS_FetchAprsOptions() & APRS_OPT_RFLOG))
        return;
    sRec.seconds = (uint16_t)((sTicks + 9u) / 10u);
    sRec.flags   = (uint8_t)((sRec.flags & 5u) | (MB_GetActiveBank() + 1u) << 5);
    sRec.ver     = 1;
    sRec.seq     = sSeq++;
    sRec.done    = 0xA5;
    if (!(sSlot % RL_SECTOR))
        rl_erase((uint8_t)(sSlot / RL_SECTOR));
    PY25Q16_WriteBufferPhysical(PY25Q16_MapAddress(RL_BASE + sSlot * sizeof(sRec)), &sRec, sizeof(sRec));
    sSlot = (uint16_t)(sSlot + 1u) % RL_SLOTS;
}

/* An app keys up. Within 5 s of its last one on the same frequency they are one: CW, packets, bursts. */
void K10_RFLOG_AppTx(uint32_t freq, uint16_t channel, uint8_t power)
{
    const uint32_t now = K10_Clock_Utc();
    if (sTicks && sRec.flags == 1u && sRec.freq == freq && now - sEnded <= 5u)
        return;
    if (sTicks)
        rl_write();
    sBegan       = sEnded = now;
    sTicks       = 1;
    sRec.freq    = freq;
    sRec.utc     = K10_Clock_Valid() ? now : 0u;
    sRec.channel = IS_MR_CHANNEL(channel) ? channel : 0xFFFFu;
    sRec.flags   = 1;
    sRec.level   = power;
}

/* it is over; again without one begun: nothing */
void K10_RFLOG_AppTxEnd(void)
{
    if (!sTicks || sRec.flags != 1u)
        return;
    sEnded = K10_Clock_Utc();
    const uint32_t s = sEnded - sBegan;
    sTicks = s && s < 6500u ? (uint16_t)(s * 10u) : 1u;     /* else the clock was set meanwhile */
}

/* every 100 ms on the radio's own screens */
void K10_RFLOG_Tick(void)
{
    const bool tx = gCurrentFunction == FUNCTION_TRANSMIT;
    const VFO_Info_t *const v = tx ? gCurrentVfo : gRxVfo;
    const uint8_t f = tx ? 1u : gCurrentFunction == FUNCTION_RECEIVE ? 2u : gCurrentFunction == FUNCTION_MONITOR ? 4u : 0u;
    const uint32_t freq = tx ? v->pTX->Frequency : v->pRX->Frequency;

    if (sTicks && (f != sRec.flags || freq != sRec.freq)) {
        rl_write();
        sTicks = 0;
    }
    if (!f)
        return;
    if (!sTicks) {
        sRec.freq    = freq;
        sRec.utc     = K10_Clock_Valid() ? K10_Clock_Utc() : 0u;
        sRec.channel = IS_MR_CHANNEL(v->CHANNEL_SAVE) ? v->CHANNEL_SAVE : 0xFFFFu;
        sRec.flags   = f;
        sRec.level   = tx ? v->OUTPUT_POWER : 255u;
    }
    if (sTicks < 65000u)
        sTicks++;
    const uint8_t level = (uint8_t)-gK10VfoRssi[gEeprom.RX_VFO];    /* 200: nothing measured yet */
    if (!tx && level < 200u && level < sRec.level)
        sRec.level = level;
}
