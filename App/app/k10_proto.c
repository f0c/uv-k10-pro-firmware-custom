/* UV-K10 Pro: radio actions behind the stock serial/BLE calibration commands.
 * See k10_proto.h and the dispatch in app/uart.c. */

#include <string.h>

#include "app/app.h"
#include "app/k10_audio.h"
#include "app/k10_clock.h"
#include "app/k10_proto.h"
#include "app/uart.h"
#include "app/chFrScanner.h"
#include "apps/app_api.h"
#include "apps/app_overlay.h"
#include "driver/bk4819.h"
#include "driver/k10_ble.h"
#include "frequencies.h"
#include "functions.h"
#include "misc.h"
#include "radio.h"
#include "settings.h"
#include "audio.h"
#include "driver/py25q16.h"
#include "driver/si4732.h"
#include "driver/st7565.h"
#include "external/printf/printf.h"
#include "ui/helper.h"
#include "ui/multiboot.h"
#include "ui/inputbox.h"
#include "ui/ui.h"
#ifdef ENABLE_FMRADIO_EMBEDDED
#include "app/fm.h"
#endif

static bool    gCalTx;
static int16_t gCalBias = -1;
static uint8_t gCalGain;
static uint8_t gCalTx500ms;

void K10_PROTO_Tune(uint32_t hz, const uint8_t *sq, const int16_t *xtal)
{
    K10_PROTO_StopTx();

    const uint8_t  vfo = gEeprom.TX_VFO;
    VFO_Info_t    *v   = &gEeprom.VfoInfo[vfo];
    const uint32_t f   = hz / 10u;                 /* 10 Hz units, like stock */
    const FREQUENCY_Band_t band = FREQUENCY_GetBand(f);

    gEeprom.ScreenChannel[vfo] = band + FREQ_CHANNEL_FIRST;
    gEeprom.FreqChannel[vfo]   = band + FREQ_CHANNEL_FIRST;
    SETTINGS_SaveVfoIndices();
    RADIO_ConfigureChannel(vfo, VFO_CONFIGURE_RELOAD);

    v->freq_config_RX.Frequency      = f;
    v->freq_config_TX.Frequency      = f;
    v->TX_OFFSET_FREQUENCY           = 0;
    v->TX_OFFSET_FREQUENCY_DIRECTION = TX_OFFSET_FREQUENCY_DIRECTION_OFF;
    SETTINGS_SaveChannel(v->CHANNEL_SAVE, vfo, v, 1);
    RADIO_ConfigureChannel(vfo, VFO_CONFIGURE_RELOAD);

    if (sq) {   /* stock VFO +0x64..+0x69 = the same six thresholds, same order */
        uint8_t *t = &v->SquelchOpenRSSIThresh;
        for (uint8_t i = 0; i < 6; i++) {
            const uint16_t x = (uint16_t)(sq[i * 2] | (sq[i * 2 + 1] << 8));
            if (x != 0xFFFFu)
                t[i] = (uint8_t)x;
        }
    }

    RADIO_SelectVfos();
    RADIO_SetupRegisters(true);
    if (xtal)
        BK4819_WriteRegister(BK4819_REG_3B, (uint16_t)(22656 + *xtal));

    gUpdateStatus  = true;
    gUpdateDisplay = true;
}

static uint8_t k10_match_ctcss(uint16_t tenths_hz)
{
    uint8_t best = 0;
    uint16_t best_diff = 0xFFFFu;
    for (uint8_t i = 0; i < 50u; i++) {
        uint16_t opt = CTCSS_Options[i];
        uint16_t diff = (opt >= tenths_hz) ? (opt - tenths_hz) : (tenths_hz - opt);
        if (diff < best_diff) {
            best_diff = diff;
            best = i;
        }
    }
    return best;
}

/* 500 ms steps left before the radio goes back to the user's settings after the phone
 * opened the squelch for a pass: it only counts while the phone is away. 0 = not opened by a phone. */
static uint8_t gPassLeft;
#define PASS_AWAY 120u                          /* 1 min */

