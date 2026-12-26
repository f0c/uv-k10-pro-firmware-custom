/* Receive audio: the APRS decoder on the standby screen and the phone through
 * the stock BLE module, see k10_audio.h.
 *
 * Capture as the companion K10 BLE firmware (app/k10_aprs_af.c there):
 * PB1 = ADC channel 9, TIM3 TRGO starts each conversion at 13.2 kHz, DMA
 * channel 1 fills 2 x 64 samples, the half / full interrupts feed the APRS
 * demodulator (k10_aprs_rx.c, tuned for 13.2 kHz) and, when the phone wants
 * audio, a 13.2 -> 6.6 kHz resampler (polyphase 20 / 40) and the frames of
 * k10_audio.h. Sampling only runs while
 * squelch is open; the battery shares the regular group and is read by pausing
 * TIM3 (K10_AUDIO_ReadBattery). */

#include <string.h>
#include "stack_usage.h"
#include "apps/app_overlay.h"
#include "app/k10_aprs.h"
#include "app/k10_audio.h"
#include "app/k10_aprs_rx.h"
#include "app/k10_proto.h"
#include "ui/ui.h"
#include "settings.h"
#include "driver/k10_ble.h"
#include "board.h"
#include "driver/bk4819.h"
#include "scheduler.h"
#include "functions.h"
#include "py32f071_ll_adc.h"
#include "py32f071_ll_bus.h"
#include "py32f071_ll_dma.h"
#include "py32f071_ll_system.h"
#include "py32f071_ll_tim.h"

extern int16_t gK10VfoRssi[2];

#define AU_N      64u
#define AU_TIM    TIM3
#define AU_DMA_CH LL_DMA_CHANNEL_1          /* 2 UART/GPS, 3 voice, 4/5 flash, 6 BLE, 7 backlight */
#define AU_ARR    3636u                     /* 48 MHz / 3636 = 13.2013 kHz */
#define AU_SLOTS  4u                        /* frames waiting: 150 ms, a phone command takes some 130 */
#define AU_WRAP   252u                      /* head/tail run 0..251: a multiple of AU_SLOTS */
_Static_assert(AU_WRAP % AU_SLOTS == 0u, "head/tail wrap");
#define AU_NEXT(x) ((uint8_t)((x) + 1u >= AU_WRAP ? 0u : (x) + 1u))
#define L_UP      20u                       /* 13.2 kHz x 20 / 40 = 6.6007 kHz */
#define M_DOWN    40u
#define TAPS      12u

/* 240 tap low pass at 264 kHz (Kaiser 3.8, 3.4 kHz), first half, 14 bit: flat to
 * 2.3 kHz (SSTV white), -2 dB at 2.8 kHz; what folds back lies above 2.9 kHz */
static const int16_t kFir[L_UP * TAPS / 2u] = {
    -22, -16, -9, 0, 9, 20, 32, 45, 58, 73, 89, 105,
    122, 140, 158, 176, 194, 212, 230, 247, 264, 279, 293, 306,
    317, 326, 332, 337, 338, 337, 332, 325, 314, 299, 280, 258,
    232, 202, 167, 129, 87, 42, -8, -61, -117, -176, -238, -302,
    -369, -436, -505, -575, -645, -714, -782, -849, -913, -974, -1032, -1085,
    -1133, -1176, -1212, -1241, -1263, -1276, -1280, -1274, -1258, -1231, -1193, -1143,
    -1081, -1007, -919, -819, -705, -579, -439, -285, -119, 60, 252, 456,
    672, 899, 1136, 1384, 1641, 1906, 2179, 2459, 2744, 3034, 3327, 3622,
    3919, 4216, 4511, 4804, 5093, 5377, 5655, 5926, 6188, 6440, 6681, 6910,
    7125, 7327, 7513, 7684, 7837, 7973, 8091, 8190, 8270, 8330, 8371, 8391
};

APP_LENT static uint16_t au_buf[2 * AU_N];
static volatile bool     au_on;             /* sampling */
static bool              sOn;               /* the phone wants audio */
static bool              sApp;              /* the app that runs leaves the buffers alone (k10_tune) */
static volatile uint16_t au_irqs;
static uint16_t          au_last_irqs;
static uint8_t           au_stuck;

