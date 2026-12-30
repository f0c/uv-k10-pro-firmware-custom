#!/usr/bin/env python3
"""Live tuning (0x07D0) on this computer: the firmware's own K10_PROTO_LiveTune and
RADIO_ConfigureSquelchAndOutputPower, cut out of the sources and compiled against small stand-ins.
The transmit power must follow the transmit band, the squelch thresholds must be the calibrated
ones, and the user's squelch level must survive a settings save."""
import os, re, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
def cut(path, name):
    m = re.search(r"^[a-z_0-9A-Z ]+ \**" + name + r"\([^;{]*\)\n\{.*?^\}\n", open(os.path.join(ROOT, path)).read(), re.S | re.M)
    assert m, name
    return m.group(0)
P = open(os.path.join(ROOT, "App/app/k10_proto.c")).read(); H = open(os.path.join(ROOT, "App/app/k10_proto.h")).read()
away = P[P.index("static uint8_t gPassLeft;"):P.index("uint8_t K10_PROTO_LiveTune(")]
live = away + cut("App/app/k10_proto.c", "K10_PROTO_LiveTune") + P[P.index("static uint32_t gSatAos, gSatLos;"):P.index("void K10_PROTO_Tick500ms(void)")] + "void MB_HostTick500ms(void) {}\n" + cut("App/app/k10_proto.c", "K10_PROTO_Tick500ms")
F = open(os.path.join(ROOT, "App/frequencies.c")).read()
freq = "#define ENABLE_K10 1\n" + F[F.index("#ifdef ENABLE_K10\n/* never transmit in"):F.index("bool TX_refused(")] + "int32_t TX_freq_check(const uint32_t f);\n" + cut("App/frequencies.c", "TX_refused") + cut("App/frequencies.c", "TX_freq_check")
O = open(os.path.join(ROOT, "App/apps/app_overlay.c")).read()
app = O[O.index("static struct { bool on, phone, reload, welcome; uint8_t sql, sql_user, cross;"):O.index("/* k10_pic: the picture containers")]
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
static VFO_Info_t *gRxVfo; static bool cross; static void RADIO_SelectVfos(void) { gEeprom.RX_VFO = cross ? !gEeprom.TX_VFO : gEeprom.TX_VFO; gRxVfo = &gEeprom.VfoInfo[gEeprom.RX_VFO]; } static bool foreground; static void RADIO_SetupRegisters(bool b) { foreground = b; setups++; }
static void BK4819_SetFrequency(uint32_t f) { (void)f; moves++; } static uint16_t BK4819_ReadRegister(int r) { (void)r; return 0xBFF1; } static void BK4819_WriteRegister(int r, uint16_t v) { (void)r; (void)v; }
static bool linked = true, gCalTx; static uint8_t gCalTx500ms; static void K10_PROTO_StopTx(void) {} static bool K10_BLE_Linked(void) { return linked; } enum { SCAN_OFF }; static bool APP_OverlayRunning(void) { return false; } enum { APP_PHONE_NONE, APP_PHONE_SAT, APP_PHONE_SW }; static bool rx; static bool FUNCTION_IsRx(void) { return rx; } static bool gK10ReloadDue; static int fresh; static void UART_K10_Reload(void) { gK10ReloadDue = gCurrentFunction == FUNCTION_TRANSMIT; if (gK10ReloadDue) return; fresh++; if (gSquelchLevelOriginal < 10) gEeprom.SQUELCH_LEVEL = gSquelchLevelOriginal; gSquelchLevelOriginal = 10; } static uint32_t utc; static uint32_t K10_Clock_Utc(void) { return utc; } static bool phone_wants; static int due_sw; static void si_due(void) { due_sw++; } enum { APP_K10_SI_REQ = 12 }; static bool K10_AUDIO_IsOn(void) { return phone_wants; } enum { DISPLAY_MAIN, DISPLAY_MENU }; static int gScreenToDisplay, gInputBoxIndex, opened; enum { APP_SHORTCUT_SAT = 7, APP_SHORTCUT_SWRADIO = 9, APP_OK = 0 }; static int opened_sw; static int APP_LaunchOverlayShortcut(int n) { opened += n == 7; opened_sw += n == 9; return 0; } static bool APP_WaitKeyRelease(void) { return false; } static bool pa; enum { BK4819_GPIO1_PIN29_PA_ENABLE }; static bool BK4819_IsGpioOutSet(int g) { (void)g; return pa; } static int gScanStateDir, stops; static bool gScanKeepResult; static void CHFRSCANNER_Stop(void) { gScanStateDir = 0; stops++; }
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
    for (int i = 0; i < 4; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 4 && gSquelchLevelOriginal == 10 && fresh == 1, "gone for a minute: the user's squelch and frequency again");
    linked = true; T(437550000, 0, 0x10); linked = false; gCurrentFunction = FUNCTION_TRANSMIT; for (int i = 0; i < 200; i++) K10_PROTO_Tick500ms(); ck(fresh == 1 && gK10ReloadDue, "while the user talks: not yet"); gCurrentFunction = 0; K10_PROTO_Tick500ms(); ck(fresh == 2 && !gK10ReloadDue, "then it is done, once"); K10_PROTO_Tick500ms(); ck(fresh == 2, "and not again"); linked = true;
    rx = true; T(145800000, 0, 0); ck(foreground, "a signal was being heard: the reception starts again, with the speaker"); rx = false; T(437550000, 0, 0); ck(!foreground, "nothing heard: as before"); linked = false;
    gSquelchLevelOriginal = 6; gEeprom.SQUELCH_LEVEL = 2; for (int i = 0; i < 400; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 2, "a level set on the radio by hand is left alone");
    linked = false; gSquelchLevelOriginal = 10; gEeprom.SQUELCH_LEVEL = 4; T(437550000, 0, 0x10); for (int i = 0; i < 400; i++) K10_PROTO_Tick500ms(); ck(gEeprom.SQUELCH_LEVEL == 0, "tuned over USB, no phone: not touched"); linked = true;
