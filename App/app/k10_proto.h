#ifndef APP_K10_PROTO_H
#define APP_K10_PROTO_H

#include <stdbool.h>
#include <stdint.h>

/* Radio side of the stock UV-K10 Pro serial/BLE commands (8.02.16 dispatcher
 * 0x8003468). The framing and dispatch live in app/uart.c.
 *   0x02C7 / 0x02DF  RX calibration: tune, optional squelch thresholds + crystal
 *   0x02C9           TX calibration: tune, PA bias / gain + crystal, key the TX */

/* Tune the current VFO to hz (simplex, VFO mode, saved like keypad entry).
 * sq: 6 x u16 thresholds in VFO_Info_t order (0xFFFF = keep) or NULL;
 * xtal: REG_3B offset (22656 + xtal) or NULL. */
void K10_PROTO_Tune(uint32_t hz, const uint8_t *sq, const int16_t *xtal);

/* TX calibration carrier: bias < 0 keeps the power-table bias. Ends on the
 * next tune/session command, any key, or after 30 s. */
void K10_PROTO_CalTx(uint32_t hz, int16_t bias, uint8_t gain, int16_t xtal);
void K10_PROTO_StopTx(void);
bool K10_PROTO_CalTxActive(void);

void K10_PROTO_PaHook(void);      /* radio.c, after BK4819_SetupPowerAmplifier */
void K10_PROTO_Tick500ms(void);
void K10_PROTO_SatPass(uint32_t aos, uint32_t los);   /* opens Sat for it; los 0: none */

/* Real-time RAM-only single-VFO tune (0x07D0), no flash wear. flags: bit 0 no
 * reply, bits 7..4 squelch level + 1 (0 = keep). Simplex or cross-band RX/TX and
 * independent CTCSS tones (0.1 Hz units; 0 = off, 0xFFFF = keep).
 * Returns 0 on success, 1 if busy transmitting, 2 if frequency invalid. */
uint8_t K10_PROTO_LiveTune(uint32_t rx_hz, uint32_t tx_hz,
                           uint16_t tx_ctcss_tenths, uint16_t rx_ctcss_tenths,
                           uint8_t flags, uint8_t req_vfo,
                           uint8_t modulation, uint8_t bandwidth);

/* The Si4732 is worked by the overlay app SW Radio (APP_K10_SI in apps/app_api.h). */
/* stock 0x02D9 / 0x02E0: AM. Returns the stock status byte (0 ok: the app opens or
 * tunes, 1 no chip); refclk NULL = keep. */
uint8_t K10_PROTO_SiTune(uint32_t hz, const uint16_t *refclk);
bool    K10_PROTO_SiActive(void);     /* it plays: only while the app runs */
void    K10_PROTO_Wake(void);
void    K10_PROTO_SiEnd(void);        /* the app has ended */
uint16_t K10_PROTO_SiRefclk(void);    /* stored REFCLK_FREQ, 32768 if none */

/* Full Si4732 BLE remote control (0x07D6 -> 0x07D7): FM/AM/LSB/USB, BFO, BW,
 * AGC/attenuation, volume, and live RSQ without calibration lock. */
typedef struct __attribute__((packed)) {
    uint8_t  Status;     /* 0 ok, 1 no chip, 2 bad args, 3 busy TX, 4 hw fail */
    uint8_t  Active;     /* 0 off, 1 on */
    uint8_t  Mode;       /* 0 FM, 1 AM, 2 LSB, 3 USB */
    uint8_t  Bw;         /* AM 0..6, SSB 0..5 */
    uint32_t FreqHz;     /* Hz */
    int16_t  BfoHz;      /* user fine BFO offset Hz */
    uint8_t  AgcAtten;   /* 0 = AGC on, 1..37 = manual atten + 1 */
    uint8_t  Volume;     /* 0..63 */
    uint8_t  Rssi;       /* dBuV */
    uint8_t  Snr;        /* dB */
    uint8_t  Present;    /* 0 absent, 1 detected */
    uint8_t  Reserved;   /* bit 0: speaker muted (audio routed to BLE only) */
} K10_SiStatus_t;

/* req[0]: 0 status, 1 tune (mode, Hz, BFO, ...), 2 off. True: *out is the answer now;
 * false: the app has to do it, UART_K10_SiReply sends its answer with the reply ID id
 * (0: none wanted). */
bool K10_PROTO_SiRemote(uint32_t port, uint16_t id, const uint8_t *req, uint16_t n, K10_SiStatus_t *out);
int  K10_PROTO_SiService(void *p, uint16_t flags);      /* APP_K10_SI */
const K10_SiStatus_t *K10_PROTO_Si(void);               /* as the app last told */
void UART_K10_SiReply(uint32_t port, uint16_t id, const void *p, uint8_t n);

/* Si4732 saved channels in external flash (0x330000, 4 KiB sector, 0x02C3/0x02C5) */
#define K10_SI_CH_ADDR      0x330000u
#define K10_SI_CH_MAGIC     0x31434953u   /* "SIC1" */
#define K10_SI_CH_MAX       64u

typedef struct __attribute__((packed)) {
    uint32_t Magic;      /* K10_SI_CH_MAGIC */
    uint8_t  Version;    /* 1 */
    uint8_t  Count;      /* 0..K10_SI_CH_MAX */
    uint16_t Reserved;
} K10_SiChHeader_t;

typedef struct __attribute__((packed)) {
    uint32_t FreqHz;
    int16_t  BfoHz;
    uint8_t  Mode;       /* 0 FM, 1 AM, 2 LSB, 3 USB */
    uint8_t  BwIndex;
    uint8_t  AgcAtten;   /* 0 auto, 1..37 manual atten dB + 1 */
    uint8_t  Reserved[3];
    char     Name[20];   /* UTF-8, NUL-terminated */
} K10_SiChEntry_t;

#endif
