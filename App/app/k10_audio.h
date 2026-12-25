#ifndef APP_K10_AUDIO_H
#define APP_K10_AUDIO_H
/* Receive audio: PB1 sampled at 13.2 kHz while squelch is open, for the APRS
 * decoder on the standby screen (k10_aprs.c) and for the phone through the
 * stock BLE module (UVK10 BLE Plus): resampled to 8 kHz, 4 bit IMA ADPCM,
 * one AB CD frame of 177 B (id 0x07E6) per 320 samples = 40 ms.
 * Needs the module hooked for a 15 ms connection interval (K10_BLE_Inject):
 * the stock module sends about one notification per 31.5 ms then.
 *
 * Frame payload (after the AB CD length): id 0x07E6 u16, size 165 u16,
 *   seq u8      +1 per 40 ms of audio produced, also for frames dropped here
 *   flags u8    bit 0 = first frame after a gap (squelch opened); bits 1..7 = the
 *               signal, once a second, so the phone need not ask (a command while
 *               audio runs can wedge the stock module): VFO -dBm, Si4732 RSSI dBuV
 *               in even frames and SNR dB in odd ones, 0 = unknown
 *   pred i16    IMA ADPCM predictor before the first sample
 *   index u8    IMA ADPCM step index 0..88
 *   160 B       320 samples, low nibble first */
#include <stdbool.h>
#include <stdint.h>

#define K10_AUDIO_ID       0x07E6u
#define K10_AUDIO_SAMPLES  320u
#define K10_AUDIO_PAYLOAD  (4u + 5u + K10_AUDIO_SAMPLES / 2u)   /* 169 */

uint8_t  K10_AUDIO_Set(bool on);            /* 0 = done, 2 = no phone linked */
bool     K10_AUDIO_IsOn(void);              /* the phone asked for it */
bool     K10_AUDIO_Capturing(void);         /* PB1 is being sampled now */
void     K10_AUDIO_Pause(void);             /* before an overlay app takes the ADC */
void     K10_AUDIO_App(bool on);            /* the running app leaves the ADC and the buffers alone */
void     K10_AUDIO_Hold(bool on);           /* none until the phone has asked the Si4732 */
uint8_t *K10_AUDIO_Scratch(void);          /* 256 B while audio is off, else NULL */
void     K10_AUDIO_Service10ms(void);       /* squelch follow, sending */
uint16_t K10_AUDIO_ReadBattery(void);       /* battery ADC while sampling */
void     K10_AUDIO_Status(uint8_t out[8]);  /* on, capturing, seq, dropped u16, sent u16 */
#endif