#define TICK(t) (utc = (t), K10_PROTO_Tick500ms(), opened)
    { const uint32_t aos = 1800000000; phone_wants = true;
      K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos - 61) == 0 && TICK(aos - 60) == 1, "a pass armed on the phone: Sat opens 60 s before AOS"); ck(TICK(aos) == 1, "once: not again after EXIT"); opened = 0;
      K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos + 100) == 1, "armed later: at once"); opened = 0;
      phone_wants = false; K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos) == 0, "taken back on the phone: no"); phone_wants = true;
      K10_PROTO_SatPass(aos, aos + 600); phone_wants = false; for (int i = 0; i < 59; i++) TICK(aos - 500); phone_wants = true; TICK(aos - 400); phone_wants = false; linked = false; for (int i = 0; i < 300; i++) TICK(aos - 300); linked = true; phone_wants = true; ck(TICK(aos) == 1, "audio off for a moment, or the phone away for minutes: still armed"); opened = 0;
      K10_PROTO_SatPass(aos, aos + 600); phone_wants = false; for (int i = 0; i < 61; i++) TICK(aos - 500); phone_wants = true; ck(TICK(aos) == 0, "taken back, audio on again later for something else: no"); K10_PROTO_SatPass(aos, aos + 600);
      gScreenToDisplay = DISPLAY_MENU; ck(TICK(aos) == 0, "in a menu: not now"); gScreenToDisplay = DISPLAY_MAIN; gInputBoxIndex = 1; ck(TICK(aos) == 0, "typing: not now"); gInputBoxIndex = 0;
      const int f = gCurrentFunction; gCurrentFunction = FUNCTION_TRANSMIT; ck(TICK(aos) == 0, "transmitting: not now"); gCurrentFunction = f; ck(TICK(aos) == 1, "then it does"); opened = 0;
      K10_PROTO_SatPass(aos, aos + 600); ck(TICK(aos + 600) == 0 && TICK(aos + 1) == 0, "over: no more"); K10_PROTO_SatPass(aos, 0); ck(TICK(aos) == 0, "cleared: no"); K10_PROTO_SatPass(aos, aos + 600); ck(TICK(0) == 0, "no clock: no"); K10_PROTO_SatPass(0, 0); }
    { gSiReq[0] = 1; TICK(5); ck(due_sw == 1, "a request for the Si4732 waits: seen to"); gSiReq[0] = 0; TICK(5); ck(due_sw == 1, "none: not"); }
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
    gSetting_F_LOCK = F_LOCK_DEF; air = 0; for (uint32_t f = 10800000; f < 13700000; f += 2500) air += !TX_refused(f, false) || !TX_refused(f, true);
    ck(air == 0 && !TX_refused(15500000, false) && TX_refused(15500000, true) && !TX_refused(14550000, true) && !TX_refused(10799999, false) && !TX_refused(13700000, false), "TxLock off frees a channel from F Lock, never in the air band");
    gCurrentFunction = FUNCTION_TRANSMIT; ck(T(145800000, 0, 0) == 1, "refused while transmitting");
    gCurrentFunction = 0; ck(T(1000000, 0, 0) == 2, "refused below 18 MHz"); return bad != 0; }
