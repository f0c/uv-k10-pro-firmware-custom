/* app/k10_audio.c + app/k10_aprs_rx.c + app/k10_aprs.c on the computer:
 *  - tones at 13.2 kHz through the real capture blocks, resampler, 5 bit coder and
 *    frame queue; the frames decoded as the app will (UVK10 BLE Plus);
 *  - an APRS packet as AFSK through the same blocks into the real demodulator,
 *    the log, the phone forward and the main-screen rows;
 *  - the position parsers on the APRS spec's examples; the log ring wrapping. */
#include "host.h"
#include "app/k10_aprs_rx.h"
#include "app/k10_audio.h"
#include "app/k10_aprs.h"
#include "k10_aprs_rx.c"
#include "k10_audio.c"
#include "k10_aprs.c"

/* ---- stubs ---- */
int gCurrentFunction = FUNCTION_INCOMING, gScreenToDisplay = DISPLAY_MAIN;
bool gUpdateDisplay, gUpdateStatus; uint8_t gSetting_k10_aprs_pos;
adc_t ADC1R;
uint32_t LL_DMA_GetDataLength(int d, int ch) { static uint32_t n; return ++n; }
int LL_ADC_REG_GetTriggerSource(void *a) { return LL_ADC_REG_TRIG_SOFTWARE; }
int LL_ADC_REG_GetDMATransfer(void *a) { return LL_ADC_REG_DMA_TRANSFER_NONE; }
void BOARD_ADC_Init(void) {}
bool K10_BLE_Linked(void) { return true; }
KEY_Code_t KEYBOARD_Poll(void) { return KEY_INVALID; }
int16_t gK10VfoRssi[2]; struct eeprom gEeprom;
bool FUNCTION_IsRx(void) { return true; } bool K10_PROTO_SiActive(void) { return false; } bool K10_PROTO_SiRsq(uint8_t *r, uint8_t *s) { return false; }
void K10_PROTO_Wake(void) {} bool K10_PROTO_CalTxActive(void) { return false; } void K10_BLE_ClearScratch(void) {} static bool in_app, pa_on; bool APP_OverlayRunning(void) { return in_app; }
bool BK4819_IsGpioOutSet(int g) { return pa_on; } int16_t BK4819_GetRSSI_dBm(void) { return -101; }
VFO_Info_t *gRxVfo, *gTxVfo; uint8_t gBatteryDisplayLevel, gInputBoxIndex; bool gPttIsPressed, gWasFKeyPressed; int8_t gScanStateDir;
static uint32_t ticks; uint32_t SCHEDULER_GetTick10ms(void) { return ticks; } uint16_t BK4819_ReadRegister(int r) { return 0; } uint8_t SETTINGS_FetchAprsOptions(void) { return 0; }
bool APP_AprsStation(char *c, uint8_t *r) { return false; } uint8_t APP_RunNamedService(const char *n) { return 1; } int TX_freq_check(uint32_t f) { return 0; }
bool GPIO_IsPttPressed(void) { return false; } bool SerialConfigInProgress(void) { return false; } void BACKLIGHT_TurnOn(void) {}
bool K10_Clock_EditActive(void) { return false; } void K10_Clock_ShortText(char *s, uint32_t utc) { strcpy(s, "12-06 13:46"); } uint32_t K10_Clock_Local(void) { return 1765028800u; }
static uint8_t flash[0x200000];
void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { memcpy(p, flash + a, n); }
void PY25Q16_WriteBuffer(uint32_t a, const void *p, uint32_t n, bool app)
{   /* NOR: only 1 -> 0 without an erase; count the erases the driver would do */
    const uint8_t *s = p;
    for (uint32_t i = 0; i < n; i++) { if ((flash[a + i] & s[i]) != s[i]) { fprintf(stderr, "write needs an erase at %x\n", a + i); exit(9); } flash[a + i] = s[i]; }
}
static int erases;
void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n) { PY25Q16_WriteBuffer(a, p, n, true); }
void PY25Q16_SectorErase(uint32_t a) { memset(flash + (a & ~0xFFFu), 0xFF, 4096); erases++; }
void PY25Q16_SectorErasePhysical(uint32_t a) { PY25Q16_SectorErase(a); }
void ST7565_BlitFullScreen(void) {} void SYSTEM_DelayMs(uint32_t ms) {} 
/* the screen as text lines, to check what the popups show */
static char scr[8][64];
void UI_PrintStringSmallNormal(const char *s, uint8_t a, uint8_t b, uint8_t l) { if (l < 8 && a) strncat(scr[l], s, 63 - strlen(scr[l])); else if (l < 8) snprintf(scr[l], 64, "%s", s); }
void UI_PrintStringSmallBold(const char *s, uint8_t a, uint8_t b, uint8_t l) { if (l < 8 && a == 0) snprintf(scr[l], 64, "%s", s); else if (l < 8) strncat(scr[l], s, 63 - strlen(scr[l])); }
void UI_PrintString(const char *s, uint8_t a, uint8_t b, uint8_t l, uint8_t w) { if (l < 8) snprintf(scr[l], 64, "%s", s); }
void GUI_DisplaySmallest(const char *s, uint8_t x, uint8_t y, bool sb, bool fill) {}
void UI_DisplayClear(void) { memset(scr, 0, sizeof scr); }
uint8_t gFrameBuffer[7][128];
uint32_t K10_Clock_ToLocal(uint32_t utc) { return utc + 8 * 3600; }
void K10_Clock_Split(uint32_t t, k10_tm_t *tm) { tm->year = 2025; tm->month = 12; tm->day = 6; tm->hour = (uint8_t)(t / 3600 % 24); tm->min = (uint8_t)(t / 60 % 60); tm->sec = (uint8_t)(t % 60); }
static void show(const char *title) { printf("     -- %s --\n", title); for (int i = 0; i < 7; i++) if (scr[i][0]) printf("     | %s\n", scr[i]); memset(scr, 0, sizeof scr); }
uint32_t K10_Clock_Utc(void) { return 1765000000u; } bool K10_Clock_Valid(void) { return true; }
bool K10_GPS_BestPos(int32_t *la, int32_t *lo) { *la = 31100000; *lo = 121500000; return true; }
bool K10_GPS_Pos(int32_t *la, int32_t *lo) { *la = 31100000; *lo = 121500000; return true; }   /* 31.1 N 121.5 E */
bool K10_GPS_PhonePos(int32_t *la, int32_t *lo) { return false; }
static uint8_t fwd[300]; static int fwdn, nfwd;
void UART_K10_ForwardAprs(const uint8_t *f, uint16_t n) { memcpy(fwd, f, n); fwdn = n; nfwd++; }

