/* UV-K10 Pro BLE link. Stock: power on = BK4829 GPIO5 + PB10/PB11 AF4 with
 * pull-up (0x8018994 / 0x801ab38), USART3 115200, RX by DMA; power off returns
 * PB10 to an input. Here the link carries the same K5 programming protocol as
 * USB/UART (app/uart.c, UART_PORT_BLE); debug builds (ENABLE_K10_BLE_DEBUG)
 * add a throughput test:
 *   phone -> radio  "R<n>\n"  stream 32 B packets at n B/s (0 = stop)
 *                   "E<x>\n"  echo the line back
 *   radio -> phone  55 AA seq16 27 B (seq+i) sum8        data
 *                   55 AB tx32 rx32 ovr16 rate16 up16 err16 ... sum8, once a second
 * The radio sends nothing on its own until the phone sent a test line, so a
 * plain protocol client never sees test packets. */

#include <string.h>
#include "driver/k10_ble.h"
#include "driver/bk4819.h"
#include "driver/k10_inject.h"
#include "driver/k10_crash.h"
#include "driver/mb_flash.h"
#include "driver/py25q16.h"
#include "driver/system.h"
#include "app/k10_audio.h"
#include "scheduler.h"
#include "misc.h"
#include "py32f071_ll_bus.h"
#include "py32f071_ll_dma.h"
#include "py32f071_ll_gpio.h"
#include "py32f071_ll_rcc.h"
#include "py32f071_ll_system.h"
#include "py32f071_ll_usart.h"

/* Advertised name: the stock firmware keeps it in external flash at 0x13118
 * (16 B, e.g. "UV-K10Pro-179", the suffix differs per radio) and answers the
 * module's 0x0320 with it. Use the same name so the radio shows up as before;
 * fall back to "UV-K10Pro" if the field is blank or not printable. */
static uint8_t stock_ble_name(uint8_t *out)
{
    uint8_t n = 0;
    PY25Q16_ReadBufferPhysical(0x13118u, out, 16);
    while (n < 16 && out[n] >= 0x20 && out[n] < 0x7F)
        n++;
    if (n < 3 || (n < 16 && out[n] != 0)) {
        memcpy(out, "UV-K10Pro", 9);
        n = 9;
    }
    memset(out + n, 0, 16 - n);
    return n;
}

#define BLE_DMA LL_DMA_CHANNEL_6

uint8_t BLE_DMA_Buffer[256];

static volatile uint16_t sTxN, sTxI;   /* audio frame being sent by the interrupt */
static bool     sHooked;            /* the module runs the injected hook (15 ms) */
static bool     gBleLinked;         /* a phone is on the module (its 0x0323) */

static bool     gOn;
static uint8_t  gRd;                 /* module-frame parser read index */
#ifdef ENABLE_K10_BLE_DEBUG
static uint32_t gTx;
static uint8_t  sPendDrops;             /* 0x07E8 diagnostics */
static uint16_t sFramesOut;
#define COUNT(x) ((x)++)
#else
#define COUNT(x) ((void)0)
#endif
#ifdef ENABLE_K10_BLE_DEBUG             /* ASCII test lines, throughput test, 0x07E8 */
static char     gLine[24];
static uint8_t  gLineLen;
static bool     gTestArmed;
static uint16_t gRate, gSeq, gErr, gTick;
static uint32_t gCredit, gRxCount, gUp;
#endif

static uint8_t  gTxGap10ms = 255;       /* since the last frame: the module forwards ~16 frames/s */
static bool     gNameDue;             /* the module has not confirmed its name yet */

static void pins(bool af)
{
    LL_GPIO_InitTypeDef g;
    LL_GPIO_StructInit(&g);
    g.Pin = LL_GPIO_PIN_10 | LL_GPIO_PIN_11;
    g.Mode = af ? LL_GPIO_MODE_ALTERNATE : LL_GPIO_MODE_INPUT;
    g.Alternate = LL_GPIO_AF4_USART3;
    g.Speed = LL_GPIO_SPEED_FREQ_HIGH;
    g.OutputType = LL_GPIO_OUTPUT_PUSHPULL;
    g.Pull = LL_GPIO_PULL_UP;
    LL_GPIO_Init(GPIOB, &g);
}

