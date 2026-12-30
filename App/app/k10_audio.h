#ifndef APP_K10_AUDIO_H
#define APP_K10_AUDIO_H
/* Receive audio: PB1 sampled at 13.2 kHz while squelch is open, for the APRS
 * decoder on the standby screen (k10_aprs.c) and for the phone, which chooses with
 * 0x07E0 how it is coded:
 *   op 1  8 kHz, 4 bit IMA ADPCM, 320 samples a frame (what the apps up to Plus 1.2 ask for)
 *   op 3  6.6 kHz, 5 bit linear in blocks, 248 samples (Plus from 1.3)
 *
 * op 1 and 3: one AB CD frame of 177 B in 40 / 37.6 ms. The stock module needs the hook for
 * a 15 ms connection interval (K10_BLE_Inject) and sends one notification per 31.5 ms then.
 * Payload (after the AB CD length): id 0x07E6 / 0x07E9 u16, size 165 u16,
 *   seq u8      +1 per frame of audio produced, also for frames dropped here
 *   flags u8    bit 0 = first frame after a gap (squelch opened); bits 1..7 = the
 *               signal, once a second, so the phone need not ask (a command while
 *               audio runs can wedge the stock module): VFO -dBm (127 = that or less),
 *               Si4732 RSSI dBuV in even frames and SNR dB in odd ones, 0 = unknown
 *   op 1: predictor i16 and step index u8 before the first sample, 160 B, low nibble first
 *   op 3: scale u8 x 8, one for each block of 31 samples: (peak >> 8) + 1; 155 B: 248
 *         codes of 5 bits, the first in the lowest bits: (code - 16) * 16 * scale + 8 * scale */
#include <stdbool.h>
#include <stdint.h>

enum { K10_AUDIO_OFF = 0, K10_AUDIO_IMA = 1, K10_AUDIO_LIN5 = 3 };
#define K10_AUDIO_BLOCK    31u
#define K10_AUDIO_SAMPLES  (8u * K10_AUDIO_BLOCK)                           /* 248 */
#define K10_AUDIO_PAYLOAD  (4u + 2u + 8u + K10_AUDIO_SAMPLES * 5u / 8u)     /* 169 */

uint8_t  K10_AUDIO_Set(uint8_t what);       /* 0 = done, 2 = no phone linked */
bool     K10_AUDIO_IsOn(void);              /* the phone asked for it */
bool     K10_AUDIO_Capturing(void);         /* PB1 is being sampled now */
void     K10_AUDIO_Pause(void);             /* before an overlay app takes the ADC */
void     K10_AUDIO_App(bool on);            /* the running app leaves the ADC and the buffers alone */
void     K10_AUDIO_Decode(bool on);          /* the running app wants the APRS demodulator, squelch or not; off: at once */
void     K10_AUDIO_Hold(bool on);           /* none until the phone has asked the Si4732 */
uint8_t *K10_AUDIO_Scratch(void);          /* 256 B while audio is off, else NULL */
void     K10_AUDIO_Service10ms(void);       /* squelch follow, sending */
uint16_t K10_AUDIO_ReadBattery(void);       /* battery ADC while sampling */
void     K10_AUDIO_Status(uint8_t out[8]);  /* on, capturing, seq, dropped u16, sent u16 */
#endif
