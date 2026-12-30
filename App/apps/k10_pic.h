#ifndef APPS_K10_PIC_H
#define APPS_K10_PIC_H

/* Pictures in the UV-K10 Pro's app pool. A container is an app header page
 * (app_overlay.h, flags APP_FLAG_COMMITTED | APP_FLAG_PICTURE, code_size
 * K10_PIC_BYTES, name, entry_off 1 = receive / 0 = transmit) plus 31 pages, made
 * once by the computer or the phone (tools/k10_pics.py); 128 KiB each. The
 * receiver writes its pictures into the "receive" ones, the oldest first.
 *
 * Contents: a 256-byte header, then up to 128 line pairs of 960 bytes, YCbCr
 * 4:2:0 (JPEG / BT.601 full range): Y of the even line (320), Y of the odd line
 * (320), Cb (160), Cr (160). The header is written last: without its magic there
 * is no picture. Whatever the number of lines, the picture is 4:3. */
#define K10_PIC_BYTES   0x0001F000u   /* 31 sectors */
#define K10_PIC_MAGIC   0x5049434Bu   /* "KCIP" */
#define K10_PIC_DATA    256u
#define K10_PIC_W       320u
#define K10_PIC_PAIR    960u
#define K10_PIC_PAIRS   128u          /* at most */

typedef struct {
    uint32_t magic;
    uint16_t lines;         /* whole picture: 2 per pair */
    uint16_t got;           /* lines received (= lines: complete) */
    uint32_t seq;           /* receive order: the lowest is overwritten first */
    uint32_t utc;           /* Unix seconds, 0 without a clock */
    uint32_t freq;          /* 10 Hz units, 0 = not received by the radio */
    char     mode[12];      /* "PD120" */
    char     title[32];     /* from the computer or the phone, NUL-padded */
} k10_pic_hdr_t;            /* the rest up to K10_PIC_DATA: 0xFF */

#endif