uint8_t K10_PROTO_LiveTune(uint32_t rx_hz, uint32_t tx_hz,
                           uint16_t tx_ctcss_tenths, uint16_t rx_ctcss_tenths,
                           uint8_t flags, uint8_t req_vfo,
                           uint8_t modulation, uint8_t bandwidth)
{
    if (gCurrentFunction == FUNCTION_TRANSMIT || BK4819_IsGpioOutSet(BK4819_GPIO1_PIN29_PA_ENABLE))   /* or an app does */
        return 1u;

    const uint32_t rx_f = rx_hz / 10u;
    if (rx_f < 1800000u || rx_f > 130000000u)
        return 2u;

    /* a scan would move the receiver on. Not under an app: stopping it writes flash */
    if (gScanStateDir != SCAN_OFF && !APP_OverlayRunning()) {
        gScanKeepResult = false;
        CHFRSCANNER_Stop();
    }

    const uint8_t vfo = (req_vfo <= 1u) ? req_vfo : gEeprom.TX_VFO;
    VFO_Info_t *v = &gEeprom.VfoInfo[vfo];
    const FREQUENCY_Band_t new_band = FREQUENCY_GetBand(rx_f);
    const uint16_t target_ch = (uint16_t)(new_band + FREQ_CHANNEL_FIRST);

    const bool band_changed = (v->Band != (uint16_t)new_band) || (gEeprom.ScreenChannel[vfo] != target_ch);
    bool mode_changed = false;

    /* Switch VFO into frequency mode in RAM (no flash write unless requested) */
    gEeprom.ScreenChannel[vfo] = target_ch;
    gEeprom.FreqChannel[vfo]   = target_ch;
    v->CHANNEL_SAVE            = target_ch;
    v->Band                    = (uint16_t)new_band;

    uint32_t tx_f;
    if (tx_hz != 0u) {
        tx_f = tx_hz / 10u;
    } else {
        tx_f = rx_f;
    }

    v->freq_config_RX.Frequency = rx_f;
    v->freq_config_TX.Frequency = tx_f;
    v->pRX = &v->freq_config_RX;
    v->pTX = &v->freq_config_TX;
    v->FrequencyReverse = false;

    if (tx_f == rx_f) {
        v->TX_OFFSET_FREQUENCY           = 0;
        v->TX_OFFSET_FREQUENCY_DIRECTION = TX_OFFSET_FREQUENCY_DIRECTION_OFF;
    } else if (tx_f > rx_f) {
        v->TX_OFFSET_FREQUENCY           = tx_f - rx_f;
        v->TX_OFFSET_FREQUENCY_DIRECTION = TX_OFFSET_FREQUENCY_DIRECTION_ADD;
    } else {
        v->TX_OFFSET_FREQUENCY           = rx_f - tx_f;
        v->TX_OFFSET_FREQUENCY_DIRECTION = TX_OFFSET_FREQUENCY_DIRECTION_SUB;
    }

    if (tx_ctcss_tenths != 0xFFFFu) {
        if (tx_ctcss_tenths == 0u) {
            v->freq_config_TX.CodeType = CODE_TYPE_OFF;
            v->freq_config_TX.Code     = 0;
        } else {
            v->freq_config_TX.CodeType = CODE_TYPE_CONTINUOUS_TONE;
            v->freq_config_TX.Code     = k10_match_ctcss(tx_ctcss_tenths);
        }
    }

    if (rx_ctcss_tenths != 0xFFFFu) {
        DCS_CodeType_t new_ct = (rx_ctcss_tenths == 0u) ? CODE_TYPE_OFF : CODE_TYPE_CONTINUOUS_TONE;
        uint8_t new_code = (rx_ctcss_tenths == 0u) ? 0u : k10_match_ctcss(rx_ctcss_tenths);
        if (v->freq_config_RX.CodeType != new_ct || v->freq_config_RX.Code != new_code) {
            v->freq_config_RX.CodeType = new_ct;
            v->freq_config_RX.Code     = new_code;
            mode_changed = true;
        }
    }

    if (modulation != 0xFFu && modulation < MODULATION_UKNOWN && v->Modulation != (ModulationMode_t)modulation) {
        v->Modulation = (ModulationMode_t)modulation;
        mode_changed = true;
    }
    if (bandwidth <= 1u && v->CHANNEL_BANDWIDTH != bandwidth) {
        v->CHANNEL_BANDWIDTH = bandwidth;
        mode_changed = true;
    }

    /* bits 7..4: squelch level + 1 until the next reload (0x07D2), RAM only. A
     * satellite fades in and out: with the squelch closed there is no audio.
     * The user's own level is what a settings save meanwhile must write. */
    if (flags >> 4 && gEeprom.SQUELCH_LEVEL != (flags >> 4) - 1u) {
        if (gSquelchLevelOriginal == 10)
            gSquelchLevelOriginal = gEeprom.SQUELCH_LEVEL;
        gEeprom.SQUELCH_LEVEL = (uint8_t)((flags >> 4) - 1u);
        if (K10_BLE_Linked())
            gPassLeft = PASS_AWAY;
        mode_changed = true;
    }

    /* a pass (squelch given): dual watch may have left the receiver on the other VFO */
    if (flags >> 4 && gEeprom.RX_VFO != vfo) {
        gEeprom.RX_VFO = vfo;
        mode_changed = true;
    }

    /* also when only the transmit frequency moved: another band, another PA calibration */
    RADIO_ConfigureSquelchAndOutputPower(v);
    if (band_changed || mode_changed) {
        RADIO_SelectVfos();
        if (flags >> 4) {                   /* cross-band without dual watch would receive on the other one */
            gEeprom.RX_VFO = vfo;
            gRxVfo = v;
        }
        RADIO_SetupRegisters(FUNCTION_IsRx());      /* a reception going on starts again, or its speaker stays off */
    } else if (vfo == gEeprom.RX_VFO) {
        /* In-band: the chip takes the frequency on a rising edge of the VCO
         * calibration bit; the receive chain stays on, no gap (K1 r57, docs/44) */
        BK4819_SetFrequency(rx_f);
        const uint16_t r30 = BK4819_ReadRegister(BK4819_REG_30);
        BK4819_WriteRegister(BK4819_REG_30, r30 & ~BK4819_REG_30_ENABLE_VCO_CALIB);
        BK4819_WriteRegister(BK4819_REG_30, r30);
    }

    gUpdateStatus  = true;
    gUpdateDisplay = true;
    return 0u;
}