APP_LENT static uint8_t  sFrame[AU_SLOTS][K10_AUDIO_PAYLOAD];
static volatile uint8_t  sHead, sTail;      /* free running, 0..AU_WRAP-1 */
static inline uint8_t AU_WAITING(void)       /* one read each: the DMA interrupt moves sHead */
{
    const uint8_t h = sHead, t = sTail;
    return (uint8_t)(h >= t ? h - t : h + AU_WRAP - t);
}
static uint16_t          sFill;             /* samples in the frame being built */
static uint8_t           sPhase;            /* position of the next output, 0..19 of 20 */
static uint8_t           sSkip;             /* inputs to take before the next output */
static bool              sFull;             /* this frame is left out: the link is behind */
static uint8_t           sSeq, sFlags;
static uint8_t           sLevel[2];         /* for the flags byte, see k10_audio.h */
static uint16_t          sDropped, sSent;
static int32_t           sDc;               /* Q8 */
APP_LENT static int16_t  sBlk[K10_AUDIO_BLOCK];
static uint8_t           sByte, sBits;      /* where the next code goes in the frame */
static uint32_t          sAcc;

/* A frame is 8 blocks of 31 samples, 5 bits each, linear in steps of 16 x the scale of
 * the block (k10_audio.h). What is left out keeps its place: the time stays right. */
static void output(int16_t s)
{
    uint8_t *f = sFrame[sHead % AU_SLOTS];
    const uint8_t k = (uint8_t)(sFill % K10_AUDIO_BLOCK);
    if (sFill == 0) {
        sFull = AU_WAITING() >= AU_SLOTS;   /* never write over a waiting frame */
        sByte = 14; sBits = 0; sAcc = 0;
    }
    sBlk[k] = s;
    sFill++;
    if (k < K10_AUDIO_BLOCK - 1u)
        return;
    uint8_t top = 1;
    for (uint8_t i = 0; i < K10_AUDIO_BLOCK; i++) {
        const uint8_t a = (uint8_t)(((sBlk[i] < 0 ? -sBlk[i] : sBlk[i]) >> 8) + 1);
        if (a > top) top = a;
    }
    if (!sFull) {
        f[5u + sFill / K10_AUDIO_BLOCK] = top;
        for (uint8_t i = 0; i < K10_AUDIO_BLOCK; i++) {
            sAcc |= ((uint32_t)(sBlk[i] + top * 256) / (top * 16u)) << sBits;
            for (sBits += 5u; sBits >= 8u; sBits -= 8u, sAcc >>= 8)
                f[sByte++] = (uint8_t)sAcc;
        }
    }
    if (sFill < K10_AUDIO_SAMPLES)
        return;
    if (sFull) {
        sDropped++;
    } else {
        f[0] = (uint8_t)K10_AUDIO_ID; f[1] = (uint8_t)(K10_AUDIO_ID >> 8);
        f[2] = (uint8_t)(K10_AUDIO_PAYLOAD - 4u); f[3] = 0;
        f[4] = sSeq;
        f[5] = (uint8_t)(sFlags | sLevel[sSeq & 1u] << 1);
        sHead = AU_NEXT(sHead);
    }
    sFill = 0;
    sSeq++;
    sFlags = 0;
}

/* 64 new samples at ring[pos..pos+63] of the 128 sample ring -> 6.6 kHz */
static void resample(uint8_t pos)
{
    uint8_t i = 0;
    for (;;) {
        if (sSkip > 64u - i) {
            sSkip = (uint8_t)(sSkip - (64u - i));
            return;
        }
        i = (uint8_t)(i + sSkip);           /* newest input for this output is pos + i - 1 */
        int32_t acc = 1 << 13;
        uint8_t k = sPhase;
        for (uint8_t t = 0; t < TAPS; t++, k = (uint8_t)(k + L_UP))
            acc += (int32_t)kFir[k < L_UP * TAPS / 2u ? k : L_UP * TAPS - 1u - k] * au_buf[(uint8_t)(pos + i - 1u - t) & 127u];
        acc >>= 14;                          /* 12 bit, unsigned */
        const int32_t y = (acc - 2048) * 16;
        sDc += (y * 256 - sDc) >> 10;        /* DC follows within ~0.1 s */
        const int32_t v = y - (sDc >> 8);
        output((int16_t)(v > 32767 ? 32767 : v < -32768 ? -32768 : v));
        sPhase = (uint8_t)(sPhase + M_DOWN);
        sSkip = (uint8_t)(sPhase / L_UP);
        sPhase = (uint8_t)(sPhase % L_UP);
    }
}