"""
with tempfile.TemporaryDirectory() as d:
    open(d + "/t.c", "w").write(C); subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", d + "/t.c", "-o", d + "/t"], check=True)
    r = subprocess.run([d + "/t"]).returncode
# the squelch: no loosened thresholds on the K10
cfg = cut("App/radio.c", "RADIO_ConfigureSquelchAndOutputPower"); ref = os.path.join(ROOT, "CMakePresets.json")
# the Si4732 is worked by SW Radio: the phone's requests wait for it, and its answers go back
si = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
enum { APP_K10_SI_REQ = 12, APP_K10_SI_ANSWER = 1, APP_K10_SI_TUNED = 2, APP_K10_SI_SCAN = 8, APP_PHONE_NONE = 0, APP_PHONE_SAT, APP_PHONE_SW, FUNCTION_FOREGROUND = 0, FUNCTION_TRANSMIT, FUNCTION_POWER_SAVE, APP_SHORTCUT_SWRADIO = 12, BK4819_AF_MUTE = 0 };
static uint8_t gSiReq[APP_K10_SI_REQ], gSiAge; static bool gEnableSpeaker, dac = true, amp, installed = true, free_ = true, present = true; static int gCurrentFunction, app, opened, downs, writes, af = 1; static uint32_t stored = 0xFFFFFFFF;
""" + H[H.index("typedef struct __attribute__((packed)) {\n    uint8_t  Status;"):H.index("} K10_SiStatus_t;") + 17] + r"""
static struct { uint32_t port; uint16_t id; K10_SiStatus_t s; int n; } sent; static int scanned; static void UART_K10_SiReply(uint32_t p, uint16_t id, const void *s, uint8_t n) { sent.port = p; sent.id = id; if (n == 16) sent.s = *(const K10_SiStatus_t *)s; else scanned = n; sent.n++; }
static bool SI4732_Detect(void) { return present; } static void SI4732_PowerDown(void) { downs++; } static void K10_AfDac(bool on) { dac = on; } static void AUDIO_AudioPathOff(void) { amp = false; } static void AUDIO_AudioPathOn(void) { amp = true; } static void BK4819_SetAF(int m) { af = m; }
static void FUNCTION_Select(int f) { gCurrentFunction = f; } static uint8_t APP_PhoneWelcome(void) { return app; } static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { memcpy(p, &stored, n); } static void PY25Q16_WriteBuffer(uint32_t a, const void *p, uint32_t n, bool x) { memcpy(&stored, p, n); writes++; }
static void run(void); static bool open_app(uint8_t s) { if (!free_) return false; opened++; if (installed) run(); return true; }
""" + P[P.index("#define SI_CAL_ADDR"):] + r"""
static K10_SiStatus_t st; static uint8_t got[12]; static int stay;
static void run(void) { app = APP_PHONE_SW; uint8_t b[16] = { 0 }; if (K10_PROTO_SiService(b, 0)) { memcpy(got, b, 12); memset(&st, 0, 16); st.Active = 1; st.Mode = got[1]; memcpy(&st.FreqHz, got + 2, 4); st.Rssi = 33; st.Snr = 9; st.Present = 1; st.Reserved = got[11] & 1; memcpy(b, &st, 16); K10_PROTO_SiService(b, 1); } if (!stay) { K10_PROTO_SiEnd(); app = 0; } }
static int bad; static void ck(int ok, const char *m) { printf("%s %s\n", ok ? "ok  " : "FAIL", m); bad += !ok; }
int main(void) { K10_SiStatus_t o; uint8_t q[12] = { 1, 3, 0x40, 0x42, 0x0F, 0, 0x10, 0, 2, 0, 63, 0 }, b[16]; const uint8_t ask = 0, stop = 2, rds = 3;
  ck(K10_PROTO_SiRemote(7, 0x7D7, &ask, 1, &o) && !o.Status && !o.Active && o.Present && !opened, "phone: a question is answered at once, nothing opens"); ck(K10_PROTO_SiRemote(7, 0x7D7, &stop, 1, &o) && !o.Active, "  so is off, when it is off");
  gCurrentFunction = FUNCTION_POWER_SAVE; stay = 1; ck(!K10_PROTO_SiRemote(7, 0x7D7, q, 12, &o) && !sent.n, "a station: no answer yet"); si_due(); ck(opened == 1 && gCurrentFunction == FUNCTION_FOREGROUND && !memcmp(got, q, 12), "  SW Radio opens, out of power save, and gets it");
  ck(sent.n == 1 && sent.port == 7 && sent.id == 0x7D7 && sent.s.Active && sent.s.FreqHz == 1000000 && K10_PROTO_SiActive() && amp && gEnableSpeaker && !dac && af == 0, "  its answer goes to who asked; the speaker is the chip's");
  ck(K10_PROTO_SiRemote(7, 0x7D7, &ask, 1, &o) && o.Active && o.Rssi == 33, "a question while it runs: as it last said"); q[11] = 1; K10_PROTO_SiRemote(8, 0x7DB, q, 7, &o); memcpy(b, &st, 16); ck(K10_PROTO_SiService(b, 0) == 1 && b[6] == 0x10 && b[7] == 0 && b[8] == 0xFF && b[11] == 0xFF, "a short request: the rest stays as it is");
  st.Reserved = 1; memcpy(b, &st, 16); K10_PROTO_SiService(b, 1); ck(sent.n == 2 && sent.port == 8 && sent.id == 0x7DB && !amp && !gEnableSpeaker, "the phone alone listens: the speaker off"); memcpy(b, &st, 16); K10_PROTO_SiService(b, 1); ck(sent.n == 2, "an answer goes out once");
  ck(!K10_PROTO_SiRemote(7, 0x7D7, &stop, 1, &o), "off while it runs: the app does it"); memcpy(b, &st, 16); ck(K10_PROTO_SiService(b, 0) == 1 && b[0] == 2, "  it hears of it"); st.Active = 0; memcpy(b, &st, 16); K10_PROTO_SiService(b, 1); ck(sent.n == 3 && !sent.s.Active && dac && !amp && !downs, "  answered; the audio is the VFO's again"); K10_PROTO_SiEnd(); app = 0; ck(!downs, "  the chip is off already");
  { st.Active = 1; st.Mode = 1; memcpy(b, &st, 16); K10_PROTO_SiService(b, 0); uint8_t c[12] = { 3, 1, 0, 0, 0, 0, 5, 0, 30, 0, 0, 0 }, w[64] = { 0, 3, 30 }; const int n = sent.n;
    ck(!K10_PROTO_SiRemote(7, 0x7D7, c, 9, &o) && K10_PROTO_SiService(b, 0) == 1 && b[0] == 3 && b[8] == 30, "a scan goes to the app"); K10_PROTO_SiService(w, 8 | 64 << 8); ck(sent.n == n + 1 && scanned == 64 && K10_PROTO_SiActive(), "  its answer to the phone, the rest stays"); K10_PROTO_SiService(w, 8 | 64 << 8); ck(sent.n == n + 1, "  once");
    c[1] = 0; ck(K10_PROTO_SiRemote(7, 0x7D7, c, 9, &o) && o.Status == 2, "  of another mode: refused"); c[1] = 2; st.Mode = 2; memcpy(b, &st, 16); K10_PROTO_SiService(b, 0); ck(K10_PROTO_SiRemote(7, 0x7D7, c, 9, &o) && o.Status == 2, "  of SSB: refused"); st.Active = 0; memcpy(b, &st, 16); K10_PROTO_SiService(b, 0); c[1] = 2; ck(K10_PROTO_SiRemote(7, 0x7D7, c, 9, &o) && o.Status == 2, "  while it is off: refused"); }
  st.Active = 1; st.Reserved = 0; memcpy(b, &st, 16); K10_PROTO_SiService(b, 0); K10_PROTO_SiEnd(); ck(downs == 1 && !K10_PROTO_SiActive() && dac && !amp, "the app broke down: the chip is switched off all the same");
  installed = false; stay = 0; K10_PROTO_SiRemote(7, 0x7D7, q, 12, &o); si_due(); ck(sent.n == 5 && sent.s.Status == 4 && !sent.s.Active && !gSiReq[0], "SW Radio is not installed: refused, not tried again"); installed = true;
  free_ = false; int t = opened; K10_PROTO_SiRemote(7, 0x7D7, q, 12, &o); for (int i = 0; i < 6; i++) si_due(); free_ = true; si_due(); ck(opened == t + 1 && sent.n == 6, "a menu is open: when it is left"); free_ = false; K10_PROTO_SiRemote(7, 0x7D7, q, 12, &o); int k = 0; while (gSiReq[0] && k < 50) si_due(), k++; ck(k < 12 && opened == t + 1, "  but not long after the phone gave up"); free_ = true;
  gCurrentFunction = FUNCTION_TRANSMIT; ck(K10_PROTO_SiRemote(7, 0x7D7, q, 12, &o) && o.Status == 3, "transmitting: refused"); gCurrentFunction = 0; ck(K10_PROTO_SiRemote(7, 0x7D7, q, 5, &o) && o.Status == 2 && K10_PROTO_SiRemote(7, 0x7D7, &rds, 1, &o) && o.Status == 2, "nonsense: refused");
  uint16_t ref = 32700; const int n = sent.n; ck(!K10_PROTO_SiTune(9650000, &ref) && writes == 1 && K10_PROTO_SiRefclk() == 32700, "the stock app's calibration is kept"); si_due(); ck(got[1] == 1 && !memcmp(got + 2, "\x50\x3F\x93\0", 4) && sent.n == n, "  and its AM station goes to the app, without a second answer"); K10_PROTO_SiTune(9650000, &ref); ck(writes == 1, "  the same again: not written"); gSiReq[0] = 0;
  present = false; ck(K10_PROTO_SiRemote(7, 0x7D7, q, 12, &o) && o.Status == 1 && !o.Present && K10_PROTO_SiTune(9650000, 0) == 1, "no Si4732: said so"); return bad != 0; }
"""
with tempfile.TemporaryDirectory() as d:
    open(d + "/s.c", "w").write(si); subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", d + "/s.c", "-o", d + "/s"], check=True); r |= subprocess.run([d + "/s"]).returncode
