#!/usr/bin/env python3
"""The SSTV modes of the app, after the Dayton paper (JL Barber, "Proposal for
SSTV mode specifications", 2000), as MMSSTV, QSSTV and slowrx use them.

Each mode is one "period" repeated: the segments between two syncs, in the
standard order, as (kind, ms):
  K_Y, K_Y1, K_R, K_G, K_B, K_CR, K_CB, K_RB  picture scan kinds (0..7)
  K_ALT (8)   Robot 36's separator: 1500 Hz on even periods, 2300 Hz on odd ones
  a frequency in Hz (> 8): a fixed tone (sync 1200, porch 1500, neutral 1900)
The sync is the 1200 Hz segment. Scottie sends one extra 9 ms sync after the
VIS (pre), its periods start with a separator and carry the sync in the middle.
PD sends two picture lines per period (Y0, R-Y, B-Y, Y1).

weights: the share of each luminance scan in the RX luminance, out of 4
(G 2, R 1, B 1).
periods: periods per picture; rows: 64 screen rows over them (A / B).
"""
K_Y, K_Y1, K_R, K_G, K_B, K_CR, K_CB, K_RB, K_ALT = range(9)
LUMA_KINDS = {K_Y, K_Y1, K_R, K_G, K_B}

def _robot36():
    return [(1200, 9), (1500, 3), (K_Y, 88), (K_ALT, 4.5), (1900, 1.5), (K_RB, 44)]

def _robot72():
    return [(1200, 9), (1500, 3), (K_Y, 138), (1500, 4.5), (1900, 1.5), (K_CR, 69),
            (2300, 4.5), (1900, 1.5), (K_CB, 69)]

def _martin(scan):
    return [(1200, 4.862), (1500, 0.572), (K_G, scan), (1500, 0.572), (K_B, scan),
            (1500, 0.572), (K_R, scan), (1500, 0.572)]

def _scottie(scan):
    return [(1500, 1.5), (K_G, scan), (1500, 1.5), (K_B, scan), (1200, 9),
            (1500, 1.5), (K_R, scan)]

def _pd(pixel, width):
    scan = pixel * width
    return [(1200, 20), (1500, 2.08), (K_Y, scan), (K_CR, scan), (K_CB, scan), (K_Y1, scan)]

# name, VIS, segments, scan weights (in period order), periods, pre (ms)
MODES = [
    ("Robot 36",   8,  _robot36(),             [4],       240, 0),
    ("Robot 72",   12, _robot72(),             [4],       240, 0),
    ("Martin M1",  44, _martin(146.432),       [2, 1, 1], 256, 0),
    ("Martin M2",  40, _martin(73.216),        [2, 1, 1], 256, 0),
    ("Scottie S1", 60, _scottie(138.24),       [2, 1, 1], 256, 9),
    ("Scottie S2", 56, _scottie(88.064),       [2, 1, 1], 256, 9),
    ("Scottie DX", 76, _scottie(345.6),        [2, 1, 1], 256, 9),
    ("PD50",       93, _pd(0.286, 320),        [2, 2],    128, 0),
    ("PD90",       99, _pd(0.532, 320),        [2, 2],    128, 0),
    ("PD120",      95, _pd(0.19, 640),         [2, 2],    248, 0),
    ("PD160",      98, _pd(0.382, 512),        [2, 2],    200, 0),
    ("PD180",      96, _pd(0.286, 640),        [2, 2],    248, 0),
    ("PD240",      97, _pd(0.382, 640),        [2, 2],    248, 0),
    ("PD290",      94, _pd(0.286, 800),        [2, 2],    308, 0),
]

def cycles(ms):
    """ms -> 48 MHz cycles, exact for every duration of the table."""
    c = round(ms * 48000)
    assert abs(c - ms * 48000) < 1e-6, ms
    return c

def rows(periods):
    """64 rows over the periods: the row accumulator steps (A, B)."""
    from math import gcd
    g = gcd(64, periods)
    return 64 // g, periods // g

def check():
    for name, vis, segs, w, periods, pre in MODES:
        scans = [d for k, d in segs if k in LUMA_KINDS]
        assert len(scans) == len(w) and sum(w) == 4, name
        assert all(cycles(d) % 128 == 0 for d in scans), name     # whole cycles per logo column
        assert sum(1 for k, _ in segs if k == 1200) == 1, name
        a, b = rows(periods)
        assert a <= 255 and b <= 255, name