void K10_PROTO_CalTx(uint32_t hz, int16_t bias, uint8_t gain, int16_t xtal)
{
    K10_PROTO_Tune(hz, NULL, &xtal);
    gCalBias    = bias;
    gCalGain    = gain > 63 ? 63 : gain;
    gCalTx      = true;
    gCalTx500ms = 0;
    gFlagPrepareTX = true;          /* main loop: RADIO_PrepareTX -> FUNCTION_TRANSMIT */
}

bool K10_PROTO_CalTxActive(void) { return gCalTx; }

void K10_PROTO_StopTx(void)
{
    if (!gCalTx)
        return;
    gCalTx = false;
    gFlagPrepareTX = false;
    if (gCurrentFunction == FUNCTION_TRANSMIT) {
        APP_HandleEndTransmission();
        RADIO_SetVfoState(VFO_STATE_NORMAL);
    }
    gUpdateStatus  = true;
    gUpdateDisplay = true;
}

void K10_PROTO_PaHook(void)
{
    if (!gCalTx)
        return;
    const uint8_t bias = gCalBias >= 0 ? (uint8_t)gCalBias : gCurrentVfo->TXP_CalculatedSetting;
    BK4819_WriteRegister(BK4819_REG_36, (uint16_t)((bias << 8) | 0x80u | gCalGain));
}

/* A pass armed on the phone: a minute before AOS, or at once when it is later, the
 * Sat app opens, once. Only while the phone wants the audio (armed, not taken back),
 * and never over a transmission, a menu, an entry or the short wave receiver. */