void K10_BLE_SetEnabled(bool on)
{
    if (on == gOn)
        return;
    gOn = on;
    if (on) {
        K10_BlePower(true);
        LL_APB1_GRP1_EnableClock(LL_APB1_GRP1_PERIPH_USART3);
        LL_AHB1_GRP1_EnableClock(LL_AHB1_GRP1_PERIPH_DMA1);
        LL_APB1_GRP2_EnableClock(LL_APB1_GRP2_PERIPH_SYSCFG);
        pins(true);

        LL_DMA_DisableChannel(DMA1, BLE_DMA);
        /* The ring starts at 0 again: an app that reads it on its own goes on
         * from its old place, over what must not be old commands. */
        memset(BLE_DMA_Buffer, 0, sizeof(BLE_DMA_Buffer));
        LL_DMA_InitTypeDef d;
        LL_DMA_StructInit(&d);
        d.Direction = LL_DMA_DIRECTION_PERIPH_TO_MEMORY;
        d.Mode = LL_DMA_MODE_CIRCULAR;
        d.PeriphOrM2MSrcAddress = LL_USART_DMA_GetRegAddr(USART3);
        d.PeriphOrM2MSrcIncMode = LL_DMA_PERIPH_NOINCREMENT;
        d.PeriphOrM2MSrcDataSize = LL_DMA_PDATAALIGN_BYTE;
        d.MemoryOrM2MDstAddress = (uint32_t)BLE_DMA_Buffer;
        d.MemoryOrM2MDstDataSize = LL_DMA_MDATAALIGN_BYTE;
        d.MemoryOrM2MDstIncMode = LL_DMA_MEMORY_INCREMENT;
        d.NbData = sizeof(BLE_DMA_Buffer);
        d.Priority = LL_DMA_PRIORITY_MEDIUM;
        LL_DMA_Init(DMA1, BLE_DMA, &d);
        LL_SYSCFG_SetDMARemap(DMA1, BLE_DMA, LL_SYSCFG_DMA_MAP_USART3_RD);

        LL_APB1_GRP1_ForceReset(LL_APB1_GRP1_PERIPH_USART3);
        LL_APB1_GRP1_ReleaseReset(LL_APB1_GRP1_PERIPH_USART3);
        LL_USART_InitTypeDef u;
        LL_USART_StructInit(&u);
        u.BaudRate = 115200;
        u.TransferDirection = LL_USART_DIRECTION_TX_RX;
        LL_USART_Init(USART3, &u);
        LL_USART_EnableDMAReq_RX(USART3);
        LL_DMA_EnableChannel(DMA1, BLE_DMA);
        LL_USART_Enable(USART3);

        gRd = (uint8_t)K10_BLE_RxPos();
        gNameDue = true;                /* even if its 0x0320 gets lost */
        gTxGap10ms = 0;
#ifdef ENABLE_K10_BLE_DEBUG
        gLineLen = 0;
        gTestArmed = false;
        gRate = 0;
#endif
    } else {
        LL_USART_DisableIT_TXE(USART3);
        sTxN = sTxI = 0;
        sHooked = false;                /* power goes: the hook is gone */
        gBleLinked = false;
        LL_USART_Disable(USART3);
        LL_DMA_DisableChannel(DMA1, BLE_DMA);
        pins(false);
        K10_BlePower(false);
    }
}

bool K10_BLE_IsEnabled(void)
{
    return gOn;
}

uint16_t K10_BLE_SeenPos(void) { return gRd; }

uint16_t K10_BLE_RxPos(void)
{
    return (uint16_t)(sizeof(BLE_DMA_Buffer) - LL_DMA_GetDataLength(DMA1, BLE_DMA)) & 0xFFu;
}

/* audio frames go out by the TXE interrupt (15 ms each at 115200); anything
 * sent the blocking way waits for that to finish */