# the copy of the calibration: made at the first start, and again when the factory data have changed
cal = r"""
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <stdbool.h>
static uint8_t st[0x1000], mi[0x1000]; static int writes;       /* 0x20000 and 0x10000 (0xD0000 on the chip) */
static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { memcpy(p, (a >= 0x20000 ? st : mi) + (a & 0xFFF), n); }
static void PY25Q16_WriteBuffer(uint32_t a, const void *p, uint32_t n, bool x) { if (a >= 0x20000) { puts("FAIL writes the factory data"); return; } memcpy(mi + (a & 0xFFF), p, n); writes++; }
#define K10_CAL_STOCK 0x020000u
""" + cut("App/settings.c", "SETTINGS_K10_SquelchValue") + cut("App/settings.c", "SETTINGS_K10_InitCalibration") + r"""
static int bad; static void ck(int ok, const char *m) { printf("%s %s\n", ok ? "ok  " : "FAIL", m); bad += !ok; }
static int same(void) { return !memcmp(mi + 0xD0, st + 0xA8, 0x130); }
#define GO (writes = 0, SETTINGS_K10_InitCalibration(), writes)
int main(void) { for (int i = 0; i < 0x1000; i++) st[i] = (uint8_t)(i * 7 + (i >> 5)); memset(mi, 0xFF, 0x1000);
  ck(GO && same(), "calibration copy: made at the first start"); ck(!GO, "  left alone at the next"); st[0x1A0] ^= 1; ck(!GO, "  stock data behind the calibration do not matter");
  int all = 1; for (int o = 0xA8; o < 0x168; o++) { st[o] ^= 0x40; all &= GO && same() && !GO; } ck(all, "  every other changed byte of the factory data: made anew, once");
  memset(mi, 0x12, 0x1000); ck(GO && same(), "  what another firmware left there: made anew"); return bad; }
"""
with tempfile.TemporaryDirectory() as d:
    open(d + "/c.c", "w").write(cal); subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", d + "/c.c", "-o", d + "/c"], check=True); r |= subprocess.run([d + "/c"]).returncode
