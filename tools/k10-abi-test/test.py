#!/usr/bin/env python3
"""Which apps the loader lets run: its own app_abi_ok / app_read_validated_header, cut out of
App/apps/app_overlay.c, over real .app files.
    python3 test.py [directory of upstream .app files]   (build/Apps-K10 is always checked)"""
import glob, os, re, struct, subprocess, sys, tempfile
ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
S = open(ROOT + "/App/apps/app_overlay.c").read()
def cut(n):
    m = re.search(r"^static [a-z_0-9]+ " + n + r"\([^;{]*\)\n\{.*?^\}\n", S, re.S | re.M); assert m, n; return m.group(0)
C = r"""
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <stddef.h>
#define ENABLE_K10
#define _Static_assert(...)
#include "app_overlay.h"
#define APP_AVAILABLE_CAPS (APP_CAP_FM | APP_CAP_BEAM2 | APP_CAP_SYSINFO | APP_CAP_CFG_PROXY | APP_CAP_SERIAL)
static uint8_t f[64]; static void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n) { (void)a; memcpy(p, f, n); }
""" + cut("app_name_is") + cut("app_abi_ok") + cut("app_read_validated_header") + r"""
int main(int c, char **v) { for (int i = 1; i < c; i++) { FILE *h = fopen(v[i], "rb"); fread(f, 1, 64, h); fclose(h); app_header_t o; printf("%d %.16s\n", app_read_validated_header(0, &o), f + 20); } }
"""
bad = 0
def ck(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
with tempfile.TemporaryDirectory() as d:
    open(d + "/t.c", "w").write(C)
    subprocess.run(["cc", "-w", "-I" + ROOT + "/App/apps", d + "/t.c", "-o", d + "/t"], check=True)
    def run(files): return {l[2:].strip("\0 "): int(l[0]) for l in subprocess.run([d + "/t"] + files, capture_output=True, text=True).stdout.splitlines()}
    ABI = 3
    own = sorted(glob.glob(ROOT + "/build/Apps-K10/*.app")); r = run(own)
    ck(own and not any(r.values()), f"all {len(own)} apps of this firmware run" + str([n for n, e in r.items() if e] or ""))
    named = set(re.search(r'own_build\[\] = "(.*?)"', S).group(1).split("\\0")) - {""}
    def patched(src, abi=None, api=None, name=None):
        b = bytearray(open(src, "rb").read()[:64])
        if abi is not None: b[6] = abi
        if api is not None: b[7] = api
        if name: b[20:36] = name.encode().ljust(16, b"\0")
        p = f"{d}/{len(os.listdir(d))}.app"; open(p, "wb").write(b); return p
    r = run([patched(p, abi=1) for p in own])
    ck({n for n, e in r.items() if e == ABI} == named and all(e in (0, ABI) for e in r.values()), "the same apps as 1.3.2 marked them: only " + ", ".join(sorted(named)) + " refused")
    ck(run([patched(own[0], abi=1, name="Somebody's app")]) == {"Somebody's app": 0}, "an app of somebody else, ABI 1: runs")
    ck(run([patched(own[0], abi=17), ]).popitem()[1] == ABI and run([patched(own[0], abi=0)]).popitem()[1] == ABI, "ABI 17 and 0 refused")
    ck(run([patched(own[0], abi=1, api=5, name="Newer")]) == {"Newer": ABI}, "API level 5 (upstream 8.0) refused")
    if len(sys.argv) > 1:
        up = sorted(glob.glob(sys.argv[1] + "/*.app")); r = run(up)
        print(f"     upstream: {sum(e == 0 for e in r.values())} of {len(up)} run; not: " + ", ".join(f"{n} ({e})" for n, e in sorted(r.items()) if e))
        ck({n for n, e in r.items() if e} <= named, "only the named ones are refused")
print("FAILED" if bad else "all passed"); sys.exit(bad > 0)