check()

# ---- the asset record of a mode (sstv.h mode_t), little-endian --------------
#
#  0 u8  vis       the VIS byte, even parity in bit 7
#  1 u8  layout    how a period becomes picture lines (LAYOUTS)
#  2 u8  nscan     picture scans per period (2..4)
#  3 u8  syncMin   shortest sync run taken (samples)
#  4 u8  nseg      TX segments per period
#  5 u8  lpp       TX: lines per period (1, or 2 for PD modes)
#  6 u16 periods
#  8 u16 lines     of the stored picture (even, 256 at most)
# 10 u16 0
# 12 i32 per0      period, samples Q4
# 16 i32 first     start bit start -> end of the first sync, samples
# 20 scan[4]       u8 kind, u8 0, i16 sync end -> scan, samples at per0 less the
#                  filter delay, u16 pixels per sample at per0, Q16
# 44 u32 pre       Scottie's sync after the VIS, cycles (0: none)
# 48 seg[9]        TX: u32 cycles, u16 code (0..7 scan kind, 8 ALT, else REG_71), u16 0
import struct

FS = 9600
DELAY = 6.8           # sync end flag -> real edge, samples
SEG_MAX = 9
RX_SIZE = 44
SIZE = 48 + 8 * SEG_MAX
W = 320               # stored pixels per line; chroma W / 2
# RGB: G B R, a line per period. PD2: Y0 Cr Cb Y1, two lines per period. PD1: the
# same from a wider picture, Y0 and Y1 averaged into one line. R36: Y and Cr or
# Cb in turn. R72: Y Cr Cb.
L_RGB, L_PD2, L_PD1, L_R36, L_R72 = range(5)

def layout(i):
    name, _, segs, _, periods, _ = MODES[i]
    kinds = {k for k, _ in segs}
    if K_G in kinds:
        return L_RGB, periods
    if K_Y1 in kinds:
        return (L_PD2, 2 * periods) if name in ("PD50", "PD90") else (L_PD1, min(periods, periods * 4 // 5 if periods > 256 else periods))
    return (L_R36 if K_RB in kinds else L_R72), periods

def reg71(f):
    return (f * 1353245 + (1 << 16)) >> 17

def vis_byte(vis):
    return vis | (bin(vis).count("1") & 1) << 7

def record(i):
    """The values the app reads for mode i (a dict) and the packed record."""
    name, vis, segs, w, periods, pre = MODES[i]
    s = [k for k, _ in segs].index(1200)
    # picture scans in time order from the sync end, around the period
    t, scans = 0.0, []
    for k, d in segs[s + 1:] + segs[:s]:
        if k < K_ALT:
            n = d * FS / 1000
            px = W // 2 if k >= K_CR else W
            scans.append((k, round(t * FS / 1000 - DELAY), round(px * 65536 / n)))
        t += d
    lay, lines = layout(i)
    lines &= ~1
    per_ms = sum(d for _, d in segs)
    r = dict(name=name, vis=vis_byte(vis), layout=lay, periods=periods, lines=lines, scans=scans,
             syncMin=min(48, round(segs[s][1] * FS / 1000 * 0.4)), nseg=len(segs),
             lpp=2 if any(k == K_Y1 for k, _ in segs) else 1, per0=round(per_ms * FS / 1000 * 16),
             first=round(2880 + (pre + sum(d for _, d in segs[:s + 1])) * FS / 1000),
             pre=cycles(pre) if pre else 0)
    r["segs"] = [(k if k <= K_ALT else reg71(k), cycles(d)) for k, d in segs]
    assert 2 <= len(scans) <= 4 and lines <= 256 and all(st < 65536 and abs(o) < 32768 for _, o, st in scans), name
    b = struct.pack("<6B3H", r["vis"], lay, len(scans), r["syncMin"], r["nseg"], r["lpp"], periods, lines, 0)
    b += struct.pack("<2i", r["per0"], r["first"])
    for k, o, st in scans + [(0, 0, 0)] * (4 - len(scans)):
        b += struct.pack("<BxhH", k, o, st)
    assert len(b) == RX_SIZE
    b += struct.pack("<I", r["pre"])
    for code, cyc in r["segs"] + [(0, 0)] * (SEG_MAX - len(segs)):
        b += struct.pack("<IHxx", cyc, code)
    assert len(b) == SIZE
    return r, b
