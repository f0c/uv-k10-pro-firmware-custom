/* The transmitter's tones, for leaf 1 and its start in leaf 2. */
#ifndef SSTV_TONE_H
#define SSTV_TONE_H
#define REG_51  0x51
#define REG_71  0x71                   /* tone 1: (f * 1353245 + 2^16) >> 17 */
#define F1100   11357u
#define F1200   12389u
#define F1300   13422u
#define F1500   15487u
#define F1900   19616u
#define F2300   23746u
#define MS(x)   ((x) * 48000u)
#define LEAD_IN 1000u                  /* ms of 1900 Hz before the VIS: squelch, repeater */

static void tone(uint16_t f, uint32_t cyc) {
    while ((int32_t)(clkCyc() - g.next) < 0) {}
    if (f != g.f) { g.A->bk_write(REG_71, f); g.f = f; }
    g.next += cyc;
}

#endif
