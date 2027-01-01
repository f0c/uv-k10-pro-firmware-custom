#!/usr/bin/env python3
"""Runs the built SSTV overlay (sstv.elf, Thumb) in Unicorn: a stubbed service
table, a cycle clock, an ADC fed with SSTV audio, and a flash that behaves as the
radio's (an erase runs on for 45 ms, a page program takes 0.7 ms, programming only
clears bits). Checks what the app stores in the picture containers against the
picture sent, and what it sends against the mode's tones.

  python emu.py            needs unicorn, pyelftools, numpy
"""
import os, struct, sys, zlib
import numpy as np
from unicorn import *
from unicorn.arm_const import *
from elftools.elf.elffile import ELFFile
HERE = os.path.dirname(os.path.abspath(__file__)); APP = os.path.join(HERE, "..")
sys.dont_write_bytecode = True; sys.path.insert(0, HERE)
import modes as M
FS, SIM = 9600, 48000
W = 320

# ---------------------------------------------------------------- pictures ---
def photo(h=256):
    y, x = np.mgrid[0:h, 0:W] / 1.0; y *= 256 / h
    a = np.stack([128 + 100 * np.sin(x / 40) + 20 * np.sin(y / 9), 128 + 90 * np.sin(y / 50 + x / 90),
                  128 + 100 * np.cos(x / 70 - y / 45)], 2)
    s = 256 / h
    def box(y0, y1, x0, x1, c): a[int(y0 / s):int(y1 / s), x0:x1] = c
    box(60, 120, 80, 140, [220, 40, 40]); box(100, 180, 180, 260, [30, 60, 210])
    box(30, 60, 200, 300, [250, 250, 250]); box(190, 230, 40, 120, [10, 10, 10])
    return np.clip(a, 0, 255)
def ycc(a):
    r, g, b = a[..., 0], a[..., 1], a[..., 2]; y = .299 * r + .587 * g + .114 * b
    return np.stack([y, 128 + .564 * (b - y), 128 + .713 * (r - y)], -1)
def rgb(y, cb, cr):
    return np.clip(np.stack([y + 1.402 * (cr - 128), y - .344 * (cb - 128) - .714 * (cr - 128), y + 1.772 * (cb - 128)], -1), 0, 255)
