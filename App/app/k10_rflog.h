#ifndef APP_K10_RFLOG_H
#define APP_K10_RFLOG_H
#include <stdint.h>
void K10_RFLOG_Init(void);
void K10_RFLOG_Tick(void);          /* every 100 ms */
void K10_RFLOG_AppTx(uint32_t freq, uint16_t channel, uint8_t power);  /* an app keys up */
void K10_RFLOG_AppTxEnd(void);
int  K10_RFLOG_App(uint16_t n);     /* APP_K10_RFLOG (app_api.h) */
#endif