static void block(uint8_t pos)
{
    if (!APP_OverlayRunning())
        ARX_Block(au_buf + pos, AU_N);       /* the APRS demodulator, always */
    if (sOn)
        resample(pos);
}

void DMA1_Channel1_IRQHandler(void)
{
    if (LL_DMA_IsActiveFlag_HT1(DMA1)) {
        LL_DMA_ClearFlag_HT1(DMA1);
        au_irqs++;
        block(0);
    }
    if (LL_DMA_IsActiveFlag_TC1(DMA1)) {
        LL_DMA_ClearFlag_TC1(DMA1);
        au_irqs++;
        block(AU_N);
    }
}

static void capture_start(void)
{
    if (au_on)
        return;
    LL_ADC_SetChannelSamplingTime(ADC1, LL_ADC_CHANNEL_9, LL_ADC_SAMPLINGTIME_41CYCLES_5);
    LL_ADC_REG_SetSequencerRanks(ADC1, LL_ADC_REG_RANK_1, LL_ADC_CHANNEL_9);
    LL_ADC_REG_SetTriggerSource(ADC1, LL_ADC_REG_TRIG_EXT_TIM3_TRGO);
    LL_ADC_REG_SetDMATransfer(ADC1, LL_ADC_REG_DMA_TRANSFER_UNLIMITED);

    LL_AHB1_GRP1_EnableClock(LL_AHB1_GRP1_PERIPH_DMA1);
    LL_DMA_DisableChannel(DMA1, AU_DMA_CH);
    LL_SYSCFG_SetDMARemap(DMA1, AU_DMA_CH, LL_SYSCFG_DMA_MAP_ADC1);
    LL_DMA_InitTypeDef d;
    LL_DMA_StructInit(&d);
    d.Direction              = LL_DMA_DIRECTION_PERIPH_TO_MEMORY;
    d.Mode                   = LL_DMA_MODE_CIRCULAR;
    d.PeriphOrM2MSrcAddress  = (uint32_t)&ADC1->DR;
    d.PeriphOrM2MSrcIncMode  = LL_DMA_PERIPH_NOINCREMENT;
    d.PeriphOrM2MSrcDataSize = LL_DMA_PDATAALIGN_HALFWORD;
    d.MemoryOrM2MDstAddress  = (uint32_t)au_buf;
    d.MemoryOrM2MDstIncMode  = LL_DMA_MEMORY_INCREMENT;
    d.MemoryOrM2MDstDataSize = LL_DMA_MDATAALIGN_HALFWORD;
    d.NbData                 = 2u * AU_N;
    d.Priority               = LL_DMA_PRIORITY_MEDIUM;
    LL_DMA_Init(DMA1, AU_DMA_CH, &d);
    LL_DMA_ClearFlag_GI1(DMA1);
    LL_DMA_EnableIT_HT(DMA1, AU_DMA_CH);
    LL_DMA_EnableIT_TC(DMA1, AU_DMA_CH);
    NVIC_SetPriority(DMA1_Channel1_IRQn, 2);
    NVIC_EnableIRQ(DMA1_Channel1_IRQn);
    LL_DMA_EnableChannel(DMA1, AU_DMA_CH);

    LL_APB1_GRP1_EnableClock(LL_APB1_GRP1_PERIPH_TIM3);
    LL_TIM_DisableCounter(AU_TIM);
    LL_TIM_SetPrescaler(AU_TIM, 0);
    LL_TIM_SetAutoReload(AU_TIM, AU_ARR - 1u);
    LL_TIM_SetTriggerOutput(AU_TIM, LL_TIM_TRGO_UPDATE);
    LL_TIM_GenerateEvent_UPDATE(AU_TIM);
    for (uint8_t i = 0; i < 2u * AU_N; i++)
        au_buf[i] = 2048;
    sFill = 0;
    sPhase = sSkip = 0;
    sFlags = 1;
    ARX_Reset();                             /* the phone: a gap before this frame */
    au_irqs = 0;
    au_last_irqs = 0;
    au_stuck = 0;
    LL_ADC_REG_StartConversionExtTrig(ADC1, LL_ADC_REG_TRIG_EXT_RISING);
    LL_TIM_EnableCounter(AU_TIM);
    au_on = true;
}