static uint32_t gSatAos, gSatLos;
static uint8_t gSiReq[APP_K10_SI_REQ];      /* what the phone wants of the Si4732, until SW Radio takes it */
static uint8_t gSiAge;                      /* 500 ms steps a request for the Si4732 waits */
static void si_due(void);
static bool open_app(uint8_t shortcut)      /* false: not now */
{
    if (gScreenToDisplay != DISPLAY_MAIN || gCurrentFunction == FUNCTION_TRANSMIT || gInputBoxIndex)
        return false;
    if (APP_LaunchOverlayShortcut(shortcut) == APP_OK)
        APP_WaitKeyRelease();
    gUpdateStatus  = true;
    gUpdateDisplay = true;
    return true;
}
static uint8_t gSatOff;                     /* 500 ms steps with the phone there but its audio off */
void K10_PROTO_SatPass(uint32_t aos, uint32_t los) { gSatAos = aos; gSatLos = los; gSatOff = 0; }
static void sat_due(void)
{
    const uint32_t now = K10_Clock_Utc();
    if (K10_AUDIO_IsOn() || !K10_BLE_Linked())
        gSatOff = 0;
    if (now >= gSatLos || ++gSatOff > 60u) {     /* over, or taken back on the phone */
        gSatLos = 0;
        return;
    }
    const uint32_t los = gSatLos;
    if (now + 60u < gSatAos || !K10_AUDIO_IsOn())
        return;
    gSatLos = 0;                            /* first: another may come while Sat runs */
    if (!open_app(APP_SHORTCUT_SAT))
        gSatLos = los;
}

void K10_PROTO_Tick500ms(void)
{
    MB_HostTick500ms();
    if (gK10ReloadDue)
        UART_K10_Reload();
    if (gSatLos)
        sat_due();
    if (gSiReq[0])
        si_due();
    if (gPassLeft) {
        if (gSquelchLevelOriginal == 10) {      /* reloaded, or set in the menu */
            gPassLeft = 0;
        } else if (K10_BLE_Linked()) {
            gPassLeft = PASS_AWAY;
        } else if (--gPassLeft == 0) {
            UART_K10_Reload();                      /* it went away in the middle: no endless noise on the satellite */
        }
    }
    if (!gCalTx)
        return;
    /* RADIO_PrepareTX refused (TX lock / band), or the safety limit */
    static uint8_t idle;
    idle = (gCurrentFunction == FUNCTION_TRANSMIT) ? 0 : idle + 1;
    if (idle > 4 || ++gCalTx500ms > 60)
        K10_PROTO_StopTx();
}

/* ------------------------------------------------------------------ Si4732
 * The overlay app SW Radio (App/apps/siradio) works the chip. Here is what has to
 * be there all the time: the phone's commands (0x07D6), which open the app, wait for
 * it to take them and are answered with its reply; its state, for the phone and the
 * audio; and the crystal calibration.
 * Stock 0x02D9 / 0x02E0 tune the Si4732 in AM (stock mode 1); 0x02D9 also sets
 * REFCLK_FREQ (the receiver's crystal calibration, stock settings +0x1E), which
 * we keep at external flash 0xE0F10. 0x02DB reads RSSI / SNR. */
#define SI_CAL_ADDR  0x0E0F10u
#define SI_CAL_MAGIC 0x5349u           /* "SI" */

static uint16_t gSiRef;

uint16_t K10_PROTO_SiRefclk(void)
{
    if (gSiRef == 0) {
        struct { uint16_t magic, ref; } b;
        PY25Q16_ReadBuffer(SI_CAL_ADDR, &b, sizeof(b));
        gSiRef = (b.magic == SI_CAL_MAGIC && b.ref >= 31130u && b.ref <= 34406u) ? b.ref : 32768u;
    }
    return gSiRef;
}

/* Out of power save, before the Si4732 comes up or the phone listens (neither
 * lets it start again, app.c). In it the BK4829 is awake for 100 ms in 500: its
 * output stage then cuts the Si4732 off twice a second, and up to 400 ms of the
 * start of a signal are missed, an APRS packet with them. */
void K10_PROTO_Wake(void)
{
    if (gCurrentFunction == FUNCTION_POWER_SAVE)
        FUNCTION_Select(FUNCTION_FOREGROUND);
}

static K10_SiStatus_t gSi;                  /* as the app last told */
static uint16_t gSiReplyId;                 /* its answer is due, 0 = none */
static uint32_t gSiPort;

const K10_SiStatus_t *K10_PROTO_Si(void) { return &gSi; }
bool K10_PROTO_SiActive(void) { return gSi.Active != 0u; }

/* the audio to the VFO again */
static void si_off(void)
{
    K10_AfDac(true);
    AUDIO_AudioPathOff();
    gEnableSpeaker = false;
}

