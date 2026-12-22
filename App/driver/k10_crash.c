#include "driver/k10_crash.h"
#include "functions.h"
#include "scheduler.h"
#include "py32f0xx.h"

#define CRASH_MAGIC 0x48535243u                 /* "CRSH" */
#define STUCK_10MS  800u

/* The far end of the stack: free RAM as long as the stack has not run into it
 * (the record itself is only written on the way to a reset). */
extern uint8_t _ebss;
#define KEPT ((volatile K10_Crash_t *)(((uintptr_t)&_ebss + 7u) & ~(uintptr_t)7u))

static K10_Crash_t       sLast;
static volatile uint16_t sQuiet = 0xFFFFu;      /* 10 ms since the last poll, 0xFFFF = not watched */

void K10_CRASH_Boot(void)
{
    if (KEPT->Magic == CRASH_MAGIC)
        sLast = *KEPT;
    KEPT->Magic = 0;
}

void K10_CRASH_Alive(void) { sQuiet = 0; }
void K10_CRASH_Pause(void) { sQuiet = 0xFFFFu; }
const K10_Crash_t *K10_CRASH_Last(void) { return &sLast; }

__attribute__((used)) void K10_CRASH_Save(uint8_t kind, const uint32_t *sp)
{
    const uint32_t s = SCHEDULER_GetTick10ms() / 100u;
    KEPT->Pc = sp[6];
    KEPT->Lr = sp[5];
    KEPT->Psr = sp[7];
    KEPT->Sp = (uint32_t)sp;
    KEPT->Kind = kind;
    KEPT->Function = (uint8_t)gCurrentFunction;
    KEPT->Seconds = (uint16_t)(s > 0xFFFFu ? 0xFFFFu : s);
    KEPT->Magic = CRASH_MAGIC;
    __DSB();
    NVIC_SystemReset();
}

void K10_CRASH_Tick10ms(const uint32_t *sp)     /* from SysTick, sp = the interrupted context */
{
    if (sQuiet != 0xFFFFu && ++sQuiet >= STUCK_10MS)
        K10_CRASH_Save(2u, sp);
}