/* TIM3 already stopped: no external trigger either, then let a conversion in
 * flight finish on its own (single mode, 54 ADC clocks = 4.5 us at PCLK/4;
 * the loop is some 25 us). This series has no stop command (py32f071_ll_adc.h). */
static void adc_stop_ext(void)
{
    LL_ADC_REG_StopConversionExtTrig(ADC1);
    for (volatile uint16_t n = 0; n < 150u; n++)
        ;
}

static void capture_stop(void)
{
    if (!au_on)
        return;
    au_on = false;
    LL_TIM_DisableCounter(AU_TIM);
    adc_stop_ext();
    NVIC_DisableIRQ(DMA1_Channel1_IRQn);
    LL_DMA_DisableChannel(DMA1, AU_DMA_CH);
    /* give the regular group back to the battery (as BOARD_ADC_Init) */
    LL_ADC_REG_SetDMATransfer(ADC1, LL_ADC_REG_DMA_TRANSFER_NONE);
    LL_ADC_REG_SetTriggerSource(ADC1, LL_ADC_REG_TRIG_SOFTWARE);
    LL_ADC_REG_SetSequencerRanks(ADC1, LL_ADC_REG_RANK_1, LL_ADC_CHANNEL_8);
    sFill = 0;                              /* the part of a frame is dropped */
}

/* An overlay app is about to own the ADC (af_capture, battery): stop the
 * squelch capture; K10_AUDIO_Service10ms starts it again after the app. The
 * app's stack may overwrite the buffers (APP_LENT): nothing in them counts. */
void K10_AUDIO_Pause(void)
{
    sApp = false;
    capture_stop();
    sTail = sHead;
    ARX_Release();
}

/* The app that runs (Sat) receives with k10_tune: audio to the phone goes on. Its
 * stack must stay above the APP_LENT buffers: tools/check_app_stack.py. */
void K10_AUDIO_App(bool on) { sApp = on; }

/* Tuned on the radio while the phone listens: the phone app asks where the receiver is
 * only when no audio comes. So the audio waits until it has asked, 6 s at most. */
static uint32_t sHold;
void K10_AUDIO_Hold(bool on) { sHold = on ? SCHEDULER_GetTick10ms() + 600u : 0u; }

uint8_t K10_AUDIO_Set(bool on)
{
    if (on && !K10_BLE_Linked())
        return 2;
    if (on && !sOn) {
        K10_PROTO_Wake();
        K10_BLE_ClearScratch();
        sHead = sTail = 0;
        sDropped = sSent = 0;
        sFill = 0;
        sPhase = sSkip = 0;
        sFlags = 1;
    }
    sOn = on;
    return 0;
}

bool K10_AUDIO_IsOn(void)     { return sOn; }

/* the frame buffers while audio is off (the BLE driver stages the module hook there) */
uint8_t *K10_AUDIO_Scratch(void)
{
    if (APP_OverlayRunning())       /* sFrame is the app's stack (APP_LENT), and no audio is sent */
        return K10_APRS_Scratch();
    return sOn ? NULL : sFrame[0];
}
_Static_assert(sizeof(sFrame) >= 256u, "the hook staging needs 256 B");
bool K10_AUDIO_Capturing(void) { return au_on; }

void K10_AUDIO_Status(uint8_t out[8])
{
    out[0] = sOn;
    out[1] = au_on;
    out[2] = sSeq;
    out[3] = AU_WAITING();
    out[4] = (uint8_t)sDropped; out[5] = (uint8_t)(sDropped >> 8);
    out[6] = (uint8_t)sSent;    out[7] = (uint8_t)(sSent >> 8);
}

