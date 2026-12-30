#ifndef APP_K10_APRS_H
#define APP_K10_APRS_H
/* UV-K10 Pro resident APRS: what the overlay apps cannot do from the standby
 * screen. Transmitting stays in the APRS TX overlay app (it asks the position
 * through the app API, see K10_APRS_AppService).
 *  - receiving: frames decoded while squelch is open on the main screen
 *    (k10_aprs_rx.c, fed by k10_audio.c) go to the log, to the phone (stock
 *    0x02E1) and to the main-screen lines (last two stations with a position);
 *  - the log: received and sent frames, 240 x 256 B at 0x0E1000-0x0EFFFF in
 *    the stock record layout, shown by the APRS Log overlay app (the APRS RX
 *    screen), from the side-key action APRS log (APP_K10_APRS_LOG_*);
 *  - the popup of each frame received on the main screen, drawn here;
 *  - the position APRS TX sends: menu APRSPs = GNSS / FIX / BT. */
#include <stdbool.h>
#include <stdint.h>

enum { K10_APRS_POS_GNSS = 0, K10_APRS_POS_FIX = 1, K10_APRS_POS_BT = 2 };

int32_t  K10_APRS_CosQ15(int32_t lat_ude);
void     K10_APRS_Init(void);                 /* finds the newest log record */
void     K10_APRS_Service10ms(void);          /* takes decoded frames */
void     K10_APRS_AckPoll(void);              /* every 10 ms: the ACK that waits (menu AprsAk), the beacon (AprsBn) */
void     K10_APRS_Log(char dir, const uint8_t *f, uint16_t n);   /* 'R' / 'T', without FCS */
uint16_t K10_APRS_LogCount(void);
bool     K10_APRS_LastRow(uint8_t k, char *call, char *dist);    /* k 0 = newest */
/* the popup of a frame received on the main screen: 6 s, the next frame takes
 * its place at once; reception and the phone's audio go on under it */
bool     K10_APRS_PopupDraw(void);            /* false: no popup, draw the main screen */
bool     K10_APRS_PopupOn(void);
bool     K10_APRS_Unseen(void);             /* received since a key last closed the popup or the log was read */
uint8_t *K10_APRS_Scratch(void);            /* the 256 B record buffer: between two calls it holds nothing */
void     K10_APRS_PopupClose(void);
void     K10_APRS_PopupTurn(int8_t d);       /* its next (1) or previous (-1) page; stays 15 s more */

/* side-key action "APRS": the app APRS sends one beacon, without opening; false = none sent */
bool     K10_APRS_Beacon(void);
/* 0x02DD, a frame of the phone (AX.25 without FCS) for the app APRS to send as soon as the channel
 * is clear, within 30 s: K10_PHONE_*. n = 0 only asks. *state: 0 none, 1 waits, 2 sent, 3 given up */
enum { K10_PHONE_OK = 0, K10_PHONE_BUSY = 2, K10_PHONE_OFF = 3 /* menu AprsPh */, K10_PHONE_NO_APP = 4,
       K10_PHONE_CALL = 5 /* not from MyCall */, K10_PHONE_NO_TX = 6, K10_PHONE_IN_APP = 7, K10_PHONE_FRAME = 8 };
uint8_t  K10_APRS_Phone(const uint8_t *f, uint16_t n, uint8_t *state);
/* overlay API aprs_ctl (APP_APRS_*): the app APRS on this port's receiver and log */
int32_t  K10_APRS_Ctl(uint8_t op, uint32_t arg, void *out);
/* overlay API k10_aprs (APP_K10_APRS_*) */
int      K10_APRS_AppService(uint8_t op, void *p, uint16_t n);
#endif