static uint8_t           sTx[4u + K10_AUDIO_PAYLOAD + 4u];

void USART3_IRQHandler(void)
{
    if (LL_USART_IsActiveFlag_TXE(USART3) && LL_USART_IsEnabledIT_TXE(USART3)) {
        if (sTxI < sTxN) {
            LL_USART_TransmitData8(USART3, sTx[sTxI++]);
            COUNT(gTx);
        } else {
            LL_USART_DisableIT_TXE(USART3);
        }
    }
}

static void tx_wait(void)
{
    for (uint32_t t = 0; sTxI < sTxN && t < 400000u; t++)
        ;
    LL_USART_DisableIT_TXE(USART3);
    sTxN = sTxI = 0;
}

void K10_BLE_Send(const void *p, uint32_t n)
{
    const uint8_t *b = (const uint8_t *)p;
    if (!gOn)
        return;
    tx_wait();
    while (n--) {
        uint32_t t = 20000;
        while (!LL_USART_IsActiveFlag_TXE(USART3) && --t) {}
        if (!t)
            return;
        LL_USART_TransmitData8(USART3, *b++);
        COUNT(gTx);
    }
}

/* The BLE module (PhyPlus) only forwards MCU data framed like stock does
 * (0x801aaf0): AB CD len16 payload crc16 DC BA, CRC-16 poly 0x8408 (reflected,
 * init 0xFFFF, inverted) over the payload. Unframed bytes are dropped. */
uint16_t K10_BLE_Crc8408(const uint8_t *p, uint16_t n)
{
    uint16_t c = 0xFFFF;
    while (n--) {
        c ^= *p++;
        for (uint8_t i = 0; i < 8; i++)
            c = (c & 1) ? (uint16_t)((c >> 1) ^ 0x8408) : (uint16_t)(c >> 1);
    }
    return (uint16_t)~c;
}

/* Replies are held until the link has been quiet for 30 ms: the module drops
 * MCU bytes that arrive while it is still handling the phone's write (the
 * echo / handshake answers went missing, spontaneous frames got through). */
static uint8_t  gPend[288];             /* a flash read (142 B) and an APRS frame (138 B) */
static uint16_t gPendLen;
static uint8_t  gRxQuiet10ms = 255;
static uint8_t  gGapTicks = 7, gQuietTicks = 8;   /* tunable: 'G<n>' / 'Q<n>' test lines. Quiet 80 ms: iPhone
                                                     * (30 ms interval) gets the write response a whole event
                                                     * later; an answer that meets it in the module is lost */
#define TX_GAP_10MS gGapTicks
#define AUDIO_QUIET_10MS 8u           /* after any write, answered or not (Doppler tuning): audio 30 ms after
                                       * one was lost in the module half the time (measured) */
#define AUDIO_GAP_10MS 3u             /* with the hook: ~31.5 ms per notification */
/* One tick more on both sides of a reply or an APRS frame between the audio
 * frames: 3 ticks are 20-30 ms when the main loop was late (it writes the APRS
 * log and draws the popup just then), and the module then lost the APRS frame
 * and the audio frame after it (3 of 20 packets, measured). */
static uint8_t  sAfterReply;

static void frame_now(const void *payload, uint16_t n);

void K10_BLE_SendFrame(const void *payload, uint16_t n)
{
    if ((uint8_t)K10_BLE_RxPos() != gRd)
        gRxQuiet10ms = 0;               /* bytes the 10 ms parser has not seen yet */
    if (gRxQuiet10ms >= gQuietTicks && gPendLen == 0 && gTxGap10ms >= TX_GAP_10MS) {
        frame_now(payload, n);
        gTxGap10ms = 0;
        sAfterReply = 1;
        return;
    }
    if (gPendLen + n + 2u > sizeof(gPend)) {
        COUNT(sPendDrops);
        return;                         /* full: drop (the phone retries) */
    }
    gPend[gPendLen++] = (uint8_t)n;
    gPend[gPendLen++] = (uint8_t)(n >> 8);
    memcpy(gPend + gPendLen, payload, n);
    gPendLen += n;
}