def psnr(a, b): return 10 * np.log10(255 ** 2 / max(np.mean((a - b) ** 2), 1e-9))
def blob(a):                             # a picture as a container holds it
    h = a.shape[0]; c = ycc(a); o = bytearray()
    q = lambda v: np.clip(np.round(v), 0, 255).astype(np.uint8).tobytes()
    for p in range(h // 2):
        o += q(c[2 * p, :, 0]) + q(c[2 * p + 1, :, 0])
        for k in (1, 2): o += q(c[2 * p:2 * p + 2, :, k].reshape(2, W // 2, 2).mean((0, 2)))
    return struct.pack("<IHHIII12s32s", 0x5049434B, h, h, 1, 0, 0, b"", b"test card").ljust(256, b"\xff") + bytes(o)
def stored(d):                           # and back
    magic, lines, got, seq, utc, freq, mode, title = struct.unpack_from("<IHHIII12s32s", d)
    if magic != 0x5049434B: return None
    p = np.frombuffer(d[256:256 + lines // 2 * 960], np.uint8).reshape(-1, 960).astype(float)
    y = p[:, :640].reshape(-1, W); cb = p[:, 640:800].repeat(2, 0).repeat(2, 1); cr = p[:, 800:].repeat(2, 0).repeat(2, 1)
    return dict(lines=lines, got=got, seq=seq, freq=freq, mode=mode.split(b"\0")[0].decode(), rgb=rgb(y, cb, cr))

# ------------------------------------------------------------------- audio ---
def transmit(mi, img, ppm=0, snr=None, seed=1, cut=None):
    """ADC samples (9.6 kHz) of picture img(h) in mode mi through an FM audio path."""
    name, vis, segs, w, periods, pre = M.MODES[mi]
    pd = any(k == M.K_Y1 for k, _ in segs); H = periods * (2 if pd else 1)
    a = img(H); c = ycc(a); f, d = [], []
    def seg(fr, ms): f.append([fr]); d.append([ms])
    seg(0, 300); seg(1900, 300); seg(1200, 10); seg(1900, 300); seg(1200, 30)
    for i in range(8): seg(1100 if M.vis_byte(vis) >> i & 1 else 1300, 30)
    seg(1200, 30)
    if pre: seg(1200, pre)
    for p in range(periods):
        r = p * (2 if pd else 1)
        for k, ms in segs:
            if k >= M.K_ALT: seg((2300 if p & 1 else 1500) if k == M.K_ALT else k, ms); continue
            if k in (M.K_Y, M.K_Y1): v = c[r + (k == M.K_Y1), :, 0]
            elif k in (M.K_R, M.K_G, M.K_B): v = a[r, :, {M.K_R: 0, M.K_G: 1, M.K_B: 2}[k]]
            else:
                ch = {M.K_CR: 2, M.K_CB: 1, M.K_RB: 1 if p & 1 else 2}[k]; q = r & ~1
                v = c[q:q + 2, :, ch].mean(0) if pd or k == M.K_RB else c[r, :, ch]
            f.append(1500 + np.clip(v, 0, 255) * 800 / 255); d.append(np.full(W, ms / W))
        if cut and p >= cut: break
    seg(0, 1200)
    f, e = np.concatenate(f), np.cumsum(np.concatenate(d)) * (1 + ppm * 1e-6)
    n = int(e[-1] * SIM / 1000); fr = f[np.minimum(np.searchsorted(e, (np.arange(n) + .5) * 1000 / SIM), len(f) - 1)]
    x = np.sin(2 * np.pi * np.cumsum(fr) / SIM) * 3000 * (fr > 0)
    rnd = np.random.default_rng(seed)
    if snr is not None: x = x + rnd.normal(0, 3000 / 2 ** .5 / 10 ** (snr / 20), n)
    def iir(b, a, x):
        try:
            from scipy.signal import lfilter; return lfilter(b, a, x)
        except ImportError:
            y = np.empty(len(x)); z = [0.0] * (len(b) - 1)
            for i, v in enumerate(x.tolist()):
                o = b[0] * v + z[0]
                for j in range(1, len(b)): z[j - 1] = b[j] * v - a[j] * o + (z[j] if j < len(z) else 0.0)
                y[i] = o
            return y
    g = np.exp(-2 * np.pi * 300 / SIM); x = iir([g, -g], [1, -g], x)
    k = 1 - np.exp(-1 / (SIM * 750e-6)); x = iir([k, 0], [1, k - 1], x) * np.sqrt(1 + (2 * np.pi * .75) ** 2)
    t = np.tan(np.pi * 3000 / SIM); s = 1 / 2 ** .5; m = 1 / (1 + t / s + t * t)
    x = iir([t * t * m, 2 * t * t * m, t * t * m], [1, 2 * (t * t - 1) * m, (1 - t / s + t * t) * m], x)
    return np.clip(np.round(2048 + .065 * x[::5] + rnd.normal(0, 1, len(x[::5]))), 0, 4095).astype(int), a

# ---------------------------------------------------------------- emulator ---
def api_names():
    """the function/pointer members of app_api_t, in order (App/apps/app_api.h)"""
    import re
    s = open(os.path.join(APP, "..", "app_api.h")).read()
    s = re.sub(r"/\*.*?\*/", "", s, flags=re.S); s = s[s.index("struct app_api {"):]; s = s[s.index("{") + 1:s.index("\n}")]
    s = re.sub(r"^#.*$", "", s, flags=re.M)
    out = []
    for m in s.split(";"):
        m = " ".join(m.split())
        if not m: continue
        f = re.search(r"\(\*\s*(?:const\s+)?(\w+)\)\s*\(", m) or re.search(r"\(\*\s*(\w+)\)", m)
        out.append(f.group(1) if f else re.search(r"(\w+)(?:\[\d*\])*$", m).group(1))
    return out[out.index("api_size") + 1:]
API_NAMES = api_names()
RAM, API, STUB, FB, SL, END = 0x20000000, 0x20030000, 0x20031000, 0x20032000, 0x20032400, 0x20033000
VMA = 0x20000280
class Emu:
    def __init__(self, adc=(), keys=None, boxes=(("TX1", 0), ("RX1", 1), ("RX2", 1), ("RX3", 1)), cfg=b"\xff" * 4, passes=(), clock=True):
        self.clock, self.sound, self.shown = clock, False, []
        self.adc, self.keys, self.T = adc, keys or (lambda e: 19), 0
        self.names = [b[0] for b in boxes]; self.rx = [b[1] for b in boxes]
        self.box = [bytearray(os.urandom(4) + b"\0" * 0x1EFFC) for _ in boxes]     # old rubbish, no magic
        self.tones, self.cfg, self.busy, self.late, self.waits, self.leaf = [], cfg, 0, 0, 0, None
        self.shots, self.bad = [], 0
        self.assets = open(APP + "/sstv_assets.bin", "rb").read()
        self.leaves = [open(f"{APP}/leaf{i}.bin", "rb").read() for i in range(7)]
        self.list = b"".join(struct.pack("<I", 0x31475053) + p for p in passes).ljust(1024, b"\xff"); self.tuned, self.reg, self.vfo, self.texts = [], {}, 14580000, []
        u = self.u = Uc(UC_ARCH_ARM, UC_MODE_THUMB | UC_MODE_MCLASS); u.mem_map(RAM, 0x40000)
        elf = ELFFile(open(APP + "/sstv.elf", "rb"))
        self.sym = {s.name: s["st_value"] for s in elf.get_section_by_name(".symtab").iter_symbols()}
        u.mem_write(VMA, open(APP + "/sstv.bin", "rb").read())
        self.win = VMA + 4096 - int(next(l for l in open(APP + "/build.sh") if l.startswith("LEAF_WIN_SIZE")).split("=")[1].split()[0], 16)
        tab, self.stub = bytearray(struct.pack("<BBH", 17, 5, 4 + 4 * len(API_NAMES))), {}
        for i, n in enumerate(API_NAMES):
            if n in ("fb", "status_line"): tab += struct.pack("<I", FB if n == "fb" else SL); continue
            a = STUB + 4 * i; u.mem_write(a, b"\x70\x47\x00\xbf"); self.stub[a] = n; tab += struct.pack("<I", a | 1)
        u.mem_write(API, bytes(tab)); u.mem_write(END, b"\0\xbf\0\xbf")
        u.hook_add(UC_HOOK_CODE, self.call, begin=STUB, end=STUB + 4 * len(API_NAMES))
        self.next = self.sym["g"] + 140         # g.next, what the busy waits wait for (sstv.h)
    def flash(self):                            # any flash access waits for a running erase
        if self.T < self.busy: self.waits += 1; self.late = max(self.late, self.busy - self.T); self.T = self.busy
    def rd(self, a, n): return bytes(self.u.mem_read(a, n))
    def call(self, u, addr, size, data):
        n = self.stub.get(addr)
        if n is None: return
        r = [u.reg_read(x) for x in (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3)]
        i32 = lambda v: v - (1 << 32) if v >> 31 else v
        ret = None
        if n == "cycles_48mhz":                 # straight to the time waited for
            w = i32((struct.unpack("<I", self.rd(self.next, 4))[0] - self.T) & 0xFFFFFFFF)
            self.T += w - 1 if 60 < w < 48_000_000 * 3 else 60; ret = self.T   # - 1: the catch-up loop ends there
        elif n == "af_capture_sample":
            self.T += 900; i = self.T // 5000; ret = int(self.adc[i]) if i < len(self.adc) else 2048
        elif n in ("idivmod", "uidivmod"):
            a, b = (i32(r[0]), i32(r[1])) if n == "idivmod" else r[:2]
            q = 0 if b == 0 else abs(a) // abs(b) * (1 if (a >= 0) == (b >= 0) else -1)
            self.T += 180; u.reg_write(UC_ARM_REG_R1, (a - q * b) & 0xFFFFFFFF); ret = q
        elif n == "get_key": self.T += 19200; ret = self.keys(self)
        elif n == "ticks_ms": ret = self.T // 480000 * 10
        elif n in ("blit_page", "blit_line", "blit_status"): self.T += 72000
        elif n == "blit_full": self.T += 504000; self.shots.append(self.rd(SL, 128) + self.rd(FB, 896))
        elif n == "delay_ms": self.T += r[0] * 48000
        elif n == "asset_read": self.flash(); self.T += 1200 + r[2] * 20; u.mem_write(r[1], self.assets[r[0]:r[0] + r[2]]); ret = r[2]
        elif n == "leaf_load":
            self.flash()
            if self.leaf != r[0]:
                b = self.leaves[r[0]]; self.T += len(b) * 90; u.mem_write(self.win, b); u.ctl_remove_cache(self.win, self.win + 0x800); self.leaf = r[0]
            ret = 1
        elif n == "k10_pic":
            op, at, buf, ln = r; s = at if op == 0 else at >> 24; off = at & 0xFFFFFF; ret = 0
            if op == 0:
                self.flash(); self.T += 3000 * max(1, len(self.box) - s)
                if s >= len(self.box): ret = -1
                else:
                    ret = s
                    if buf: u.mem_write(buf, bytes([self.rx[s]]) + self.names[s].encode().ljust(7, b"\0"))
            elif s >= len(self.box) or off + ln > 0x1F000: ret = -1
            elif op == 1: self.flash(); self.T += 6000 + ln * 20; u.mem_write(buf, bytes(self.box[s][off:off + ln]))
            elif op == 2:
                self.flash(); d = self.rd(buf, ln)
                for j in range(ln):
                    v = self.box[s][off + j] & d[j]; self.bad += v != d[j]; self.box[s][off + j] = v
                self.T += 20000 + 4000 + ln * 20 + ((off + ln - 1) // 256 - off // 256 + 1) * 33600
            else: self.flash(); self.T += 4000; k = off & ~4095; self.box[s][k:k + 4096] = b"\xff" * 4096; self.busy = self.T + 45 * 48000
        elif n == "bk_write":
            self.reg[r[0]] = r[1] & 0xFFFF
            if r[0] == 0x71: self.tones.append((self.T, r[1] & 0xFFFF))
            if r[0] == 0x39: self.tuned.append((self.T, self.reg[0x38] | self.reg[0x39] << 16))
            self.T += 400
        elif n == "bk_read": ret = 0xBFF1; self.T += 400
        elif n == "k10_tune":
            rx, tx, tone, am, op = struct.unpack("<IIHBB", self.rd(r[0], 12)); self.T += 480000; ret = 1; self.vfo = rx // 10; self.tuned.append((self.T, self.vfo)); assert not op
        elif n == "tx_tone": self.tones.append((self.T, M.reg71(r[0]))); self.T += 50 * 48000
        elif n == "tx_state": ret = 0
        elif n == "rx_freq": ret = self.vfo
        elif n == "k10_aprs": u.mem_write(r[1], struct.pack("<II", 1800000000 + self.T // 48000000 if self.clock else 0, 0)); ret = int(self.clock)
        elif n == "cfg_load": u.mem_write(r[0], self.cfg[:r[1]])
        elif n == "cfg_save": self.cfg = self.rd(r[0], r[1])
        elif n == "display_clear": u.mem_write(FB, bytes(896))
        elif n == "status_clear": u.mem_write(SL, bytes(128))
        elif n == "sys_storage_read":
            self.flash(); self.T += 6000 + r[2] * 20; o = r[0] - 0x321000
            u.mem_write(r[1], self.list[o:o + r[2]] if 0 <= o < 1024 else b"\xff" * r[2] if r[0] == 0x320000 else bytes(r[2]))
        elif n == "print_tiny": self.texts.append(self.rd(r[0], 40).split(b"\0")[0].decode("latin1")); self.T += 2000
        elif n == "audio_path": self.sound = bool(r[0]); self.T += 2000
        elif n == "draw_frequency": self.shown.append((self.T, r[0])); self.T += 2000
        elif n in ("print_bold", "print_normal", "print_inverse", "draw_battery", "battery_sample", "backlight_on",
                   "backlight_update", "set_af", "tx_set_params", "tx_mute", "tx_end", "af_capture_open",
                   "af_capture_close"): self.T += 2000
        else: raise RuntimeError("unexpected service " + n)
        if ret is not None: u.reg_write(UC_ARM_REG_R0, ret & 0xFFFFFFFF)
    def run(self):
        u = self.u; u.reg_write(UC_ARM_REG_SP, RAM + 0x2FFF0); u.reg_write(UC_ARM_REG_R0, API); u.reg_write(UC_ARM_REG_LR, END | 1)
        u.emu_start(self.sym["app_main"] | 1, END); return self

def receive(mi, want, **kw):
    adc, sent = transmit(mi, photo, **kw); end = len(adc) * 5000
    e = Emu(adc, keys=lambda e: 13 if e.T > end and (e.T // 4800000) & 1 else 19).run()
    got = [stored(bytes(b)) for b in e.box]; p = next((x for x in got if x), None); name = M.MODES[mi][0]
    if not p: return f"{name:10s} {kw} NOTHING STORED", False, None
    n = p["got"]; ref = photo(p["lines"])
    q = psnr(p["rgb"][2:n - 2], ref[2:n - 2])
    ok = p["mode"] == name and n == p["lines"] and q >= want and not e.bad and sum(x is not None for x in got) == 1
    return (f"{name:10s} {str(kw):22s} {n}/{p['lines']} lines, {q:.1f} dB, erase waits {e.waits}, "
            f"programmed over data {e.bad}", ok, p)

def send(mi):
    """MENU with the test card in TX1: the tones the app keys against the mode's"""
    st = {"n": 0}
    def keys(e):
        st["n"] += 1
        return 10 if st["n"] == 2 else 13 if len(e.tones) > 1000 and st["n"] % 2 else 19
    e = Emu(keys=keys, cfg=bytes([0, mi, 0, 0])); e.box[0][:] = (blob(photo(240)) + b"\xff" * 0x1F000)[:0x1F000]
    done = {"t": None}; st2 = {"q": False}
    total = sum(ms for _, ms in M.MODES[mi][2]) * M.MODES[mi][4] + 2300
    e.keys = lambda x: (10 if x.T < 60_000_000 and st.setdefault("m", 0) == 0 and not st.update(m=1) else
                        13 if x.T > (total + 1500) * 48000 and (x.T // 4800000) & 1 else 19)
    e.run()
    t0 = e.tones[0][0] + 50 * 48000
    # what a receiver measures: the tone at each moment, against the ideal line
    T = np.array([t - t0 for t, _ in e.tones[1:]]); V = np.array([v for _, v in e.tones[1:]])
    c = ycc(photo(240)); a = photo(240); name, vis, segs, w, periods, pre = M.MODES[mi]
    t = (1000 + 300 + 10 + 300 + 30 + 240 + 30 + pre) * 48000.; err = []; lpp = 2 if any(k == M.K_Y1 for k, _ in segs) else 1
    for p in range(periods):
        ln = p * 240 // periods if lpp == 1 else p * 240 // periods & ~1
        for k, ms in segs:
            d = ms * 48000.
            if k < M.K_ALT:
                x = np.arange(4, 316, 8); at = t + (x + .5) * d / 320; got = V[np.searchsorted(T, at, "right") - 1]
                f = got * 131072 / 1353245
                if k in (M.K_Y, M.K_Y1): v = c[ln + (k == M.K_Y1), :, 0]
                elif k <= M.K_B: v = a[ln, :, {M.K_R: 0, M.K_G: 1, M.K_B: 2}[k]]
                else: ch = {M.K_CR: 2, M.K_CB: 1, M.K_RB: 1 if p & 1 else 2}[k]; v = c[ln & ~1, :, ch]
                err.append(f - 1500 - np.clip(v[x], 0, 255) * 800 / 255)
            t += d
    err = np.concatenate(err); mae = np.median(np.abs(err))
    drift = (e.tones[-1][0] - t0 - t) / 48000
    return f"TX {name:10s} median tone error {mae:.1f} Hz, {np.mean(np.abs(err) > 60) * 100:.1f} % beyond 60 Hz, end {drift:+.1f} ms", mae < 12 and abs(drift) < 20

# ---------------------------------------------------------------- passes ---
sys.path.insert(0, os.path.join(APP, "../../../tools"))
def a_pass(aos, mhz, name, flags=0x14):
    """an invented pass (tools/k10_sat.py): its record and the range rate at each second"""
    import k10_sat as ks
    _, geo, _ = ks.demo(0); p = bytearray(ks.page(name, aos, geo, mhz)); p[0] |= flags
    return bytes(p), [g[2] for g in geo]
def followed(at, mhz=437.55, mode="Robot 36"):
    """a picture `at` seconds into a pass: stored as well as without one, on the frequency all the time"""
    T0 = 1800000000; rec, rate = a_pass(T0 - at, mhz, "SONATE-2"); mi = [m[0] for m in M.MODES].index(mode)
    adc, _ = transmit(mi, photo); end = len(adc) * 5000
    e = Emu(adc, keys=lambda e: 13 if e.T > end and (e.T // 4800000) & 1 else 19, passes=[rec]).run()
    p = next((x for x in (stored(bytes(b)) for b in e.box) if x), None)
    if not p: return f"pass +{at} s: NOTHING STORED", False
    q = psnr(p["rgb"][2:-2], photo(p["lines"])[2:-2]); tr = [(t, f) for t, f in e.tuned if t > 48000 * 1500]
    off = [abs(f * 10 - mhz * 1e6 * (1 - rate[min(599, int(at + t / 48e6))] / 299792.458)) for t, f in tr]
    gaps = max(b - a for (a, _), (b, _) in zip(tr, tr[1:])) / 48e6 if len(tr) > 1 else 99
    return f"pass +{at} s, {mode}: {p['got']}/{p['lines']} lines, {q:.1f} dB, {len(tr)} tunings, off by {max(off):.0f} Hz at most, kept as {p['freq'] / 1e5:.4f} MHz", \
        p["got"] == p["lines"] and q >= 17.5 and max(off) < 700 and p["freq"] == round(mhz * 1e5) and not e.bad
def chosen():
    """key 5: the list; another pass by hand; MENU on the one taken leaves it"""
    T0 = 1800000000; ps = [a_pass(T0 - 100, 145.88, "ONE")[0], a_pass(T0 + 8000, 437.625, "TWO")[0], a_pass(T0 - 9000, 145.9, "OLD")[0]]
    K = {"R": 12, "M": 10, "E": 13, "5": 5}; out = []
    for keys, want in (("", 14588000), ("5RM", 43762500), ("5M", 14580000), ("5E", 14588000), ("5RRM", 14588000)):
        ev = [(60_000_000 + i * 24_000_000, K[k]) for i, k in enumerate(keys)] + [(60_000_000 + (len(keys) + 2) * 24_000_000 + j * 24_000_000, 13) for j in range(4)]
        last = {}
        def key(e, ev=ev, last=last):
            for t, k in ev:
                if t <= e.T < t + 9_600_000: last.setdefault("f", {})[t] = e.vfo; return k
            return 19
        e = Emu(keys=key, passes=ps).run(); f = [v for t, v in sorted(last["f"].items())][len(keys)]
        out.append(f == want and (not keys or any("TWO" in t and "12" not in t[:2] for t in e.texts)))
    return f"choosing from the list: {out}", all(out)

def heard():
    """a pass chosen by hand is heard (the speaker was off) and its frequency shown with the Doppler; what cannot be taken is said"""
    T0 = 1800000000; ps = [a_pass(T0 - 200, 437.8, "ISS", 4)[0], a_pass(T0 - 9000, 145.9, "OLD", 4)[0]]; out = []
    def go(keys, clock=True):
        ev = [(60_000_000 + i * 24_000_000, k) for i, k in enumerate(keys)]; st = {}
        def key(e):
            for t, k in ev:
                if t <= e.T < t + 9_600_000: return k
            if e.T > 14 * 48_000_000: st.setdefault("s", e.sound); return 13 if e.T // 4800000 & 1 else 19
            return 19
        e = Emu(keys=key, passes=ps, clock=clock).run(); return e, st["s"]
    e, s = go([]); out += [not s and e.vfo == 14580000]
    e, s = go([5, 10]); d = [(t, f) for t, f in e.shown if t > 5 * 48_000_000]; rate = a_pass(0, 437.8, "")[1]
    out += [s, len({f for _, f in d}) > 3 and all(abs(f * 10 - 437.8e6 * (1 - rate[200 + t // 48_000_000] / 299792.458)) < 700 for t, f in d)]
    e, s = go([5, 10, 3]); out += [not s]
    e, s = go([5, 12, 10]); out += [not s and "PASS IS OVER" in e.texts]
    e, s = go([5, 10], clock=False); out += [not s and "NO CLOCK SET" in e.texts]
    return f"a pass by hand: heard, shown as tuned, muted with 3, over, no clock: {out}", all(out)

def middle(mode, line, want, **kw):
    """the start was missed: taken up at that line of the sender's, stored from the top, colours right"""
    mi = [m[0] for m in M.MODES].index(mode); adc, _ = transmit(mi, photo, **kw); _, _, segs, _, periods, pre = M.MODES[mi]
    per = sum(ms for _, ms in segs) * 9.6; lpp = 2 if mode in ("PD50", "PD90") else 1      # lines stored of a period
    adc = np.concatenate([np.full(4800, 2048), adc[int(len(adc) - 1200 * 9.6 - per * (periods - line)):]]); end = len(adc) * 5000 + 48_000_000 * 14
    e = Emu(adc, keys=lambda e: 13 if e.T > end and (e.T // 4800000) & 1 else 19).run()
    got = [x for x in (stored(bytes(b)) for b in e.box) if x]; name = f"{mode} from line {line * lpp} {kw or ''}"
    if len(got) != 1: return f"{name}: {len(got)} pictures", False
    p = got[0]; ref = photo(p["lines"]); n = p["got"]; q = (0, 0)
    for first in range(line * lpp, min(line * lpp + 24 * lpp, p["lines"] - 32)):
        k = min(n, p["lines"] - first) - 4; q = max(q, (psnr(p["rgb"][2:k], ref[first + 2:first + k]), first))
    return f"{name}: {n} lines, the first is the picture's {q[1]}, {q[0]:.1f} dB", p["mode"] == mode and q[0] >= want and n >= (periods - line) * lpp - 24 * lpp and not e.bad
def slipped(cut):
    """Robot 36: in a fade of 8 lines `cut` lines go missing: red and blue are right again soon after"""
    adc, _ = transmit(0, photo); P = 1440; a = len(adc) - 1200 * 96 // 10 - P * 140      # 100 lines in
    gap = 2048 + np.random.default_rng(5).normal(0, 200, P * (8 - cut)); adc = np.concatenate([adc[:a], gap.astype(int), adc[a + P * 8:]]); end = len(adc) * 5000
    e = Emu(adc, keys=lambda e: 13 if e.T > end and (e.T // 4800000) & 1 else 19).run()
    p = next((x for x in (stored(bytes(b)) for b in e.box) if x), None)
    if not p: return f"a fade that takes {cut} line: NOTHING STORED", False
    ref = photo(240); n = min(p["got"], 232); q = max(psnr(p["rgb"][130:n - 4], ref[130 + k:n - 4 + k]) for k in range(-3, 4)); u = psnr(p["rgb"][2:96], ref[2:96])
    return f"a fade that takes {cut} line: {p['got']} lines, {u:.1f} dB before, {q:.1f} dB after", q >= 20 and u >= 24
def silent(seed):
    """two minutes of noise, tones and pulses of no mode: nothing is taken for a picture"""
    rnd = np.random.default_rng(seed); n = 9600 * 120; t = np.arange(n) / 9600; x = rnd.normal(0, 700, n)
    f = 600 + 1500 * np.abs(np.sin(2 * np.pi * .7 * t)) + 300 * np.sin(2 * np.pi * 5 * t); x[n // 3:2 * n // 3] = (500 * np.sin(2 * np.pi * np.cumsum(f) / 9600) + rnd.normal(0, 60, n))[n // 3:2 * n // 3]
    k = np.arange(n) % 1130 < 80; x[2 * n // 3:] = np.where(k, 500 * np.sin(2 * np.pi * 1200 * t), 500 * np.sin(2 * np.pi * 1900 * t))[2 * n // 3:]
    e = Emu(np.clip(2048 + x, 0, 4095).astype(int), keys=lambda e: 13 if e.T > n * 5000 and (e.T // 4800000) & 1 else 19).run(); g = [x["got"] for x in (stored(bytes(b)) for b in e.box) if x]
    return f"noise, a wandering tone, pulses of no mode: {g}", not g
def stopped():
    """EXIT in a picture: the rest of it is not taken up again"""
    adc, _ = transmit(0, photo); at = int(12 * 48e6); end = len(adc) * 5000; seen = []
    def key(e):
        if at <= e.T < at + 9_600_000: return 13
        return 13 if e.T > end and (e.T // 4800000) & 1 else 19
    e = Emu(adc, keys=key).run(); g = [x["got"] for x in (stored(bytes(b)) for b in e.box) if x]
    return f"EXIT stops a picture, the rest is left: {g}", len(g) == 1 and 60 <= g[0] <= 80

if __name__ == "__main__":
    from concurrent.futures import ProcessPoolExecutor
    ix = {m[0]: i for i, m in enumerate(M.MODES)}
    rx = [("Robot 36", 18, {}), ("Robot 72", 20, {}), ("Martin M1", 22, {}), ("Martin M2", 19, {}), ("Scottie S1", 21, {}),
          ("Scottie S2", 19, {}), ("PD50", 20, {}), ("PD90", 22, {}), ("PD120", 21, {}), ("PD160", 22, {}),
          ("Robot 36", 17, dict(snr=12)), ("PD120", 20, dict(snr=12)), ("Martin M1", 19, dict(ppm=8000)), ("PD120", 19, dict(ppm=-8000)),
          ("Scottie DX", 21, {}), ("PD180", 21, {}), ("PD240", 21, {}), ("PD290", 21, {})]
    if len(sys.argv) > 1 and sys.argv[1] in ("mid", "pass"): rx = []
    elif len(sys.argv) > 1: rx = [r for r in rx if r[0].startswith(sys.argv[1])]
    bad = 0
    with ProcessPoolExecutor(max(2, (os.cpu_count() or 4) - 2)) as ex:
        a = [ex.submit(receive, ix[n], w, **k) for n, w, k in rx]
        b = [ex.submit(send, ix[n]) for n in ("Robot 36", "Martin M2", "PD50")] if len(sys.argv) < 2 else []
        if len(sys.argv) < 2 or sys.argv[1] == "pass": b += [ex.submit(followed, t) for t in (30, 280, 560)] + [ex.submit(followed, 270, 145.88, "PD120"), ex.submit(chosen), ex.submit(heard)]
        if len(sys.argv) < 2 or sys.argv[1] == "mid":
            b += [ex.submit(middle, *x) for x in (("Robot 36", 60, 24), ("Robot 36", 61, 24), ("Robot 36", 150, 24), ("PD120", 80, 24), ("PD90", 40, 24), ("Martin M1", 80, 24), ("Scottie S1", 80, 22))]
            b += [ex.submit(middle, "Robot 36", l, 16, snr=12) for l in (30, 31)] + [ex.submit(slipped, 0), ex.submit(slipped, 1), ex.submit(silent, 1), ex.submit(silent, 2), ex.submit(stopped)]
        for f in a + b:
            r = f.result(); print("ok  " if r[1] else "FAIL", r[0], flush=True); bad += not r[1]
            if len(r) > 2 and r[2] and os.environ.get("OUT"):
                p = r[2]; h = p["lines"]; n = p["mode"].replace(" ", "")
                open(f"{os.environ['OUT']}/{n}.ppm", "wb").write(b"P6 320 %d 255\n" % h + p["rgb"].astype(np.uint8).tobytes())
    sys.exit(bad)