static int fails;
static void ck(bool ok, const char *m) { printf("  %s %s\n", ok ? "ok  " : "FAIL", m); fails += !ok; }

/* ---- the frames as the app decodes them ---- */
#define RATE (13201.3 / 2)
static int16_t outbuf[400000]; static int nout, nframes, seqerr, hdrerr; static int last_seq = -1, last_flags;
static FILE *dump_f, *dump_r;
bool K10_BLE_SendAudio(const uint8_t *f, uint16_t n)
{
    if (n != 169 || f[0] != 0xE9 || f[1] != 0x07 || f[2] != 165 || f[3]) { hdrerr++; return true; }
    if (last_seq >= 0 && f[4] != (uint8_t)(last_seq + 1)) seqerr++;
    last_seq = f[4]; last_flags = f[5];
    int start = nout; uint32_t acc = 0; int bits = 0, at = 14;
    for (int i = 0; i < 248; i++) {
        while (bits < 5) { acc |= (uint32_t)f[at++] << bits; bits += 8; }
        const int c = acc & 31, st = f[6 + i / 31] * 16; acc >>= 5; bits -= 5;
        if (!st) hdrerr++;
        outbuf[nout++] = (int16_t)((c - 16) * st + st / 2);
    }
    if (dump_f) { fwrite(f + 4, 1, 165, dump_f); fwrite(outbuf + start, 2, 248, dump_r); }
    nframes++; return true;
}

/* feed 13.2 kHz samples through the DMA halves, the service each 10 ms */
static long fed;
static void feed(double (*sig)(long), long count)
{
    for (long n = 0; n < count; ) {
        for (int half = 0; half < 2 && n < count; half++) {
            for (int i = 0; i < 64; i++, n++, fed++) {
                double v = sig(fed);
                au_buf[half * 64 + i] = (uint16_t)(v < 0 ? 0 : v > 4095 ? 4095 : lround(v));
            }
            block((uint8_t)(half * 64));
            while (sHead != sTail) { K10_BLE_SendAudio(sFrame[sTail % AU_SLOTS], K10_AUDIO_PAYLOAD); sTail++; }
            K10_APRS_Service10ms();
        }
    }
}

