#!/usr/bin/env python3
"""The firmware's sprintf (App/external/printf) against the computer's, for every kind of format
the K10 build uses, with random values."""
import os, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
F = {"i": "%d %+d %02d %03d %2d %3d %4d %06d %+03d %ld", "u": "%u %02u %03u %04u %05u %06u %2u %3u %01u %03o %06x %x %X %4u %5u", "s": "%s %.1s %.2s %.3s %.4s %.8s %2s %3s %4s"}
rows = "".join('T%s("%s")' % (k, f) for k, v in F.items() for f in v.split())
C = r"""
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
int fw_sprintf(char *, const char *, ...);
static int bad, n; static char a[64], b[64];
#define CK(f) do { n++; if (strcmp(a, b)) { bad++; if (bad < 8) printf("FAIL %s: [%s] for [%s]\n", f, a, b); } } while (0)
static int v(void) { static const int w[] = { 0, 1, -1, 9, 10, 99, 100, 999, 1000, 99999, 100000, -7, -99, 2147483647, -2147483647 }; return rand() % 3 ? (int)(((unsigned)rand() * 2654435761u) >> (rand() % 32)) : w[rand() % 15]; }
#define Ti(f) for (int i = 0; i < 3000; i++) { int x = v(); if (strstr(f, "l")) { fw_sprintf(a, f, (long)x); sprintf(b, f, (long)x); } else { fw_sprintf(a, f, x); sprintf(b, f, x); } CK(f); }
#define Tu(f) for (int i = 0; i < 3000; i++) { unsigned x = (unsigned)v(); fw_sprintf(a, f, x); sprintf(b, f, x); CK(f); }
#define Ts(f) for (int i = 0; i < 40; i++) { char s[20]; int l = rand() % 18; for (int k = 0; k < l; k++) s[k] = 'A' + rand() % 26; s[l] = 0; fw_sprintf(a, f, s); sprintf(b, f, s); CK(f); }
int main(void) { """ + rows + r"""
    for (int i = 0; i < 2000; i++) { unsigned x = (unsigned)v() % 100000; fw_sprintf(a, "%u.%05u MHz %c%%", x / 7, x, 'A' + x % 26); sprintf(b, "%u.%05u MHz %c%%", x / 7, x, 'A' + x % 26); CK("mixed"); fw_sprintf(a, "%0*u", (int)(x % 8), x); sprintf(b, "%0*u", (int)(x % 8), x); CK("%0*u"); }
    printf(bad ? "%d of %d FAILED\n" : "all %2$d passed\n", bad, n); return bad != 0; }
"""
with tempfile.TemporaryDirectory() as d:
    s = open(ROOT + "/App/external/printf/printf.c").read().replace("#ifdef PRINTF_INCLUDE_CONFIG_H", "#if 0")
    open(d + "/p.c", "w").write("void _putchar(char c) { (void)c; }\n" + s); open(d + "/t.c", "w").write(C)
    r = subprocess.run(f"cc -w -m64 -Dsprintf_=fw_sprintf -I{ROOT}/App -I{ROOT}/App/external/printf -c {d}/p.c -o {d}/p.o && cc -w {d}/t.c {d}/p.o -o {d}/t", shell=True, capture_output=True, text=True)
    if r.returncode: sys.exit(r.stderr[:1500])
    sys.exit(subprocess.run([d + "/t"]).returncode)
