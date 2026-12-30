#ifndef APP_K10_TRACK_H
#define APP_K10_TRACK_H
#include <stdbool.h>
#include <stdint.h>
void K10_TRACK_Init(void);
void K10_TRACK_Fix(void);               /* k10_gps.c, at every RMC with a fix, in an app too */
void K10_TRACK_Tick500ms(void);
int  K10_TRACK_App(void *p, uint16_t n);/* APP_K10_TRACK (app_api.h) */
bool K10_TRACK_BeaconDue(void);         /* the smart beacon */
void K10_TRACK_Beaconed(void);
#endif