static double gF, gA;
static double sine(long n) { return 2048 + gA * sin(2 * M_PI * gF * n / 13201.3); }
static double fit(double f, double *snr)
{
    int a = nout / 2; double sc = 0, ss = 0, e = 0, w = 0;
    for (int i = a; i < nout; i++) { double t = 2 * M_PI * f * i / RATE; sc += outbuf[i] * cos(t); ss += outbuf[i] * sin(t); }
    int m = nout - a; sc *= 2.0 / m; ss *= 2.0 / m;
    for (int i = a; i < nout; i++) { double t = 2 * M_PI * f * i / RATE; double r = outbuf[i] - sc * cos(t) - ss * sin(t); e += r * r; w += pow(sc * cos(t) + ss * sin(t), 2); }
    if (snr) *snr = 10 * log10(w / (e + 1e-9));
    return hypot(sc, ss);
}
static double play_tone(double f, double amp, double secs, double *snr)
{
    nout = 0; nframes = 0; last_seq = -1;
    K10_AUDIO_Set(true); capture_start();
    gF = f; gA = amp; feed(sine, (long)(secs * 13201.3));
    capture_stop(); K10_AUDIO_Set(false);
    return fit(f, snr);
}

/* ---- AFSK: one AX.25 UI frame, 1200 bd, mark 1200 / space 2200 Hz, NRZI ---- */
static uint8_t txf[200]; static int txn;
static void addr(uint8_t *o, const char *call, int ssid, bool last)
{
    for (int i = 0; i < 6; i++) o[i] = (uint8_t)((i < (int)strlen(call) ? call[i] : ' ') << 1);
    o[6] = (uint8_t)(0x60 | ssid << 1 | (last ? 1 : 0));
}
static uint8_t bits[4000]; static int nbits;
static void put_byte(uint8_t v, bool stuff, int *ones)
{
    for (int b = 0; b < 8; b++) {
        int bit = (v >> b) & 1;
        bits[nbits++] = (uint8_t)bit;
        if (stuff) { if (bit) { if (++*ones == 5) { bits[nbits++] = 0; *ones = 0; } } else *ones = 0; }
    }
}
static double afsk_phase; static int afsk_tone = 1200; static long afsk_n0;
static double afsk(long n)
{
    long k = n - afsk_n0;
    double noise = ((rand() % 2001) - 1000) / 1000.0 * 60;       /* +-60 counts */
    if (k < 0 || k >= (long)nbits * 11) return 2048 + noise;
    static int lastbit = -1;
    int bi = (int)(k / 11);
    if (k % 11 == 0 && bi != lastbit) {                              /* NRZI: 0 changes the tone */
        lastbit = bi;
        if (!bits[bi]) afsk_tone = afsk_tone == 1200 ? 2200 : 1200;
    }
    afsk_phase += 2 * M_PI * afsk_tone / 13201.3;
    return 2048 + 700 * sin(afsk_phase) + noise;
}