U = open(os.path.join(ROOT, "App/app/uart.c")).read(); body = U[U.index("void UART_K10_Reload(void)"):][:400]
assert body.index("gK10ReloadDue = gCurrentFunction == FUNCTION_TRANSMIT") < body.index("return;") < body.index("PY25Q16_InvalidateCache"); print("ok   the reload itself waits for the end of a transmission")
# factory data written over by another firmware (issue 2: the squelch always open)
R = open(os.path.join(ROOT, "App/radio.c")).read(); cond = R[R.index("const bool k10_lost = ") + 22:]; cond = cond[:cond.index(";")].replace("||", " or ").replace("127u", "127")
lost = lambda k10_sq: eval(cond); fac = [bytes.fromhex(x) for x in ("5403510332fe34fe28fe2afe", "5f025c022dfe30fe28fe2afe", "5a0257022dfe30fe28fe2afe")]
typ = bytes(int(x, 0) for x in re.search(r"k10_sq_typ\[12\] = \{ (.*?) \}", R).group(1).split(","))
good = not any(map(lost, fac + [typ])) and lost(b"\xff" * 12); print("ok  " if good else "FAIL", "factory squelch records kept, an erased one replaced"); r |= not good
ok = "#if ENABLE_SQUELCH_MORE_SENSITIVE && !defined(ENABLE_K10)" in cfg; print("ok  " if ok else "FAIL", "calibrated squelch thresholds"); sys.exit(r or not ok)