static void pend_flush(void)
{   /* one frame per call: the caller paces them */
    if (gPendLen < 2u)
        return;
    const uint16_t n = (uint16_t)(gPend[0] | (gPend[1] << 8));
    if (2u + n > gPendLen) {
        gPendLen = 0;
        return;
    }
    frame_now(gPend + 2, n);
    gTxGap10ms = 0;
    sAfterReply = 1;
    gPendLen = (uint16_t)(gPendLen - 2u - n);
    memmove(gPend, gPend + 2 + n, gPendLen);
}

static void tx_start(uint16_t n);

static void frame_now(const void *payload, uint16_t n)
{
    COUNT(sFramesOut);
    const uint16_t crc = K10_BLE_Crc8408((const uint8_t *)payload, n);
    if (n + 8u <= sizeof(sTx)) {        /* by the TXE interrupt: no gaps while the audio DMA runs */
        tx_wait();
        sTx[0] = 0xAB; sTx[1] = 0xCD; sTx[2] = (uint8_t)n; sTx[3] = (uint8_t)(n >> 8);
        memcpy(sTx + 4, payload, n);
        sTx[4 + n] = (uint8_t)crc; sTx[5 + n] = (uint8_t)(crc >> 8); sTx[6 + n] = 0xDC; sTx[7 + n] = 0xBA;
        tx_start((uint16_t)(n + 8u));
        return;
    }
    const uint8_t hdr[4] = { 0xAB, 0xCD, (uint8_t)n, (uint8_t)(n >> 8) };
    const uint8_t ftr[4] = { (uint8_t)crc, (uint8_t)(crc >> 8), 0xDC, 0xBA };
    K10_BLE_Send(hdr, 4);
    K10_BLE_Send(payload, n);
    K10_BLE_Send(ftr, 4);
}

/* module -> MCU frames (plain, same envelope): 0x0320 = module info (16 B
 * version, 6 B address) at power-up, answered with 0x0321 + 16 B name like
 * stock (0x8002c20); 0x0323 = link state (1 connected / 0 not). */
static uint8_t  gMf[40];
static uint8_t  gMfLen;

bool K10_BLE_Linked(void) { return gOn && gBleLinked; }   /* module off = not linked */

static void module_byte(uint8_t b)
{
    if (gMfLen == 0 && b != 0xAB) return;
    if (gMfLen == 1 && b != 0xCD) { gMfLen = (b == 0xAB) ? 1 : 0; return; }
#ifdef ENABLE_K10_BLE_DEBUG
    if (gMfLen == 1) {                  /* AB CD: a programming frame or a module event: */
        gTestArmed = false;             /* stop the throughput-test stream / status packets */
        gRate = 0;
    }
#endif
    if (gMfLen >= sizeof(gMf)) { gMfLen = 0; return; }
    gMf[gMfLen++] = b;
    if (gMfLen < 4) return;
    const uint16_t n = (uint16_t)(gMf[2] | (gMf[3] << 8));
    if (n > sizeof(gMf) - 8) { gMfLen = 0; return; }
    if (gMfLen < n + 8u) return;
    gMfLen = 0;
    if (gMf[n + 6] != 0xDC || gMf[n + 7] != 0xBA) return;
    if (K10_BLE_Crc8408(gMf + 4, n) != (uint16_t)(gMf[n + 4] | (gMf[n + 5] << 8))) return;
    const uint16_t id = (uint16_t)(gMf[4] | (gMf[5] << 8));
    if (id == 0x0322)                   /* it has taken the name */
        gNameDue = false;
    else if (id == 0x0320) {
        gNameDue = true;
        gTxGap10ms = 255;               /* answer at once */
        sHooked = false;                /* the module started on its own: plain stock again */
    }
    else if (id == 0x0323 && n >= 5) {
        const bool l = gMf[8] != 0;
        if (l != gBleLinked)
            gUpdateStatus = true;       /* status bar: BT icon inverted while linked */
        gBleLinked = l;
    }
}

