/* UV-K10 Pro: radio actions behind the stock serial/BLE calibration commands.
 * See k10_proto.h and the dispatch in app/uart.c. */

#include <string.h>

#include "app/app.h"
#include "app/k10_audio.h"
#include "app/k10_clock.h"
#include "app/k10_proto.h"
#include "app/uart.h"
#include "app/chFrScanner.h"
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
#include "driver/system.h"
#include "driver/st7565.h"
#include "external/printf/printf.h"
#include "ui/helper.h"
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
static bool gSiOpen;                        /* the phone has just started the Si4732: SW Radio shows it */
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
    if (now + 60u < gSatAos || !K10_AUDIO_IsOn() || K10_PROTO_SiActive())
        return;
    gSatLos = 0;                            /* first: another may come while Sat runs */
    if (!open_app(APP_SHORTCUT_SAT))
        gSatLos = los;
}

void K10_PROTO_Tick500ms(void)
{
    if (gK10ReloadDue)
        UART_K10_Reload();
    if (gSatLos)
        sat_due();
    if (gSiOpen && !FUNCTION_IsRx() && open_app(APP_SHORTCUT_SWRADIO))
        gSiOpen = false;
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
 * Stock 0x02D9 / 0x02E0 tune the Si4732 in AM (stock mode 1); 0x02D9 also sets
 * REFCLK_FREQ (the receiver's crystal calibration, stock settings +0x1E), which
 * we keep at external flash 0xE0F10. 0x02DB reads RSSI / SNR. The chip plays
 * until a key is pressed (PTT also transmits); a VFO reception pauses it. */
#define SI_CAL_ADDR  0x0E0F10u
#define SI_CAL_MAGIC 0x5349u           /* "SI" */

static bool     gSiOn;
/* The VFO has the audio. Under an app it has not: its state is from before */
static bool si_vfo_busy(void) { return !APP_OverlayRunning() && (FUNCTION_IsRx() || gCurrentFunction == FUNCTION_TRANSMIT); }
static uint16_t gSiRef;
static uint8_t  gSiPowerGroup = 0xFFu;   /* 0 FM, 1 AM, 2 SSB, 0xFF off */
static uint8_t  gSiMode       = 1u;      /* 0 FM, 1 AM, 2 LSB, 3 USB */
static uint8_t  gSiBwAm       = 0u;      /* 0..6 (default 6 kHz) */
static uint8_t  gSiBwSsb      = 2u;      /* 0..5 (default 3.0 kHz) */
static uint8_t  gSiAgcAtten   = 0u;      /* 0 = AGC on, 1..37 = manual atten + 1 */
static uint8_t  gSiVol        = 63u;     /* 0..63 */
static uint32_t gSiFreqHz     = 9650000u;
static int16_t  gSiBfoHz      = 0;
static uint8_t  gSiRssi       = 0;
static uint8_t  gSiSnr        = 0;
static bool     gSiSpeakerMuted = false;
static bool     gSiPaused;               /* hard-muted while the VFO receives / transmits */
static bool     gSiTuned;                /* the last tune command was accepted */

uint16_t K10_PROTO_SiRefclk(void)
{
    if (gSiRef == 0) {
        struct { uint16_t magic, ref; } b;
        PY25Q16_ReadBuffer(SI_CAL_ADDR, &b, sizeof(b));
        gSiRef = (b.magic == SI_CAL_MAGIC && b.ref >= 31130u && b.ref <= 34406u) ? b.ref : 32768u;
    }
    return gSiRef;
}

/* Si4732 on the speaker (unless the phone alone listens), the VFO demodulator
 * off: every VFO retune switches that on again */
static void si_apply_speaker(void)
{
    BK4819_SetAF(BK4819_AF_MUTE);
    if (gSiSpeakerMuted)
        AUDIO_AudioPathOff();
    else
        AUDIO_AudioPathOn();
    gEnableSpeaker = !gSiSpeakerMuted;
}

/* After a power-up (which clears the mute): onto the speaker, but a VFO
 * reception or transmission going on keeps the audio */
static void si_start_audio(void)
{
    gSiPaused = si_vfo_busy();
    if (gSiPaused)
        SI4732_SetProperty(0x4001u, 3u);            /* RX_HARD_MUTE, see SiTick10ms */
    else
        si_apply_speaker();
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

/* It does not start: the audio to the VFO again, which a mode before may have taken */
static bool si_failed(void)
{
    gSiOn = true;
    K10_PROTO_SiStop();
    return false;
}

uint8_t K10_PROTO_SiTune(uint32_t hz, const uint16_t *refclk)
{
    if (!SI4732_Detect())
        return 1;
    if (refclk && *refclk >= 31130u && *refclk <= 34406u && *refclk != K10_PROTO_SiRefclk()) {
        struct { uint16_t magic, ref; } b = { SI_CAL_MAGIC, *refclk };
        PY25Q16_WriteBuffer(SI_CAL_ADDR, &b, sizeof(b), false);
        gSiRef = *refclk;
    }
    if (!gSiOn || gSiPowerGroup != 1u) {
#ifdef ENABLE_FMRADIO_EMBEDDED
        if (gFmRadioMode)
            FM_TurnOff();
#endif
        K10_PROTO_Wake();
        if (gSiOn)
            SI4732_PowerDown();
        if (!SI4732_PowerUp(1, K10_PROTO_SiRefclk())) {
            si_failed();
            return 1;
        }
        gSiOn = true;
        gSiPowerGroup = 1u;
        gSiMode = 1u;
        gSiSpeakerMuted = false;
        SI4732_Tune(hz / 10u + 1000u);          /* si_settle() */
        SYSTEM_DelayMs(500);
        si_start_audio();
    } else if (refclk) {
        SI4732_SetProperty(0x0201, K10_PROTO_SiRefclk());
    }
    gSiFreqHz = hz;
    gUpdateStatus  = true;
    gUpdateDisplay = true;
    gSiTuned = SI4732_Tune(hz / 10u);
    return gSiTuned ? 0 : 1;
}

static bool si_remote_rsq(uint8_t *rssi, uint8_t *snr)
{
    if (!gSiOn)
        return false;
    const uint8_t c[2] = { gSiMode == 0u ? 0x23u : 0x43u, 0x01u };
    uint8_t r[8];
    if (!SI4732_Io(c, 2u, r, gSiMode == 0u ? 8u : 6u, 20u))
        return false;
    *rssi = r[4];
    *snr  = r[5];
    return true;
}

bool K10_PROTO_SiRsq(uint8_t *rssi, uint8_t *snr)
{
    return si_remote_rsq(rssi, snr);
}

bool K10_PROTO_SiActive(void) { return gSiOn; }

void K10_PROTO_SiStop(void)
{
    if (!gSiOn)
        return;
    gSiOn = gSiOpen = false;
    gSiPowerGroup = 0xFFu;
    gSiSpeakerMuted = false;
    gSiRssi = 0;
    gSiSnr  = 0;
    gSiPaused = false;
    gSiTuned = false;
    SI4732_PowerDown();
    if (gCurrentFunction != FUNCTION_TRANSMIT) {    /* else the end of the transmission does it */
        K10_AfDac(true);
        AUDIO_AudioPathOff();
        gEnableSpeaker = false;
        RADIO_SetupRegisters(true);
    }
    gUpdateStatus  = true;
    gUpdateDisplay = true;
}

/* The VFO has the audio while it receives or transmits; the Si4732 comes back
 * 1 s after it went quiet. */
void K10_PROTO_SiTick10ms(void)
{
    static uint8_t quiet;
    if (!gSiOn)
        return;
    if (si_vfo_busy()) {
        quiet = 0;
        if (gCurrentFunction != FUNCTION_TRANSMIT)
            K10_AfDac(true);
        if (!gSiPaused) {
            gSiPaused = true;
            SI4732_SetProperty(0x4001u, 3u);        /* RX_HARD_MUTE, both channels */
            gUpdateDisplay = true;
        }
        if (gSiSpeakerMuted && gEnableSpeaker && gCurrentFunction != FUNCTION_TRANSMIT) {
            AUDIO_AudioPathOff();                   /* the phone alone listens */
            gEnableSpeaker = false;
        }
    } else if (gSiPaused) {
        if (++quiet < 100u)
            return;
        gSiPaused = false;
        SI4732_SetProperty(0x4001u, 0u);
        si_apply_speaker();
        gUpdateDisplay = true;
    } else {
        K10_AfDac(false);                           /* every VFO retune turns it on; no write if it is off */
        if (gEnableSpeaker == gSiSpeakerMuted)
            si_apply_speaker();
    }
}

void K10_PROTO_SiDrawScreen(void)
{
    static const char *const kModeNames[4] = { "FM", "AM", "LSB", "USB" };
    char buf[24];

    UI_DisplayClear();
    UI_PrintStringSmallBold("SI4732 BLE", 2, 0, 0);
    UI_PrintStringSmallNormalInverse(kModeNames[gSiMode & 3u], 98, 0, 0);

    if (gSiMode == 0u) {
        sprintf(buf, "%u.%02u MHz",
                (unsigned)(gSiFreqHz / 1000000u),
                (unsigned)((gSiFreqHz / 10000u) % 100u));
    } else if (gSiMode >= 2u) {
        sprintf(buf, "%u.%02u kHz",
                (unsigned)(gSiFreqHz / 1000u),
                (unsigned)((gSiFreqHz / 10u) % 100u));
    } else {
        sprintf(buf, "%u.%01u kHz",
                (unsigned)(gSiFreqHz / 1000u),
                (unsigned)((gSiFreqHz / 100u) % 10u));
    }
    UI_PrintString(buf, 0, LCD_WIDTH, 2, 8);

    if (gSiMode >= 2u) {
        sprintf(buf, "BFO %+dHz VOL:%u", (int)gSiBfoHz, (unsigned)gSiVol);
    } else if (gSiAgcAtten) {
        sprintf(buf, "ATT:%udB  VOL:%u", (unsigned)(gSiAgcAtten - 1u), (unsigned)gSiVol);
    } else {
        sprintf(buf, "AGC:AUTO  VOL:%u", (unsigned)gSiVol);
    }
    UI_PrintStringSmallNormal(buf, 2, 0, 4);

    sprintf(buf, "RSSI:%u  SNR:%u%s", (unsigned)gSiRssi, (unsigned)gSiSnr,
            gSiPaused ? " RX" : gSiSpeakerMuted ? " MUTE" : "");
    UI_PrintStringSmallNormal(buf, 2, 0, 5);

    UI_PrintStringSmallNormal("PRESS KEY TO EXIT", 0, LCD_WIDTH, 6);
    ST7565_BlitFullScreen();
}

static void si_apply_bw(void)
{
    if (gSiMode == 1u)
        SI4732_SetProperty(0x3102u, (uint16_t)(0x0100u | gSiBwAm));
    else if (gSiMode >= 2u)
        SI4732_SetProperty(0x0101u, (uint16_t)(0x9010u | gSiBwSsb));
}

/* FM / AM_AGC_OVERRIDE */
static void si_apply_agc(void)
{
    const uint8_t dis = gSiAgcAtten ? 1u : 0u;
    uint8_t att = gSiAgcAtten ? (uint8_t)(gSiAgcAtten - 1u) : 0u;
    if (gSiMode == 0u && att > 26u) att = 26u;
    else if (att > 36u) att = 36u;
    const uint8_t c[3] = { gSiMode == 0u ? 0x28u : 0x48u, dis, att };
    SI4732_Io(c, 3u, NULL, 0u, 20u);
}

static bool si_remote_powerup(uint8_t mode)
{
    const uint8_t grp = (mode >= 2u) ? 2u : mode;
    if (gSiOn && gSiPowerGroup == grp)
        return true;

#ifdef ENABLE_FMRADIO_EMBEDDED
    if (gFmRadioMode)
        FM_TurnOff();
#endif
    K10_PROTO_Wake();
    if (gSiOn)
        SI4732_PowerDown();

    const uint8_t pu[3] = { 0x01u, (mode == 0u) ? 0x10u : (grp == 2u ? 0x31u : 0x11u), 0x05u };
    if (!SI4732_Io(pu, 3u, NULL, 0u, 800u) || (grp == 2u && !SI4732_LoadSsbPatch()))
        return si_failed();
    gSiOn = true;
    gSiPowerGroup = grp;
    SI4732_SetProperty(0x4000u, gSiVol);
    {
        static const uint8_t ctl[2] = { 0x80u, 0x04u };
        const uint8_t set[2] = { 0x81u, (mode == 0u) ? 0x00u : 0x04u };
        SI4732_Io(ctl, 2u, NULL, 0u, 20u);
        SI4732_Io(set, 2u, NULL, 0u, 20u);
    }
    if (mode != 0u) {
        SI4732_SetProperty(0x3302u, 0u);
        SI4732_SetProperty(0x3103u, 0x7800u);
    }
    SI4732_SetProperty(0x0201u, K10_PROTO_SiRefclk());
    si_start_audio();
    return true;
}

static bool si_remote_tune(void);
/* The crystal needs 500 ms after a power-up. A tune before that leaves the receiver
 * deaf until it goes to another frequency: so there first, and wait. */
static void si_settle(void)
{
    gSiFreqHz += 10000u;
    si_remote_tune();
    gSiFreqHz -= 10000u;
    SYSTEM_DelayMs(500);
}

static bool si_remote_tune(void)
{
    uint8_t c[6] = { 0x40u, 0x01u, 0u, 0u, 0u, 0u };
    uint8_t n = 5u;
    uint16_t v;
    if (gSiMode == 0u) {
        v = (uint16_t)(gSiFreqHz / 10000u);
        c[0] = 0x20u;
        n = 4u;
    } else if (gSiMode >= 2u) {
        const uint32_t k = (gSiFreqHz + 500u) / 1000u;
        v = (uint16_t)k;
        c[1] = (gSiMode == 3u) ? 0x80u : 0x40u;
        c[5] = (k >= 1800u) ? 1u : 0u;
        n = 6u;
        int32_t bfo = ((int32_t)gSiFreqHz - (int32_t)(k * 1000u)) + (int32_t)gSiBfoHz;
        if (bfo > 16000) bfo = 16000;
        else if (bfo < -16000) bfo = -16000;
        SI4732_SetProperty(0x0100u, (uint16_t)(int16_t)bfo);
    } else {
        v = (uint16_t)(gSiFreqHz / 1000u);
    }
    c[2] = (uint8_t)(v >> 8);
    c[3] = (uint8_t)v;
    return SI4732_Io(c, n, NULL, 0u, 100u);
}

static void si_apply_bfo(void)
{
    if (gSiMode < 2u)
        return;
    const uint32_t k = (gSiFreqHz + 500u) / 1000u;
    int32_t bfo = ((int32_t)gSiFreqHz - (int32_t)(k * 1000u)) + (int32_t)gSiBfoHz;
    if (bfo > 16000) bfo = 16000;
    else if (bfo < -16000) bfo = -16000;
    SI4732_SetProperty(0x0100u, (uint16_t)(int16_t)bfo);
}

void K10_PROTO_SiRemote(const uint8_t *req, uint16_t reqLen, K10_SiStatus_t *out)
{
    memset(out, 0, sizeof(*out));
    const bool present = SI4732_Detect();
    out->Present = present ? 1u : 0u;
    const uint8_t op = reqLen ? req[0] : 0u;

    if (!present) {
        out->Status = 1u;
        return;
    }

    if (op == 2u) {
        K10_PROTO_SiStop();
    } else if (op == 1u) {
        if (gCurrentFunction == FUNCTION_TRANSMIT) {
            out->Status = 3u;
        } else if (reqLen < 6u) {
            out->Status = 2u;
        } else {
            const uint8_t mode = req[1];
            const uint32_t hz = (uint32_t)req[2] | ((uint32_t)req[3] << 8) |
                                ((uint32_t)req[4] << 16) | ((uint32_t)req[5] << 24);
            const uint32_t lo = (mode == 0u) ? 64000000u : 150000u;
            const uint32_t hi = (mode == 0u) ? 108000000u : 30000000u;
            if (mode > 3u || hz < lo || hz > hi) {
                out->Status = 2u;
            } else {
                const bool     prevOn    = gSiOn;
                const uint8_t  prevMode  = gSiMode;
                const uint32_t prevFreq  = gSiFreqHz;
                const int16_t  prevBfo   = gSiBfoHz;
                const uint8_t  prevBw    = (prevMode == 1u) ? gSiBwAm : (prevMode >= 2u ? gSiBwSsb : 0u);
                const uint8_t  prevAgc   = gSiAgcAtten;
                const uint8_t  prevVol   = gSiVol;
                const bool     prevMuted = gSiSpeakerMuted;

                if (reqLen >= 8u)
                    gSiBfoHz = (int16_t)(req[6] | (req[7] << 8));
                if (reqLen >= 9u && req[8] != 0xFFu) {
                    if (mode == 1u && req[8] <= 6u) gSiBwAm = req[8];
                    else if (mode >= 2u && req[8] <= 5u) gSiBwSsb = req[8];
                }
                if (reqLen >= 10u && req[9] != 0xFFu)
                    gSiAgcAtten = (req[9] <= 37u) ? req[9] : 37u;
                if (reqLen >= 11u && req[10] != 0xFFu)
                    gSiVol = (req[10] <= 63u) ? req[10] : 63u;
                if (reqLen >= 12u && req[11] != 0xFFu)
                    gSiSpeakerMuted = (req[11] & 0x01u) != 0u;

                gSiMode   = mode;
                gSiFreqHz = hz;

                const uint8_t targetGrp = (mode >= 2u) ? 2u : mode;
                const uint8_t newBw     = (mode == 1u) ? gSiBwAm : (mode >= 2u ? gSiBwSsb : 0u);
                const bool needPowerUp  = !prevOn || gSiPowerGroup != targetGrp;
                /* SSB tunes in 1 kHz steps, the rest is the BFO: inside the same
                 * step only that moves, without the pop of a retune */
                const bool sameStep     = prevFreq == hz ||
                    (mode >= 2u && (prevFreq + 500u) / 1000u == (hz + 500u) / 1000u);
                const bool needRetune   = needPowerUp || (prevMode != mode) || !sameStep || !gSiTuned;

                if (needPowerUp && !si_remote_powerup(mode)) {
                    out->Status = 4u;
                } else {
                    if (needPowerUp || prevVol != gSiVol)
                        SI4732_SetProperty(0x4000u, gSiVol);
                    if (needPowerUp || prevMode != mode || prevBw != newBw)
                        si_apply_bw();
                    if (needPowerUp || prevMode != mode || prevAgc != gSiAgcAtten)
                        si_apply_agc();

                    if (needPowerUp)
                        si_settle();
                    if (needRetune) {
                        gSiTuned = si_remote_tune();
                        if (!gSiTuned)
                            out->Status = 4u;
                    } else if (mode >= 2u && (prevBfo != gSiBfoHz || prevFreq != hz)) {
                        si_apply_bfo();
                    }

                    if (out->Status == 0u) {
                        gSiOpen |= !prevOn && !APP_OverlayRunning();
                        if (prevMuted != gSiSpeakerMuted && !gSiPaused)
                            si_apply_speaker();
                        gUpdateStatus  = true;
                        gUpdateDisplay = true;
                    }
                }
            }
        }
    } else if (op != 0u) {
        out->Status = 2u;
    }

    out->Active   = gSiOn ? 1u : 0u;
    out->Mode     = gSiMode;
    out->Bw       = (gSiMode == 1u) ? gSiBwAm : (gSiMode >= 2u ? gSiBwSsb : 0u);
    out->FreqHz   = gSiFreqHz;
    out->BfoHz    = gSiBfoHz;
    out->AgcAtten = gSiAgcAtten;
    out->Volume   = gSiVol;
    out->Reserved = gSiSpeakerMuted ? 1u : 0u;
    if (gSiOn && si_remote_rsq(&out->Rssi, &out->Snr)) {
        if (out->Rssi != gSiRssi || out->Snr != gSiSnr) {
            gSiRssi = out->Rssi;
            gSiSnr  = out->Snr;
            gUpdateDisplay = true;
        }
    }
}
