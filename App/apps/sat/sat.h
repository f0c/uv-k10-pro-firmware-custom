/* Sat: what the resident root (sat_app.c) and the leaves share. */
#ifndef SAT_H
#define SAT_H
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "../app_api.h"
#include "../sat_list.h"
#include "sat_assets.h"

enum { LEAF_PLOT = 0, LEAF_LIST = 1, LEAF_TEXT = 2 };
#define CX 64
#define CY 27
#define RY 27                          /* radii of the horizon: 27 rows, 39 columns */
#define EARLY 30                       /* s before AOS the downlink is heard, here and on the phone */
#define LATE  30                       /* s after LOS */
#define NEAR  90                       /* s before AOS a pass is kept: the phone opens Sat 60 s before its own */
#define TX_MAX_MS 180000u
#define SEGS SAT_SEGS
#define STEPS 4u                       /* dots drawn from one point to the next */

typedef struct {
    uint8_t  prevKey, spk, sql, open, audio, act;
    uint8_t  why;                      /* of denied: T_WHY */
    uint8_t  src, list, sel;           /* record of g.p (sat_list.h); the list is shown; the line in it */
    bool     running, have, tuned;
    bool     chosen;                   /* by hand, or just sent by the phone: another one that runs does not replace it */
    uint16_t az;
    uint32_t first;                    /* the second Sat began in */
    uint32_t sent;                     /* AOS of the phone's pass */
    uint32_t utc, tune, down;          /* now; second last tuned for; 10 Hz */
    uint32_t denied;                   /* PTT was refused: said until then */
    int32_t  zone;
    int32_t  e, n, km, v;              /* where it is now; m/s, going away */
    sat_pass_t p, q;
} sat_t;
extern sat_t g;
extern const app_api_t *A;

/* root */
void *memset(void *d, int c, size_t n);
void *memcpy(void *d, const void *s, size_t n);
bool active(void);
bool uplink(void);
static inline int32_t since(void) { return (int32_t)(g.utc - g.p.aos); }      /* s since AOS */
static inline int32_t len(void) { return (int32_t)(g.p.los - g.p.aos); }
static inline int32_t mix(int32_t a, int32_t b, int32_t f) { return a + (b - a) * f / 256; }
void draw(bool tx);
/* leaf 0 */
void drawPlot(void);
/* leaf 2 */
void drawText(bool tx);
/* leaf 1 */
void listDraw(void);
bool listKey(uint8_t k);               /* true: another pass was taken */
uint8_t listNext(void);
#endif