#ifdef ENABLE_K10_BLE_DEBUG
static void test_line(void)
{
    gLine[gLineLen] = 0;
    if (gLine[0] == 'R') {
        uint32_t v = 0;
        bool ok = gLineLen > 1;
        for (uint8_t i = 1; i < gLineLen; i++) {
            if (gLine[i] < '0' || gLine[i] > '9') { ok = false; break; }
            v = v * 10 + (uint32_t)(gLine[i] - '0');
        }
        if (ok && v <= 20000) { gRate = (uint16_t)v; gCredit = 0; gTestArmed = true; }
        else gErr++;
    } else if (gLine[0] == 'Q' || gLine[0] == 'G') {
        uint32_t v = 0;
        for (uint8_t i = 1; i < gLineLen && gLine[i] >= '0' && gLine[i] <= '9'; i++)
            v = v * 10u + (uint32_t)(gLine[i] - '0');
        if (v > 0 && v < 100) {
            if (gLine[0] == 'Q') gQuietTicks = (uint8_t)v; else gGapTicks = (uint8_t)v;
        }
        gLine[gLineLen] = '\n';
        K10_BLE_SendFrame(gLine, (uint16_t)(gLineLen + 1u));
    } else if (gLine[0] == 'E') {
        gTestArmed = true;
        gLine[gLineLen] = '\n';
        K10_BLE_SendFrame(gLine, (uint16_t)(gLineLen + 1u));
    }
}
#endif

/* The module can come out of a dropped link deaf: no phone gets on it until its
 * power goes (seen on the stock module with the hook). If nobody is back 5 s
 * after the phone went, it gets half a second without power. */
#define LOST_10MS 500u
#define OFF_10MS  50u

uint8_t gK10BleOffs;

static uint8_t later(uint8_t t, uint8_t n) { return (uint8_t)(t > 255u - n ? 255u : t + n); }

/* n = 10 ms ticks since the last call: 1 from the main loop, up to 3 s from an
 * overlay app, which comes here only as often as it reads the keys. */
