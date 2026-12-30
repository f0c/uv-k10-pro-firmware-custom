/* Leaf 4: the list of the satellite passes taken along (../sat_list.h);
 * its keys are in leaf 3. */
#define SAT_LIST_UI
#include "sstv.h"
#include "../sat_list.h"

static void clock(uint32_t *t) { t[0] = t[1] = 0; g.A->k10_aprs(APP_K10_TIME, t, 8); }
void passShow(void) {
    char s[24];
    uint32_t t[2];
    clock(t);
    g.A->asset_read(T_NOLIST, s, sizeof s);
    satListDraw(g.A, g.lsel, (uint8_t)(g.pass - 1u), t[0], (int32_t)t[1], s);
    g.A->blit_full();
}
