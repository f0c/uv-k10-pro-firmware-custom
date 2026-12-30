#!/usr/bin/env python3
"""The firmware's own reception state code (app.c) and APRS position parsers (k10_aprs.c), cut out of
the sources and run on this computer. A satellite pass with the squelch held open must survive a
false "squelch closed" from the chip, also when it never says "open" again, with and without dual watch."""
import os, re, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
def src(p): return open(os.path.join(ROOT, p)).read()
def cut(s, name):
    m = re.search(r"^[a-z_0-9A-Z][a-z_0-9A-Z() ]*? \**" + name + r"\([^;{]*\)\n\{.*?^\}\n", s, re.S | re.M); assert m, name
    return m.group(0)
A, P = src("App/app/app.c"), src("App/app/k10_aprs.c")
sm = "\n".join(cut(A, n) for n in ("SquelchHeldOpen", "CheckRadioInterrupts", "CheckForIncoming", "HandleIncoming", "HandleReceive"))
i = A.index("#ifdef ENABLE_K10\n    if (gCurrentFunction == FUNCTION_FOREGROUND && SquelchHeldOpen())"); hold = A[i:A.index("#endif\n", i) + 7]
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#define ENABLE_K10
enum { FUNCTION_FOREGROUND, FUNCTION_TRANSMIT, FUNCTION_MONITOR, FUNCTION_INCOMING, FUNCTION_RECEIVE, FUNCTION_POWER_SAVE };
enum { CODE_TYPE_OFF, CODE_TYPE_CONTINUOUS_TONE, CODE_TYPE_DIGITAL, CODE_TYPE_REVERSE_DIGITAL }; enum { SCAN_OFF }; enum { DUAL_WATCH_OFF };
enum { RX_MODE_NONE, RX_MODE_DETECTED, RX_MODE_LISTENING }; enum { BK4819_REG_0C, BK4819_REG_02, BK4819_GPIO6_PIN2_GREEN, CDCSS_POSITIVE_CODE = 1 };
enum { dual_watch_count_after_rx_10ms = 1000, scan_pause_delay_in_3_10ms = 5, DTMF_RX_live_timeout_500ms = 6 };
static struct { uint8_t SQUELCH_LEVEL, DUAL_WATCH, TAIL_TONE_ELIMINATION, SCAN_RESUME_MODE; } gEeprom;
static uint8_t gSquelchLevelOriginal = 10; static bool stream; static bool K10_AUDIO_IsOn(void) { return stream; }
static int gCurrentFunction, gScanStateDir, gCurrentCodeType, gRxReceptionMode, gCDCSSCodeType; static uint16_t gNextMrChannel, gScanPauseDelayIn_10ms, gDualWatchCountdown_10ms, gFoundCTCSSCountdown_10ms, gFoundCDCSSCountdown_10ms, gTailNoteEliminationCountdown_10ms;
static bool g_SquelchLost, g_CxCSS_TAIL_Found, g_CTCSS_Lost, g_CDCSS_Lost, gFoundCTCSS, gFoundCDCSS, gFlagTailNoteEliminationComplete, gEndOfRxDetectedMaybe, gNextTimeslice40ms, gUpdateDisplay, gUpdateStatus, gScheduleDualWatch, gDualWatchActive, gScheduleScanListen, gEnableSpeaker, gMonitor, gSetting_live_DTMF_decoder;
static char gDTMF_RX_live[20]; static int gDTMF_RX_live_timeout; static uint16_t irq; static int ends;
#define IS_FREQ_CHANNEL(c) false
#define SCANNER_IsScanning() false
static uint16_t BK4819_ReadRegister(int r) { if (r == BK4819_REG_0C) return irq != 0; uint16_t v = irq; irq = 0; return v; } static void BK4819_WriteRegister(int r, uint16_t v) { (void)r; (void)v; }
static void BK4819_ToggleGpioOut(int p, bool on) { (void)p; (void)on; } static int BK4819_GetCTCType(void) { return 0; } static int BK4819_GetCDCSSCodeType(void) { return 0; } static int BK4819_GetDTMF_5TONE_Code(void) { return 0; } static char DTMF_GetCharacter(int c) { (void)c; return (char)0xff; }
static void FUNCTION_Select(int f) { gCurrentFunction = f; } static void AUDIO_AudioPathOff(void) {} static void CHFRSCANNER_Stop(void) {} static void APP_StartListening(int f) { FUNCTION_Select(f); gScheduleDualWatch = false; }
static void RADIO_SetupRegisters(bool fg) { g_SquelchLost = g_CxCSS_TAIL_Found = gEndOfRxDetectedMaybe = false; irq = 0; ends++; if (fg) FUNCTION_Select(FUNCTION_FOREGROUND); }
#define FUNCTION_IsRx() (gCurrentFunction >= FUNCTION_MONITOR && gCurrentFunction <= FUNCTION_RECEIVE)
""" + sm + "\nstatic void slot(void) {\n    CheckRadioInterrupts();\n" + hold + r"""    if (gCurrentFunction == FUNCTION_FOREGROUND) CheckForIncoming(); else if (gCurrentFunction == FUNCTION_INCOMING) HandleIncoming(); else if (gCurrentFunction == FUNCTION_RECEIVE) HandleReceive(); }
enum { OPEN = 4, CLOSED = 8, TAIL = 1 << 10 };
static int bad; static void ck(int ok, const char *m) { printf("%s %s\n", ok ? "ok  " : "FAIL", m); bad += !ok; }
static int away(int n) { int a = 0; while (n--) { slot(); a += gCurrentFunction != FUNCTION_RECEIVE; } return a; }
static void begin(int sql, int orig, int dw, bool s) { gEeprom.SQUELCH_LEVEL = sql; gSquelchLevelOriginal = orig; gEeprom.DUAL_WATCH = dw; gEeprom.TAIL_TONE_ELIMINATION = 1; stream = s; gRxReceptionMode = 0; RADIO_SetupRegisters(true); ends = 0; }
""" + cut(P, "udeg") + cut(P, "parse_axis") + cut(P, "parse_plain") + cut(P, "parse_compressed") + cut(P, "parse_mice") + r"""
static bool nr(int32_t a, int32_t b, int32_t d) { a -= b; return (a < 0 ? -a : a) <= d; }
int main(void) {
    for (int dw = 0; dw < 2; dw++) {
        printf("pass, dual watch %s\n", dw ? "on" : "off");
        begin(0, 4, dw, true); ck(away(10) <= 3, "receiving at once, without waiting for the chip to say open");
        irq = CLOSED; ck(away(500) == 0 && ends == 0, "a false \"closed\": the audio goes on");
        irq = TAIL; ck(away(500) == 0, "a false tail tone: the audio goes on");
        RADIO_SetupRegisters(false); ck(away(500) <= 3, "set up anew (band change): back within 30 ms");
        gCurrentFunction = FUNCTION_TRANSMIT; g_SquelchLost = false; RADIO_SetupRegisters(true); ck(away(500) <= 3, "after a transmission: back");
    }
    puts("ordinary use"); begin(4, 10, 0, true); ck(away(100) == 100, "squelch 4, phone listening: closed stays closed"); irq = OPEN; ck(away(100) <= 2, "opens"); irq = CLOSED; away(3); ck(gCurrentFunction == FUNCTION_FOREGROUND, "and closes");
    begin(0, 10, 0, false); ck(away(100) == 100, "squelch 0 without the phone: as before, on the chip's word");
    puts("APRS positions"); int32_t a, o; ck(parse_plain("4903.50N/07201.75W", &a, &o) && nr(a, 49058333, 1) && nr(o, -72029166, 1), "plain"); ck(parse_plain("3000.  S/12000.  E", &a, &o) && a == -30000000 && o == 120000000, "spaces");
    ck(!parse_plain("4960.50N/07201.75W", &a, &o) && !parse_plain("4903.50X/07201.75W", &a, &o), "impossible ones refused");
    ck(parse_compressed("/5L!!<*e7>", &a, &o) && nr(a, 49500000, 200) && nr(o, -72750000, 200), "compressed");
    uint8_t d[6]; const char *t = "S32UVT"; for (int i = 0; i < 6; i++) d[i] = (uint8_t)(t[i] << 1); const uint8_t inf[] = "`(_fn\"Oj/"; ck(parse_mice(d, inf, 9, &a, &o) && nr(a, 33427333, 2) && nr(o, -112129000, 2), "Mic-E");
    { uint8_t w[4] = { '`', 27, '_', 'f' }; bool r = parse_mice(d, (const char *)w, 4, &a, &o); w[1] = '('; w[2] = 5; r |= parse_mice(d, (const char *)w, 4, &a, &o); w[2] = '_'; w[3] = 200; r |= parse_mice(d, (const char *)w, 4, &a, &o);
      uint8_t e[6]; memcpy(e, d, 6); w[3] = 'f'; e[0] = 'Y' << 1; r |= parse_mice(e, (const char *)w, 4, &a, &o); memcpy(e, d, 6); e[2] = '7' << 1; r |= parse_mice(e, (const char *)w, 4, &a, &o); ck(!r, "Mic-E out of range: no position"); }
    puts(bad ? "FAILED" : "all passed"); return bad != 0; }
"""
with tempfile.TemporaryDirectory() as d:
    open(d + "/t.c", "w").write(C)
    p = subprocess.run(["cc", "-std=gnu11", "-w", "-fsanitize=address,undefined", d + "/t.c", "-o", d + "/t"], capture_output=True, text=True)
    if p.returncode: sys.exit(p.stderr[:3000])
    sys.exit(subprocess.run([d + "/t"]).returncode)