void K10_AUDIO_Service10ms(void)
{
    if (sOn && !K10_BLE_Linked())           /* the phone is gone: stop until asked again */
        K10_AUDIO_Set(false);
    /* squelch open (or Si4732 active while phone wants audio), and the phone wants audio or the standby screen decodes APRS */
    const bool app = APP_OverlayRunning();   /* called from its get_key then: not while it transmits */
    if (sHold && (int32_t)(SCHEDULER_GetTick10ms() - sHold) >= 0)
        sHold = 0;
    const bool rx = app ? sOn && sApp && !sHold && !BK4819_IsGpioOutSet(BK4819_GPIO1_PIN29_PA_ENABLE) :
                    (FUNCTION_IsRx() && (sOn || gScreenToDisplay == DISPLAY_MAIN)) ||
                    (sOn && K10_PROTO_SiActive());
    const bool adc_free = au_on || (LL_ADC_REG_GetTriggerSource(ADC1) == LL_ADC_REG_TRIG_SOFTWARE &&
                                    LL_ADC_REG_GetDMATransfer(ADC1) == LL_ADC_REG_DMA_TRANSFER_NONE);
    if (rx && adc_free) capture_start(); else if (!rx) capture_stop();

    if (au_on) {                            /* a stalled DMA (ADC hung): reset the ADC */
        const uint16_t irqs = au_irqs;
        if (irqs != au_last_irqs) {
            au_last_irqs = irqs;
            au_stuck = 0;
        } else if (++au_stuck >= 3) {
            capture_stop();
            LL_APB1_GRP2_ForceReset(LL_APB1_GRP2_PERIPH_ADC1);
            LL_APB1_GRP2_ReleaseReset(LL_APB1_GRP2_PERIPH_ADC1);
            BOARD_ADC_Init();
            capture_start();
        }
    }

    static uint8_t wait;
    if (sOn && au_on && ++wait >= 100u) {
        wait = 0;
        if (!K10_PROTO_SiRsq(&sLevel[0], &sLevel[1]))
        {                                   /* 7 bits in the frame: -130 dBm came out as -2 */
            const int16_t d = app ? BK4819_GetRSSI_dBm() : gK10VfoRssi[gEeprom.RX_VFO];
            sLevel[0] = sLevel[1] = d < -127 ? 127u : (uint8_t)-d;
        }
    }

    if (sOn && sHead != sTail && K10_BLE_SendAudio(sFrame[sTail % AU_SLOTS], K10_AUDIO_PAYLOAD)) {
        sTail = AU_NEXT(sTail);
        sSent++;
    }
}

/* Battery while sampling: pause TIM3, one software conversion of channel 8,
 * then back to channel 9 / TIM3 / DMA. Seldom: every reading stops the sample
 * clock for some 20 us (a pause the APRS decoder rides through). */
uint16_t K10_AUDIO_ReadBattery(void)
{
    static uint16_t v;
    static uint8_t  skip;
    if (v && skip) {
        skip--;
        return v;
    }
    skip = 40;
    __disable_irq();
    LL_TIM_DisableCounter(AU_TIM);
    __enable_irq();
    adc_stop_ext();
    LL_ADC_REG_SetDMATransfer(ADC1, LL_ADC_REG_DMA_TRANSFER_NONE);
    LL_ADC_REG_SetTriggerSource(ADC1, LL_ADC_REG_TRIG_SOFTWARE);
    LL_ADC_REG_SetSequencerRanks(ADC1, LL_ADC_REG_RANK_1, LL_ADC_CHANNEL_8);
    LL_ADC_ClearFlag_EOS(ADC1);
    LL_ADC_REG_StartConversionSWStart(ADC1);
    for (uint16_t n = 0; !LL_ADC_IsActiveFlag_EOS(ADC1) && n < 2000u; n++)
        ;
    v = LL_ADC_REG_ReadConversionData12(ADC1);
    LL_ADC_REG_SetSequencerRanks(ADC1, LL_ADC_REG_RANK_1, LL_ADC_CHANNEL_9);
    LL_ADC_REG_SetTriggerSource(ADC1, LL_ADC_REG_TRIG_EXT_TIM3_TRGO);
    LL_ADC_REG_SetDMATransfer(ADC1, LL_ADC_REG_DMA_TRANSFER_UNLIMITED);
    LL_ADC_REG_StartConversionExtTrig(ADC1, LL_ADC_REG_TRIG_EXT_RISING);
    LL_TIM_EnableCounter(AU_TIM);
    return v;
}