static void service(uint8_t n)
{
    static uint16_t lost;               /* 0 = nobody was linked since power-on */
    static uint8_t  off;
    off = off > n ? (uint8_t)(off - n) : 0;
    gRxQuiet10ms = later(gRxQuiet10ms, n);
    gTxGap10ms = later(gTxGap10ms, n);
#ifdef ENABLE_FEAT_F4HWN_SLEEP
    K10_BLE_SetEnabled(gSetting_k10_ble && !gWakeUp && !off);
#else
    K10_BLE_SetEnabled(gSetting_k10_ble && !off);
#endif
    if (gBleLinked) {
        lost = 1;
    } else if (lost && (lost = (uint16_t)(lost + n)) > LOST_10MS) {
        lost = 0;
        off = OFF_10MS;
        gK10BleOffs++;
    }
    if (!gOn)
        return;

    /* module frames (0x0320 / 0x0323); debug builds also take ASCII test lines
     * (the protocol parser skips everything that is not AB CD) */
    const uint8_t wr = (uint8_t)K10_BLE_RxPos();
    while (gRd != wr) {
        const char c = (char)BLE_DMA_Buffer[gRd++];
        /* after a long gap they have most likely been here for a while: the
         * answer goes at once, the next call may be too late for the phone */
        gRxQuiet10ms = n > 40u ? 40u : 1u;
        module_byte((uint8_t)c);
#ifdef ENABLE_K10_BLE_DEBUG
        gRxCount++;
        if (c == 0)
            continue;               /* the module emits 0x00 runs around (dis)connects */
        if ((uint8_t)c < 0x20 && c != '\n' && c != '\r') {
            gLineLen = 0;           /* binary (module frames): not a test line */
            continue;
        }
        if ((uint8_t)c >= 0x7F) {
            gLineLen = 0;
            continue;
        }
        if (c == '\n' || c == '\r') {
            if (gLineLen && (gLine[0] == 'R' || gLine[0] == 'E' || gLine[0] == 'Q' || gLine[0] == 'G'))
                test_line();
            gLineLen = 0;
        } else if (gLineLen < sizeof(gLine) - 1) {
            gLine[gLineLen++] = c;
        } else {
            gLineLen = 0;
        }
#endif
    }

    if (gPendLen && gRxQuiet10ms >= gQuietTicks && sTxI >= sTxN &&
        gTxGap10ms >= (K10_AUDIO_IsOn() ? AUDIO_GAP_10MS + 1u : TX_GAP_10MS))
        pend_flush();

    /* The advertised name, as stock answers 0x0320: again every 500 ms until the
     * module confirms it. Sent once, it was lost when an app was slow to answer,
     * and the radio showed up as "K8_001". */
    if (gNameDue && !gBleLinked && !gPendLen && gTxGap10ms >= 50u) {
        uint8_t m[24] = { 0x21, 0x03, 20, 0 };
        stock_ble_name(m + 4);
        K10_BLE_SendFrame(m, sizeof(m));
    }

#ifdef ENABLE_K10_BLE_DEBUG
    if (!gTestArmed)
        return;

    if (++gTick >= 100) {               /* status packet once a second */
        gTick = 0;
        gUp++;
        uint8_t s[32] = { 0x55, 0xAB };
        memcpy(s + 2, &gTx, 4);
        memcpy(s + 6, &gRxCount, 4);
        const uint16_t ovr = 0;
        memcpy(s + 10, &ovr, 2);
        memcpy(s + 12, &gRate, 2);
        memcpy(s + 14, &gUp, 2);
        memcpy(s + 16, &gErr, 2);
        uint8_t sum = 0;
        for (int i = 0; i < 31; i++) sum += s[i];
        s[31] = sum;
        K10_BLE_SendFrame(s, 32);
    }

    /* data packets are batched, up to 5 x 32 B per frame and one frame per
     * 50 ms at most: the module disconnected at ~31 frames/s (1000 B/s in
     * 40 B frames), stock sends ~148 B frames */
    static uint8_t batch[160];
    static uint8_t nb, age;
    gCredit += (uint32_t)gRate * 10u;   /* milli-bytes per 10 ms tick */
    if (gCredit > 256000u) gCredit = 256000u;
    while (gRate && gCredit >= 32000u && nb < 5) {
        gCredit -= 32000u;
        uint8_t *pkt = batch + nb * 32u;
        pkt[0] = 0x55; pkt[1] = 0xAA; pkt[2] = (uint8_t)gSeq; pkt[3] = (uint8_t)(gSeq >> 8);
        uint8_t sum = (uint8_t)(0x55 + 0xAA + pkt[2] + pkt[3]);
        for (int i = 4; i < 31; i++) { pkt[i] = (uint8_t)(gSeq + i); sum += pkt[i]; }
        pkt[31] = sum;
        gSeq++;
        nb++;
    }
    if (nb && (nb == 5 || ++age >= 5) && gPendLen == 0) {
        K10_BLE_SendFrame(batch, (uint16_t)(nb * 32u));
        nb = 0;
        age = 0;
    }
    if (!gRate) { nb = 0; age = 0; }
#endif
}

static uint32_t sModalTick;

/* Foreground loops (Apps menu, overlay apps, spectrum) call this as often as
 * they like. Without it the module had no power after a power-on that resumed
 * one of them, and could not be found until the main screen was back. */
void K10_BLE_ModalTick(void)
{
    const uint32_t now = SCHEDULER_GetTick10ms(), n = now - sModalTick;
    sModalTick = now;
    service((uint8_t)(n > 255u ? 255u : n));
}

void K10_BLE_Service10ms(void) { service(1); }

