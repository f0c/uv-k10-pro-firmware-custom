/* Leaf 1: the passes taken along. */
#define SAT_LIST_UI
#define SAT_LIST_NEXT
#define SAT_LIST_STEP
#include "sat.h"

uint8_t listNext(void) { return satNext(A, g.utc, 30u * 86400u, 0); }
void listDraw(void) {
    char s[24];
    A->asset_read(T_NOLIST, s, sizeof s);
    satListDraw(A, g.sel, g.src, g.utc, g.zone, s);
    A->status_clear();
    A->print_inverse("PASSES", 2, 0, true, true, 26);
    A->draw_battery();
    A->blit_status();
    A->blit_full();
}
bool listKey(uint8_t k) {
    if (!g.list) { g.list = 1; g.sel = g.src ? g.src : satStep(A, 0, true); return false; }
    if (k == APP_KEY_UP || k == APP_KEY_DOWN) { g.sel = satStep(A, g.sel, k == APP_KEY_DOWN); return false; }
    g.list = 0;
    if (k == APP_KEY_EXIT || !g.sel) return false;
    sat_pass_t p;
    A->sys_storage_read(satAddr(g.sel), &p, sizeof p);
    if (!satOk(&p) || p.los + SAT_LATE <= g.utc) return false;       /* over */
    g.src = g.sel;
    return true;
}
