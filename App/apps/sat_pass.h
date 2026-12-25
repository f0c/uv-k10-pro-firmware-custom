#ifndef APPS_SAT_PASS_H
#define APPS_SAT_PASS_H

/* The satellite pass for Sat, as the phone apps send it (0x07D4, K10 BLE Plus 1.2 and the
 * Android app: when a pass is armed, or Doppler tracking is switched on). The firmware keeps
 * the last one in external flash, 4 KiB at SAT_PASS_BASE (free area of the 4 MiB part):
 *   0  u32 magic "SPG1"
 *   4  the command's data, 28 + 4 n bytes, little-endian:
 *      u8 flags (1 narrow, 2 APRS, 4 receive only, 8 USB), u8 n (points, up to 24), u16 0,
 *      u32 AOS, u32 LOS (Unix UTC), u32 downlink, u32 uplink (10 Hz, without Doppler; 0 none),
 *      char name[8], NUL-padded,
 *      n points from AOS to LOS: i8 east, i8 north (zenith 0, horizon 120), u16 range in km.
 * The Doppler follows from the ranges. A phone that is there tunes the radio itself (0x07D0),
 * with the exact Doppler, the transponder chosen on it and the CTCSS. */
#define SAT_PASS_BASE    0x00320000u
#define SAT_PASS_MAGIC   0x31475053u   /* "SPG1" */
#define SAT_PASS_POINTS  24u
#define SAT_PASS_HEAD    28u           /* data before the points */
#define SAT_PASS_BYTES   128u          /* 4 + SAT_PASS_HEAD + 4 * SAT_PASS_POINTS */
#define SAT_PASS_RXONLY  0x04u
#define SAT_PASS_CLEAR   0x80u

#endif