/* the app has ended, however: the chip is off by then unless it broke down */
void K10_PROTO_SiEnd(void)
{
    if (gSi.Active) {
        SI4732_PowerDown();
        si_off();
    }
    gSi.Active = gSi.Rssi = gSi.Snr = 0u;
}

int K10_PROTO_SiService(void *p, uint16_t flags)
{
    const bool was = gSi.Active;
    if (flags & APP_K10_SI_SCAN) {
        if (gSiReplyId && (flags >> 8) <= 64u)
            UART_K10_SiReply(gSiPort, gSiReplyId, p, (uint8_t)(flags >> 8));
        gSiReplyId = 0;
        return 0;
    }
    memcpy(&gSi, p, sizeof(gSi));
    if ((flags & APP_K10_SI_ANSWER) && gSiReplyId) {
        UART_K10_SiReply(gSiPort, gSiReplyId, &gSi, sizeof(gSi));
        gSiReplyId = 0;
    }
    if (gSi.Active) {
        const bool muted = gSi.Reserved & 1u;       /* the phone alone listens */
        K10_AfDac(false);                           /* no write if it is off */
        if (!was || gEnableSpeaker == muted) {
            BK4819_SetAF(BK4819_AF_MUTE);
            if (muted)
                AUDIO_AudioPathOff();
            else
                AUDIO_AudioPathOn();
            gEnableSpeaker = !muted;
        }
    } else if (was) {
        si_off();
    }
    if (!gSiReq[0])
        return 0;
    memcpy(p, gSiReq, sizeof(gSiReq));
    gSiReq[0] = 0;
    return 1;
}

bool K10_PROTO_SiRemote(uint32_t port, uint16_t id, const uint8_t *req, uint16_t n, K10_SiStatus_t *out)
{
    const uint8_t op = n ? req[0] : 0u;
    uint8_t st = 0;
    gSi.Present = SI4732_Detect();
    if (!gSi.Present) {
        st = 1;
    } else if (op == 1u && gCurrentFunction == FUNCTION_TRANSMIT) {
        st = 3;
    } else if (op > 3u || (op == 1u && n < 6u) || (op == 3u && (n < 9u || !gSi.Active || req[1] > 1u || req[1] != gSi.Mode))) {
        st = 2;                                     /* a scan: only of what it plays */
    } else if ((op & 1u) || (op == 2u && APP_PhoneWelcome() == APP_PHONE_SW)) {
        memset(gSiReq, 0xFF, sizeof(gSiReq));       /* 0xFF: as it is */
        gSiReq[6] = gSiReq[7] = 0;                  /* no BFO */
        memcpy(gSiReq, req, n < sizeof(gSiReq) ? n : sizeof(gSiReq));
        gSiAge     = 0;
        gSiPort    = port;
        gSiReplyId = id;
        return false;
    }
    *out = gSi;
    out->Status = st;
    return true;
}

/* no app has taken the request: it opens now. Not over a menu or an entry: the
 * request waits a while, the phone asks again. */
static void si_due(void)
{
    if (++gSiAge > 8u) {
        gSiReq[0] = 0;
        gSiReplyId = 0;
        return;
    }
    K10_PROTO_Wake();
    if (!open_app(APP_SHORTCUT_SWRADIO) || !gSiReq[0])
        return;
    gSiReq[0] = 0;                                  /* not installed */
    if (gSiReplyId) {
        gSi.Status = 4;
        UART_K10_SiReply(gSiPort, gSiReplyId, &gSi, sizeof(gSi));
        gSiReplyId = 0;
    }
}

uint8_t K10_PROTO_SiTune(uint32_t hz, const uint16_t *refclk)
{
    if (refclk && *refclk >= 31130u && *refclk <= 34406u && *refclk != K10_PROTO_SiRefclk()) {
        struct { uint16_t magic, ref; } b = { SI_CAL_MAGIC, *refclk };
        PY25Q16_WriteBuffer(SI_CAL_ADDR, &b, sizeof(b), false);
        gSiRef = *refclk;
    }
    const uint8_t req[6] = { 1, 1, (uint8_t)hz, (uint8_t)(hz >> 8), (uint8_t)(hz >> 16), (uint8_t)(hz >> 24) };
    K10_SiStatus_t st;
    return K10_PROTO_SiRemote(0, 0, req, sizeof(req), &st) ? 1u : 0u;
}
