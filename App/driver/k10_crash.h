#ifndef DRIVER_K10_CRASH_H
#define DRIVER_K10_CRASH_H
/* What stopped the firmware last time: a hard fault, or a main loop that has
 * not polled the keys for 8 s. The place is kept in RAM over the reset that
 * follows, so the radio comes back by itself and the phone can ask why. */
#include <stdint.h>

typedef struct {
    uint32_t Magic;
    uint32_t Pc, Lr, Psr;       /* where it was; Psr & 0x3F = the interrupt, 0 = main loop */
    uint32_t Sp;
    uint8_t  Kind;              /* 0 none, 1 hard fault, 2 stuck, 3 asked to restart */
    uint8_t  Function;          /* gCurrentFunction */
    uint16_t Seconds;           /* since power-on, saturating */
} K10_Crash_t;                  /* 24 B */

void K10_CRASH_Boot(void);                      /* first thing in Main */
void K10_CRASH_Alive(void);                     /* the keys were polled */
void K10_CRASH_Pause(void);                     /* an app takes over: not watched until K10_CRASH_Alive */
void K10_CRASH_Save(uint8_t kind, const uint32_t *sp);
const K10_Crash_t *K10_CRASH_Last(void);
#endif