int main(void)
{
    printf("audio (13.2 kHz capture -> 6600.7 Hz, 5 bit frames)\n");
    double snr, ref = play_tone(1000, 1000, 2, &snr);
    char m[160];
    snprintf(m, sizeof m, "1000 Hz: %d frames in 2 s (expect 53), seq errors %d, header errors %d, SNR %.1f dB", nframes, seqerr, hdrerr, snr);
    ck(nframes >= 52 && nframes <= 54 && !seqerr && !hdrerr && snr > 22, m);
    double fs[] = { 300, 1200, 1500, 1900, 2300, 2800, 3000 };
    for (int i = 0; i < 7; i++) { double s, a = play_tone(fs[i], 1000, 1, &s); if (fs[i] >= 1200 && fs[i] <= 2300 && fabs(20 * log10(a / ref)) > 0.6) fails++, printf("FAIL level\n"); printf("     %4.0f Hz: %+6.2f dB  SNR %5.1f dB\n", fs[i], 20 * log10(a / ref), s); }
    {   /* frames for the app's Swift test */
        FILE *ff = fopen("/tmp/k10_linear_frames.bin", "wb"), *fr = fopen("/tmp/k10_linear_ref.raw", "wb");
        dump_f = ff; dump_r = fr; double s2; play_tone(1234, 1500, 0.5, &s2); dump_f = dump_r = NULL; fclose(ff); fclose(fr);
        printf("     wrote %d frames to /tmp/k10_linear_frames.bin (+ reference samples)\n", nframes);
    }

    {   /* loud and quiet, full scale, and what is quieter than one step */
        double s; play_tone(1900, 2040, 1, &s); snprintf(m, sizeof m, "full scale: SNR %.1f dB", s); ck(s > 22, m);
        play_tone(1900, 60, 1, &s); snprintf(m, sizeof m, "30 dB quieter: SNR %.1f dB", s); ck(s > 20, m);
        play_tone(1900, 0, 1, &s); int top = 0; for (int i = nout / 2; i < nout; i++) top = abs(outbuf[i]) > top ? abs(outbuf[i]) : top; ck(top <= 8, "silence stays silent");
    }
    {   /* the signal in the flags byte, 7 bits */
        const int16_t in[] = { -60, -127, -128, -130, -165 }; const int want[] = { 60, 127, 127, 127, 127 }; bool ok = true;
        for (int i = 0; i < 5; i++) { gK10VfoRssi[0] = in[i]; K10_AUDIO_Set(true); capture_start(); for (int t = 0; t < 100; t++) { au_irqs++; K10_AUDIO_Service10ms(); } gF = 1000; gA = 500; feed(sine, 2000); ok &= last_flags >> 1 == want[i]; K10_AUDIO_Set(false); capture_stop(); }
        ck(ok, "weaker than -127 dBm: sent as -127, not as a strong signal"); gK10VfoRssi[0] = 0; nout = nframes = 0;
    }
    printf("an app runs (Sat): audio to the phone goes on\n");
    {
        in_app = true; gRxVfo = NULL;
        K10_AUDIO_Pause(); K10_AUDIO_Set(true); K10_AUDIO_Service10ms();
        ck(!K10_AUDIO_Capturing(), "another app: no audio, its ADC and stack are left alone");
        K10_AUDIO_App(true); K10_AUDIO_Service10ms();
        ck(K10_AUDIO_Capturing(), "after k10_tune the capture starts");
        nout = nframes = 0; last_seq = -1; seqerr = hdrerr = 0; gF = 1900; gA = 1000;
        /* its loop as on the radio: get_key about every `p` ms, once a second a pause for the drawing; the link takes a
         * frame when the last is 3 ticks old (K10_BLE_SendAudio) */
        for (int p = 6; p <= 13; p++) {
            const uint16_t before = sDropped; double t_ms = 0, next = 0, last = -100; int sent = 0; long blk = 0;
            for (; t_ms < 20000; t_ms += 64000 / 13201.3) {
                for (int i = 0; i < 64; i++, fed++) au_buf[(blk & 1) * 64 + i] = (uint16_t)lround(sine(fed));
                block((uint8_t)((blk++ & 1) * 64));
                if (t_ms >= next) {
                    next = t_ms + p + ((int)(t_ms / 1000) != (int)((t_ms - p) / 1000) ? 50 : 0);
                    if ((int)(t_ms / 10) - (int)(last / 10) >= 3 && sHead != sTail) { K10_BLE_SendAudio(sFrame[sTail % AU_SLOTS], K10_AUDIO_PAYLOAD); sTail = AU_NEXT(sTail); last = t_ms; sent++; }
                }
            }
            if (p == 6 || p == 13) { char q[120]; snprintf(q, sizeof q, "  a key poll every %d ms, 50 ms of drawing each second: %d frames in 20 s, %d dropped", p, sent, (uint16_t)(sDropped - before)); ck(sDropped == before && sent > 525, q); }
            nout = 0;
        }
        ck(!seqerr && !hdrerr, "  the frames follow each other and decode");
        pa_on = true; K10_AUDIO_Service10ms(); ck(!K10_AUDIO_Capturing(), "PTT: stopped while it transmits");
        pa_on = false; K10_AUDIO_Service10ms(); ck(K10_AUDIO_Capturing(), "  and on again afterwards");
        ticks = 100; K10_AUDIO_Hold(true); K10_AUDIO_Service10ms(); ck(!K10_AUDIO_Capturing(), "tuned on the radio: the audio waits for the phone to ask");
        K10_AUDIO_Hold(false); K10_AUDIO_Service10ms(); ck(K10_AUDIO_Capturing(), "  it asked: on");
        K10_AUDIO_Hold(true); K10_AUDIO_Service10ms(); ticks += 599; K10_AUDIO_Service10ms(); const bool w = K10_AUDIO_Capturing(); ticks++; K10_AUDIO_Service10ms(); ck(!w && K10_AUDIO_Capturing(), "  it did not: on after 6 s");
        K10_AUDIO_Set(false); K10_AUDIO_Service10ms(); ck(!K10_AUDIO_Capturing(), "the phone stops it");
        K10_AUDIO_Set(true); K10_AUDIO_Pause(); K10_AUDIO_Service10ms(); ck(!K10_AUDIO_Capturing(), "the next app starts without it"); K10_AUDIO_Set(false); in_app = false;
    }

    printf("APRS: an AFSK packet through the capture into the demodulator\n");
    memset(flash, 0xFF, sizeof flash);
    K10_APRS_Init();
    ck(K10_APRS_LogCount() == 0, "empty log after init");
    for (uint32_t i = 0; i < 240 * 256; i++) flash[0xE1000 + i] = (uint8_t)(i * 37 >> 3);
    { const uint32_t q = 0x7FFFFFF8u / 240u * 240u + 5u; memcpy(flash + 0xE1000 + 5 * 256, &q, 4); }
    K10_APRS_Init(); ck(K10_APRS_LogCount() == 0, "what another firmware left there is no record, whatever its number"); memset(flash + 0xE1000, 0xFF, 240 * 256); K10_APRS_Init();
    txn = 0;
    addr(txf, "APK10P", 0, false); addr(txf + 7, "Q0TEST", 9, false); addr(txf + 14, "WIDE1", 1, true);
    txn = 21; txf[txn++] = 0x03; txf[txn++] = 0xF0;
    const char *info = "!3106.52N/12128.31E>fork1 resident RX test";
    memcpy(txf + txn, info, strlen(info)); txn += (int)strlen(info);
    uint16_t c = 0xFFFF;
    for (int i = 0; i < txn; i++) { c ^= txf[i]; for (int b = 0; b < 8; b++) c = (c & 1) ? (uint16_t)((c >> 1) ^ 0x8408) : (uint16_t)(c >> 1); }
    c ^= 0xFFFF;
    int ones = 0; nbits = 0;
    for (int i = 0; i < 40; i++) put_byte(0x7E, false, &ones);
    ones = 0;
    for (int i = 0; i < txn; i++) put_byte(txf[i], true, &ones);
    put_byte((uint8_t)c, true, &ones); put_byte((uint8_t)(c >> 8), true, &ones);
    for (int i = 0; i < 3; i++) put_byte(0x7E, false, &ones);
    K10_AUDIO_Set(false); capture_start();               /* standby screen: decoder only */
    afsk_n0 = fed + 2000; nfwd = 0;
    feed(afsk, 2000 + (long)nbits * 11 + 4000);
    capture_stop();
    ck(nfwd == 1 && fwdn == txn && memcmp(fwd, txf, (size_t)txn) == 0, "decoded once, bytes identical, forwarded to the phone (0x02E1)");
    ck(K10_APRS_LogCount() == 1, "in the log");
    char call[12], dist[16];
    const bool row = K10_APRS_LastRow(0, call, dist);
    snprintf(m, sizeof m, "main-screen row: \"%s\" \"%s\" (own position 31.1N 121.5E)", row ? call : "-", row ? dist : "-");
    ck(row && strcmp(call, "Q0TEST-9") == 0 && strcmp(dist, "W2.8km") == 0, m);   /* 2.67 km W, 0.97 km N */
    ck(K10_APRS_PopupOn(), "the popup is up");
    { uint8_t t[64]; memcpy(t, txf, 23); t[7] = 'B' << 1; memcpy(t + 23, "!3110.00N/12130.00E>own", 23); K10_APRS_Log('T', t, 46); }
    ck(K10_APRS_PopupDraw(), "it is drawn"); show("popup");   /* 2.0 also keeps it on the received frame after a transmission */
    for (int i = 0; i < 600; i++) K10_APRS_Service10ms();
    ck(!K10_APRS_PopupOn(), "gone after 6 s");

    printf("position parsers (APRS spec examples)\n");
    {
        int32_t la, lo; uint8_t f[80];
        addr(f, "S32U6T", 0, false); addr(f + 7, "N0CALL", 0, true); f[14] = 3; f[15] = 0xF0;
        memcpy(f + 16, "`(_fn\"Oj/", 9);
        bool ok = decode_pos(f, 25, &la, &lo);   /* 5th char '6': no +100 offset */
        snprintf(m, sizeof m, "Mic-E S32U6T `(_f -> %.4f %.4f (expect 33.4273 -12.1290)", la / 1e6, lo / 1e6);
        ck(ok && abs(la - 33427333) < 200 && abs(lo + 12129000) < 200, m);
        addr(f, "S32UPT", 0, false);             /* 'P' = digit 0 with the +100 flag */
        ok = decode_pos(f, 25, &la, &lo);
        snprintf(m, sizeof m, "Mic-E S32UPT `(_f -> %.4f %.4f (expect 33.4173 -112.1290)", la / 1e6, lo / 1e6);
        ck(ok && abs(la - 33417333) < 200 && abs(lo + 112129000) < 200, m);
        addr(f, "APRS", 0, false); memcpy(f + 16, "!/5L!!<*e7>7P[", 14);
        const bool ok2 = decode_pos(f, 30, &la, &lo);
        snprintf(m, sizeof m, "compressed /5L!!<*e7 -> %.4f %.4f (expect 49.5 -72.75)", la / 1e6, lo / 1e6);
        ck(ok2 && abs(la - 49500000) < 300 && abs(lo + 72750000) < 300, m);
    }

    printf("log ring (240 x 256 B at 0x0E1000, stock record layout)\n");
    {
        uint8_t f[40]; memcpy(f, txf, 23); f[23] = '>';
        erases = 0;
        for (int i = 0; i < 600; i++) { f[24] = (uint8_t)('A' + i % 26); f[25] = (uint8_t)('0' + i % 10); K10_APRS_Log(i & 1 ? 'T' : 'R', f, 26); }
        uint16_t n; bool newest = log_get(0, &gRec, &n);
        snprintf(m, sizeof m, "after 601 records: %u kept, newest readable (%c%c, dir %c), %d sector erases",
                 K10_APRS_LogCount(), newest ? gRec.frame[24] : '?', newest ? gRec.frame[25] : '?', newest ? gRec.dir : '?', erases);
        ck(newest && gRec.frame[24] == 'A' + 599 % 26 && gRec.frame[25] == '0' + 599 % 10 && gRec.dir == 'T' &&
           K10_APRS_LogCount() >= 224 && K10_APRS_LogCount() <= 240, m);
        bool all = true;
        for (uint16_t i = 0; i < K10_APRS_LogCount(); i++) if (!log_get(i, &gRec, &n) || gRec.frame[24] != 'A' + (599 - i) % 26) all = false;
        ck(all, "every kept record readable, newest first");
        const uint16_t cnt = K10_APRS_LogCount(); const uint32_t seq = gLogSeq;
        K10_APRS_Init();                                  /* power cycle: rescan */
        ck(K10_APRS_LogCount() == cnt && gLogSeq == seq, "after a power cycle the scan finds the same newest record and count");
        bool inside = true;
        for (uint32_t a = 0; a < 0x200000; a++) if ((a < 0x0E1000 || a >= 0x0F0000) && flash[a] != 0xFF) { inside = false; break; }
        ck(inside, "nothing written outside 0x0E1000-0x0EFFFF");
        uint16_t n2; log_get(0, &gRec, &n2);
        ck(gRec.dir == 'T' && gRec.pad[0] == 0xFF && strcmp(gRec.call, "Q0TEST-9") == 0, "stock layout: call text, then 'T' (sent) / 00 (received), FF FF FF");
    }
    printf(fails ? "%d FAILED\n" : "all passed\n", fails);
    return fails ? 1 : 0;
}