#ifdef ENABLE_K10_BLE_DEBUG
/* 0x07E8: link state for debugging lost answers, 32 B */
void K10_BLE_Diag(uint8_t o[32])
{
    o[0] = (uint8_t)gPendLen; o[1] = (uint8_t)(gPendLen >> 8);
    o[2] = gRxQuiet10ms; o[3] = gTxGap10ms;
    o[4] = (uint8_t)sTxI; o[5] = (uint8_t)sTxN;
    o[6] = (uint8_t)(gOn | gBleLinked << 1 | K10_BLE_Hooked() << 2 | K10_AUDIO_IsOn() << 3 | gTestArmed << 4);
    o[7] = sPendDrops;
    o[8] = (uint8_t)sFramesOut; o[9] = (uint8_t)(sFramesOut >> 8);
    const uint8_t w = (uint8_t)K10_BLE_RxPos();
    o[10] = w; o[11] = gRd;
    o[12] = (uint8_t)USART3->SR; o[13] = (uint8_t)(USART3->CR1 >> 3);   /* TXEIE at bit 4 */
    o[14] = (uint8_t)gRxCount; o[15] = (uint8_t)(gRxCount >> 8);
    for (uint8_t i = 0; i < 16; i++)    /* the 16 most recently received bytes */
        o[16 + i] = BLE_DMA_Buffer[(uint8_t)(w - 16u + i)];
}

#endif

/* ---- receive audio frames (app/k10_audio.c) ---- */

/* One AB CD frame of audio when the link is free: replies first, 30 ms since
 * the last frame, nothing being written by the phone. False = try again. A
 * command holds audio up for some 130 ms, which the queue covers (AU_SLOTS);
 * audio in between a write and its reply is lost in the module, about one
 * frame per command (measured). */
bool K10_BLE_SendAudio(const uint8_t *payload, uint16_t n)
{
    if ((uint8_t)K10_BLE_RxPos() != gRd) {
        gRxQuiet10ms = 0;
        return false;
    }
    if (!gOn || !gBleLinked || gPendLen || sTxI < sTxN || gTxGap10ms < AUDIO_GAP_10MS + sAfterReply ||
        gRxQuiet10ms < AUDIO_QUIET_10MS || n + 8u > sizeof(sTx))
        return false;
    frame_now(payload, n);
    gTxGap10ms = 0;
    sAfterReply = 0;
    return true;
}

static void tx_start(uint16_t n)
{
    sTxI = 0;
    sTxN = n;
    NVIC_SetPriority(USART3_4_IRQn, 0);   /* above the audio DMA (2): the stock module sends a notification
                                          * after ~4 idle bytes, a stalled frame arrives in pieces and is lost */
    NVIC_EnableIRQ(USART3_4_IRQn);
    LL_USART_EnableIT_TXE(USART3);
}

/* ---- loading the hook into the module (driver/k10_inject.c) ----
 * The app stages the program here (0x07E4 op 1), then asks for the run (op 2);
 * the radio answers, waits for the answer to leave and runs it: the module is
 * powered off and on, so the phone is disconnected for about 3 s. */
#define sBlob K10_AUDIO_Scratch()       /* 256 B, free while audio is off */
static uint16_t sBlobMax;               /* highest staged byte + 1 */
static uint8_t  sInjResult = 0xFF;      /* MI_* of the last run, 0xFF none yet */
static uint8_t  sInjCount;
static uint8_t  sInjRd;
static uint16_t sRunLen;
static uint32_t sRunAddr;

bool K10_BLE_Hooked(void) { return gOn && sHooked; }
void K10_BLE_ClearScratch(void) { sBlobMax = 0; }

static void inj_tx(const uint8_t *p, uint16_t n) { K10_BLE_Send(p, n); }
static int inj_rx(void)
{
    if (sInjRd == (uint8_t)K10_BLE_RxPos())
        return -1;
    return BLE_DMA_Buffer[sInjRd++];
}
static void inj_delay(uint32_t ms) { K10_CRASH_Alive(); SYSTEM_DelayMs(ms); }
static uint32_t inj_now(void) { return SCHEDULER_GetTick10ms() * 10u; }
static void inj_power(bool on)
{
    if (on) { K10_BlePower(true); pins(true); }
    else    { pins(false); K10_BlePower(false); }      /* no TX into an unpowered module */
}
static void inj_baud(uint32_t baud)
{
    tx_wait();
    for (uint32_t t = 200000u; !LL_USART_IsActiveFlag_TC(USART3) && t; t--)
        ;
    LL_USART_Disable(USART3);
    USART3->BRR = (48000000u + baud / 2u) / baud;
    LL_USART_Enable(USART3);
}

