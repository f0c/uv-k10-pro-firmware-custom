#!/usr/bin/env python3
"""Live tuning (0x07D0) on this computer: the firmware's own K10_PROTO_LiveTune and
RADIO_ConfigureSquelchAndOutputPower, cut out of the sources and compiled against small stand-ins.
The transmit power must follow the transmit band, the squelch thresholds must be the calibrated
ones, and the user's squelch level must survive a settings save."""
import os, re, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
def cut(path, name):
    m = re.search(r"^[a-z_0-9A-Z]+ \**" + name + r"\([^;{]*\)\n\{.*?^\}\n", open(os.path.join(ROOT, path)).read(), re.S | re.M)
    assert m, name
    return m.group(0)
P = open(os.path.join(ROOT, "App/app/k10_proto.c")).read()
away = P[P.index("static uint8_t gPassLeft;"):P.index("uint8_t K10_PROTO_LiveTune(")]
live = away + cut("App/app/k10_proto.c", "K10_PROTO_LiveTune") + P[P.index("static uint32_t gSatAos, gSatLos;"):P.index("void K10_PROTO_Tick500ms(void)")] + cut("App/app/k10_proto.c", "K10_PROTO_Tick500ms")
freq = cut("App/frequencies.c", "TX_freq_check")
O = open(os.path.join(ROOT, "App/apps/app_overlay.c")).read()
app = O[O.index("static struct { bool on, phone, reload; uint8_t sql, sql_user, cross;"):O.index("static const app_api_t app_api =")].rsplit("#endif", 1)[0]
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#define ARRAY_SIZE(a) (sizeof(a) / sizeof((a)[0]))
typedef int FREQUENCY_Band_t, DCS_CodeType_t, ModulationMode_t;
enum { CODE_TYPE_OFF, CODE_TYPE_CONTINUOUS_TONE }; enum { MODULATION_FM, MODULATION_AM, MODULATION_USB, MODULATION_UKNOWN };
enum { TX_OFFSET_FREQUENCY_DIRECTION_OFF, TX_OFFSET_FREQUENCY_DIRECTION_ADD, TX_OFFSET_FREQUENCY_DIRECTION_SUB };
enum { FUNCTION_FOREGROUND, FUNCTION_TRANSMIT }; enum { FREQ_CHANNEL_FIRST = 1024, BK4819_REG_30 = 0x30, BK4819_REG_30_ENABLE_VCO_CALIB = 0x8000 };
typedef struct { uint32_t Frequency; int CodeType; uint8_t Code; } FC;
typedef struct { FC freq_config_RX, freq_config_TX, *pRX, *pTX; uint32_t TX_OFFSET_FREQUENCY; int TX_OFFSET_FREQUENCY_DIRECTION; bool FrequencyReverse; uint16_t Band, CHANNEL_SAVE; int Modulation; uint8_t CHANNEL_BANDWIDTH; bool TX_LOCK; int power_band; } VFO_Info_t;
static struct { uint8_t TX_VFO, RX_VFO, SQUELCH_LEVEL, CROSS_BAND_RX_TX; uint16_t ScreenChannel[2], FreqChannel[2]; VFO_Info_t VfoInfo[2]; } gEeprom;
static int gCurrentFunction; static bool gUpdateStatus, gUpdateDisplay; static uint8_t gSquelchLevelOriginal = 10; static int setups, moves;
static FREQUENCY_Band_t FREQUENCY_GetBand(uint32_t f) { static const uint32_t lo[7] = { 1800000, 10800000, 13700000, 17400000, 35000000, 40000000, 47000000 }; int b = 6; while (b && f < lo[b]) b--; return b; }
static uint8_t k10_match_ctcss(uint16_t t) { return (uint8_t)(t / 100); }
static void RADIO_ConfigureSquelchAndOutputPower(VFO_Info_t *v) { v->power_band = FREQUENCY_GetBand(v->pTX->Frequency); }
static VFO_Info_t *gRxVfo; static bool cross; static void RADIO_SelectVfos(void) { gEeprom.RX_VFO = cross ? !gEeprom.TX_VFO : gEeprom.TX_VFO; gRxVfo = &gEeprom.VfoInfo[gEeprom.RX_VFO]; } static void RADIO_SetupRegisters(bool b) { (void)b; setups++; }
static void BK4819_SetFrequency(uint32_t f) { (void)f; moves++; } static uint16_t BK4819_ReadRegister(int r) { (void)r; return 0xBFF1; } static void BK4819_WriteRegister(int r, uint16_t v) { (void)r; (void)v; }
static bool linked = true, gCalTx; static uint8_t gCalTx500ms; static void K10_PROTO_StopTx(void) {} static bool K10_BLE_Linked(void) { return linked; } enum { SCAN_OFF }; static bool APP_OverlayRunning(void) { return false; } enum { APP_PHONE_NONE, APP_PHONE_SAT, APP_PHONE_SW }; static bool FUNCTION_IsRx(void) { return false; } static uint32_t utc; static uint32_t K10_Clock_Utc(void) { return utc; } static bool phone_wants, sw; static bool K10_AUDIO_IsOn(void) { return phone_wants; } static bool K10_PROTO_SiActive(void) { return sw; } enum { DISPLAY_MAIN, DISPLAY_MENU }; static int gScreenToDisplay, gInputBoxIndex, opened; enum { APP_SHORTCUT_SAT = 7, APP_SHORTCUT_SWRADIO = 9, APP_OK = 0 }; static int opened_sw; static int APP_LaunchOverlayShortcut(int n) { opened += n == 7; opened_sw += n == 9; return 0; } static bool APP_WaitKeyRelease(void) { return false; } static bool pa; enum { BK4819_GPIO1_PIN29_PA_ENABLE }; static bool BK4819_IsGpioOutSet(int g) { (void)g; return pa; } static int gScanStateDir, stops; static bool gScanKeepResult; static void CHFRSCANNER_Stop(void) { gScanStateDir = 0; stops++; }
""" + live + r"""
#define ENABLE_K10
enum { BAND3_137MHz = 2, BAND4_174MHz, BAND5_350MHz, BAND6_400MHz, BAND7_470MHz }; enum { F_LOCK_DEF, F_LOCK_FCC, F_LOCK_CE, F_LOCK_GB, F_LOCK_430, F_LOCK_438, F_LOCK_PMR, F_LOCK_GMRS_FRS_MURS, F_LOCK_CA, F_LOCK_ALL, F_LOCK_NONE, F_LOCK_LEN };
static const struct { uint32_t lower, upper; } frequencyBandTable[7] = { { 1800000, 10800000 }, { 10800000, 13700000 }, { 13700000, 17400000 }, { 17400000, 35000000 }, { 35000000, 40000000 }, { 40000000, 47000000 }, { 47000000, 130000000 } };
static uint8_t gSetting_F_LOCK; static bool gSetting_350EN = true, gSetting_200TX = true, gSetting_350TX = true, gSetting_500TX = true; static int RX_freq_check(uint32_t f) { return f < 1800000 || f > 130000000 ? -1 : 0; }
""" + freq + r"""
enum { CROSS_BAND_OFF, VFO_CONFIGURE_RELOAD = 2 }; typedef struct { uint32_t rx, tx; uint16_t ctcss; uint8_t am, open; } app_k10_tune_t; static bool phone_audio; static void K10_AUDIO_App(bool on) { phone_audio = on; } static int reloads; static void RADIO_ConfigureChannel(int v, int how) { (void)how; reloads++; gEeprom.VfoInfo[v].TX_LOCK = false; }
""" + app + r"""
static int bad; static void ck(int ok, const char *m) { printf("%s %s\n", ok ? "ok  " : "FAIL", m); bad += !ok; }
#define T(rx, tx, fl) K10_PROTO_LiveTune(rx, tx, 0xFFFF, 0xFFFF, fl, 0, 0xFF, 0xFF)
int main(void) {
    VFO_Info_t *v = &gEeprom.VfoInfo[0]; gEeprom.VfoInfo[1].pTX = &gEeprom.VfoInfo[1].freq_config_TX; gEeprom.SQUELCH_LEVEL = 4;
    ck(T(437550000, 437550000, 0) == 0 && v->power_band == 5, "435 MHz up and down");
    int s = setups; ck(T(437560000, 145990000, 0) == 0 && v->power_band == 2, "only the uplink moves to 145 MHz: its own power calibration");
    ck(setups == s && moves > 0, "the receiver is not set up anew for it: no gap");
    ck(T(437550000, 437550000, 0) == 0 && v->power_band == 5, "and back");
    s = setups; T(437551000, 437551000, 0); ck(setups == s, "a Doppler step stays gapless");
    T(145800000, 435000000, 0); ck(setups == s + 1 && v->power_band == 5 && v->Band == 2, "receive band changed: set up, power of the uplink");
    T(145800000, 0, 0x10); ck(gEeprom.SQUELCH_LEVEL == 0 && gSquelchLevelOriginal == 4, "squelch 0 for the pass, 4 kept for a settings save");
    T(145800000, 0, 0x30); ck(gEeprom.SQUELCH_LEVEL == 2 && gSquelchLevelOriginal == 4, "a second change does not replace it");
    gEeprom.RX_VFO = 1; T(145800500, 0, 0x30); ck(gEeprom.RX_VFO == 0, "dual watch had gone to the other VFO: back on the satellite");
    s = setups; T(145801000, 0, 0x30); ck(setups == s, "and the next step is gapless again");
    cross = true; gEeprom.RX_VFO = 1; T(145801500, 0, 0x30); s = setups; T(145802000, 0, 0x30); ck(gRxVfo == v && setups == s, "cross-band set on the radio: still the satellite's VFO, gapless"); cross = false;
    gScanStateDir = 1; T(145800000, 0, 0x30); ck(stops == 1 && v->freq_config_RX.Frequency == 14580000, "a running scan is stopped first");
    v->Modulation = 0; gScanStateDir = 0; gEeprom.SQUELCH_LEVEL = 4; gSquelchLevelOriginal = 10; T(437550000, 0, 0x10); for (int i = 0; i < 1000; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 0, "phone there: the squelch stays open for the whole pass");
    linked = false; for (int i = 0; i < 118; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 0, "phone away for 59 s: still open"); linked = true; K10_PROTO_Tick500ms(); linked = false; for (int i = 0; i < 118; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 0, "it came back in between: a new minute");
    s = setups; for (int i = 0; i < 4; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 4 && gSquelchLevelOriginal == 10 && setups == s + 1, "gone for a minute: the user's squelch 4 again");
    gSquelchLevelOriginal = 6; gEeprom.SQUELCH_LEVEL = 2; for (int i = 0; i < 400; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 2, "a level set on the radio by hand is left alone");
    linked = false; gSquelchLevelOriginal = 10; gEeprom.SQUELCH_LEVEL = 4; T(437550000, 0, 0x10); for (int i = 0; i < 400; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 0, "tuned over USB, no phone: not touched"); linked = true;
#define TICK(t) (utc = (t), K10_PROTO_Tick500ms(), opened)
    { const uint32_t aos = 1800000000; phone_wants = true;
      K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos - 61) == 0 && TICK(aos - 60) == 1, "a pass armed on the phone: Sat opens 60 s before AOS"); ck(TICK(aos) == 1, "once: not again after EXIT"); opened = 0;
      K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos + 100) == 1, "armed later: at once"); opened = 0;
      phone_wants = false; K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos) == 0, "taken back on the phone: no"); phone_wants = true;
      gScreenToDisplay = DISPLAY_MENU; ck(TICK(aos) == 0, "in a menu: not now"); gScreenToDisplay = DISPLAY_MAIN; gInputBoxIndex = 1; ck(TICK(aos) == 0, "typing: not now"); gInputBoxIndex = 0; sw = true; ck(TICK(aos) == 0, "short wave: not now"); sw = false;
      const int f = gCurrentFunction; gCurrentFunction = FUNCTION_TRANSMIT; ck(TICK(aos) == 0, "transmitting: not now"); gCurrentFunction = f; ck(TICK(aos) == 1, "then it does"); opened = 0;
      K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos + 600) == 0 && TICK(aos + 1) == 0, "over: no more"); K10_PROTO_SatPass(aos, 0); ck(TICK(aos) == 0, "cleared: no"); K10_PROTO_SatPass(aos, aos + 600); ck(TICK(0) == 0, "no clock: no"); K10_PROTO_SatPass(0, 0); }
    { gSiOpen = true; gScreenToDisplay = DISPLAY_MENU; TICK(5); ck(!opened_sw && gSiOpen, "the phone starts the Si4732, a menu is open: not now"); gScreenToDisplay = DISPLAY_MAIN; TICK(5); ck(opened_sw == 1 && !gSiOpen, "then SW Radio opens"); TICK(5); ck(opened_sw == 1, "once"); }
    { gSquelchLevelOriginal = 10; gEeprom.SQUELCH_LEVEL = 5; gEeprom.CROSS_BAND_RX_TX = 1; gEeprom.ScreenChannel[0] = 17; gEeprom.FreqChannel[0] = 1029; const app_k10_tune_t a = { 437800000, 145990000, 670, 0, 1 }, b = { 437799000, 145990100, 670, 0, 1 };
      ck(app_k10_tune(&a) && phone_audio && v->freq_config_RX.Frequency == 43780000 && v->freq_config_TX.Frequency == 14599000 && v->freq_config_TX.CodeType == CODE_TYPE_CONTINUOUS_TONE && v->TX_LOCK && v->power_band == 2 && gEeprom.SQUELCH_LEVEL == 0 && gEeprom.CROSS_BAND_RX_TX == 0, "Sat app: both frequencies, CTCSS up, squelch open, TX lock kept");
      s = setups; ck(app_k10_tune(&b) && setups == s, "its Doppler steps are gapless");
      const app_k10_tune_t hi = { 0 }; ck(app_k10_tune(&hi) && APP_PhoneWelcome() && v->freq_config_RX.Frequency == 43779900, "it only says that it is there: nothing is tuned");
      APP_PhoneTuned(); K10_PROTO_LiveTune(145990000, 437800000, 885, 0, 0x11, 0xFF, 0xFF, 0xFF); ck(app_k10_tune(&a) && v->freq_config_RX.Frequency == 14599000 && v->freq_config_TX.CodeType == CODE_TYPE_CONTINUOUS_TONE, "the phone tuned another transponder with its tone: the app leaves it");
      linked = false; app_k10_tune(&a); ck(v->freq_config_RX.Frequency == 43780000, "the phone is gone: the app tunes"); linked = true;
      APP_PhoneTuned(); K10_PROTO_LiveTune(145990000, 437800000, 885, 0, 0x11, 0xFF, 0xFF, 0xFF); ck(APP_PhoneReload() && app_k10_tune(&a) && v->freq_config_RX.Frequency == 43780000 && app_tune.reload, "the phone is done: the app tunes, the settings are read again when it ends");
      pa = true; ck(K10_PROTO_LiveTune(145990000, 0, 0, 0, 0x10, 0xFF, 0xFF, 0xFF) == 1 && v->freq_config_RX.Frequency == 43780000, "talking: the phone's tuning waits"); pa = false;
      app_tune_restore();      ck(gEeprom.SQUELCH_LEVEL == 5 && gSquelchLevelOriginal == 10 && gEeprom.CROSS_BAND_RX_TX == 1 && gEeprom.ScreenChannel[0] == 17 && gEeprom.FreqChannel[0] == 1029 && reloads == 1, "after the app: channel, squelch and cross-band as before"); app_tune_restore(); ck(reloads == 1 && !APP_PhoneWelcome() && !APP_PhoneReload(), "restored once"); }
    int air = 0, ok = 0; for (gSetting_F_LOCK = 0; gSetting_F_LOCK < F_LOCK_LEN; gSetting_F_LOCK++) { for (uint32_t f = 10800000; f < 13700000; f += 2500) air += TX_freq_check(f) == 0; ok += TX_freq_check(14550000) == 0; } { char m[120]; snprintf(m, sizeof m, "air band 108-137 MHz: %d frequencies free with any F Lock; 145.5 MHz free with %d of them", air, ok); ck(air == 0 && ok == 8 - 1, m); }
    gCurrentFunction = FUNCTION_TRANSMIT; ck(T(145800000, 0, 0) == 1, "refused while transmitting");
    gCurrentFunction = 0; ck(T(1000000, 0, 0) == 2, "refused below 18 MHz"); return bad != 0; }
"""
with tempfile.TemporaryDirectory() as d:
    open(d + "/t.c", "w").write(C); subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", d + "/t.c", "-o", d + "/t"], check=True)
    r = subprocess.run([d + "/t"]).returncode
# the squelch: no loosened thresholds on the K10
cfg = cut("App/radio.c", "RADIO_ConfigureSquelchAndOutputPower"); ref = os.path.join(ROOT, "CMakePresets.json")
ok = "#if ENABLE_SQUELCH_MORE_SENSITIVE && !defined(ENABLE_K10)" in cfg; print("ok  " if ok else "FAIL", "calibrated squelch thresholds"); sys.exit(r or not ok)