/* 0x07E4: d[0] op 0 ask, 1 stage (offset u16, n u8, data), 2 run (len u16,
 * address u32, CRC-32 u32 of the staged bytes). out: status (0 ok / will run,
 * 1 bad arguments, 2 CRC differs, 3 BLE off, 4 audio on), hooked, last result (0xFF none),
 * runs, staged extent u16. Returns the answer length; *run = true: call
 * K10_BLE_InjectRun once the answer is out. */
uint8_t K10_BLE_InjectCmd(const uint8_t *d, uint16_t n, uint8_t *out, bool *run)
{
    const uint8_t op = n ? d[0] : 0;
    uint8_t st = 0;
    *run = false;
    if ((op == 1 || op == 2) && !K10_AUDIO_Scratch()) {
        st = 4;                         /* audio is on: turn it off first */
    } else if (op == 1) {
        const uint16_t off = n >= 4 ? (uint16_t)(d[1] | d[2] << 8) : 0xFFFFu;
        const uint8_t  k = n >= 4 ? d[3] : 0;
        if (n < 4u + k || off + k > 256u)
            st = 1;
        else {
            memcpy(sBlob + off, d + 4, k);
            if (off + k > sBlobMax)
                sBlobMax = (uint16_t)(off + k);
        }
    } else if (op == 2) {
        if (n < 11) {
            st = 1;
        } else {
            const uint16_t len = (uint16_t)(d[1] | d[2] << 8);
            uint32_t addr, crc;
            memcpy(&addr, d + 3, 4);
            memcpy(&crc, d + 7, 4);
            if (len < 4 || len > sBlobMax || len > MI_ADDR_HI - MI_ADDR_LO ||
                addr < MI_ADDR_LO || addr > MI_ADDR_HI - len)
                st = 1;
            else if (MB_Crc32Bytes(sBlob, len) != crc)
                st = 2;
            else if (!gOn)
                st = 3;
            else {
                sRunLen = len;
                sRunAddr = addr;
                *run = true;
            }
        }
    } else if (op == 3) {
        sBlobMax = 0;                   /* forget what was staged */
    } else if (op != 0) {
        st = 1;
    }
    out[0] = st;
    out[1] = K10_BLE_Hooked();
    out[2] = sInjResult;
    out[3] = sInjCount;
    out[4] = (uint8_t)sBlobMax;
    out[5] = (uint8_t)(sBlobMax >> 8);
    return 6;
}

/* blocking, about 3 s: the main loop stops meanwhile */
void K10_BLE_InjectRun(void)
{
    if (!gOn || !sRunLen)
        return;
    tx_wait();
    SYSTEM_DelayMs(80);                 /* the module needs a pause between frames */
    while (gPendLen) {                  /* the answer to 0x07E4 must leave first */
        pend_flush();
        SYSTEM_DelayMs(80);
    }
    tx_wait();
    SYSTEM_DelayMs(300);                /* ... and reach the phone */
    if (!K10_AUDIO_Scratch())
        return;
    sInjRd = (uint8_t)K10_BLE_RxPos();
    const mi_io_t io = { inj_tx, inj_rx, inj_delay, inj_now, inj_power, inj_baud };
    sInjResult = MI_Run(&io, sBlob, sRunLen, sRunAddr);
    sInjCount++;
    sRunLen = 0;
    sBlobMax = 0;
    sHooked = sInjResult == MI_OK;
    gBleLinked = false;
    gRd = (uint8_t)K10_BLE_RxPos();     /* what MI_Run read is not for the parsers */
    gMfLen = 0;
#ifdef ENABLE_K10_BLE_DEBUG
    gLineLen = 0;
#endif
    gNameDue = true;                    /* the stock firmware asked for its name */
    gRxQuiet10ms = 0;
    gTxGap10ms = 0;
    sModalTick = SCHEDULER_GetTick10ms();   /* these seconds do not count as "the phone stays away" */
    gUpdateStatus = true;
}
