#!/usr/bin/env python3
"""The built SW Radio in the screenshot emulator (../../app_screenshot.py): a model of the Si4732 behind
si_io and of the firmware's APP_K10_SI (App/app/k10_proto.c), worked by the app's keys and by a phone, together.
    python emu.py [directory for screenshots]"""
import os, random, struct, sys
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "../../../..")
sys.dont_write_bytecode = True; sys.path.insert(0, os.path.join(HERE, "../.."))
import app_screenshot as sc
_f = sc.api_fields; sc.api_fields = lambda: [f for f in _f() if f[0] != "endif"]
OUT = sys.argv[1] if len(sys.argv) > 1 else None; bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
FM, AM, LSB, USB = range(4)
WIN = int(next(l for l in open(os.path.join(HERE, "../build.sh")) if l.startswith("LEAF_WIN_SIZE")).split("=")[1].split()[0], 16)
K10 = {"BAND": "1", "A/B": "2", "V/M": "3"}
class SW(sc.Emu):
    """chip: what the Si4732 was told. phone: (s, changes), sent as command 0x07D6 is, active=0: off. told: the app's last word."""
    def __init__(self, seconds, keys=(), phone=(), on=None, shots=(), present=1, cfg=b"\xff" * 16, stations=(), patch=1):
        self.leaves, self.cur = [open(os.path.join(HERE, "..", f"leaf{i}.bin"), "rb").read() for i in range(4)], None
        self.fm, self.fmMute, self.fmVol, self.fmLog = None, False, None, []     # the BK1080: MHz x 10 while it is on
        self.present, self.patch, self.phone, self.answers = present, patch, list(phone), []
        self.want = dict(active=1, mode=1, bw=255, hz=9650000, bfo=0, agc=255, vol=255, muted=255)
        if on: self.phone.insert(0, (0, on))
        self.chip, self.prop, self.st, self.cmds, self.polls = None, {}, dict(active=0), [], []
        self.scans = []; self.stations, self.hard, self.tunes, self.audio, self.noise, self.pending = stations, None, [], True, random.Random(3), 0
        self.k10 = [k for k in keys if k[1] in K10]; keys = [k for k in keys if k[1] not in K10]; self.ex = 0
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"),
                         dict(shots=[(n, t * 1000.) for n, t in shots] or [("end", seconds * 1000.)], rssi=lambda *a: -95, cfg=cfg,
                              keys=[(t * 1000., sc.KEYS[k], d * 1000.) for t, k, d in keys]))
        self.t_end = seconds * 1000. + 50
    muted = property(lambda self: self.fmMute if self.fm else self.prop.get(0x4001, 0))
    def tick(self, ms):
        self.T += ms
        while self.shots and self.T >= self.shots[0][1]:
            l, t = self.shots.pop(0); self.taken.append((l, t, [r[:] for r in self.lcd.rows()]))
        if self.T >= self.t_end: self.u.emu_stop()
    def level(self):                         # a station every 5 kHz (FM 100 kHz) off its middle is 12 dB down
        if not self.stations: return 32, 14
        fm = bool(self.fm); hz = self.fm * 100000 if fm else self.hard; w = 100e3 if fm else 5e3; l = 8 + self.noise.randrange(4)
        for f, a in self.stations: l = max(l, a - 12 * abs(hz - f) / w)
        return int(l), max(0, int(l) - 12 + self.noise.randrange(3))
    def on_stub(self, u, addr, size, data):
        n = self.stubs.get(addr)
        if n == "get_key": self.polls.append(self.T)
        if n == "get_key" and self.k10:      # as app_get_key: F, nothing, the digit while it is held; let go early, the digit all the same
            t, k, d = self.k10[0]; down = t * 1000 <= self.T < (t + d) * 1000
            if down or self.ex in (1, 2):
                self.tick(0.4); self.ex = self.ex + 1 if down and self.ex < 3 else 3
                self.ret([0, sc.KEYS["F"], sc.KEY_INVALID, sc.KEYS[K10[k]]][self.ex]); return
            if self.ex: self.ex = 0; self.k10.pop(0)
        if n == "leaf_load":
            i = self.r(0); ws = self.fw["__mb_workspace_start"]
            assert not ws + 4096 - WIN <= u.reg_read(sc.UC_ARM_REG_LR) < ws + 4096, "a leaf loads another over itself"
            if i != self.cur: u.mem_write(ws + 4096 - WIN, self.leaves[i].ljust(WIN, b"\xde")); u.ctl_remove_cache(ws, ws + 4096); self.cur = i; self.tick(2)
            self.ret(1); return
        if n and n.startswith("fm_"):
            f, b = self.r(0) & 0xFFFF, self.r(1) & 0xFF
            if n in ("fm_enter", "fm_set_freq"):
                assert self.chip is None, "both receivers on"; assert (n == "fm_enter") == (self.fm is None)
                assert f >= {0: 875, 1: 760, 3: 640}[b] and f <= {0: 1080, 1: 1080, 3: 760}[b], (f, b)
                if n == "fm_enter": self.T += 310; self.fmMute = False; self.fmVol = 63
                elif self.muted: self.tunes.append(f * 100000)
                self.fm = f; self.fmLog.append(f)
            elif n == "fm_exit": assert self.fm; self.fm = None
            elif n == "fm_mute": assert self.fm; self.fmMute = bool(self.r(0) & 1)
            elif n == "fm_lo": self.ret({0: 875, 1: 760, 3: 640}[self.r(0) & 0xFF]); return
            elif n == "fm_valid": assert f == self.fm; self.ret(0 if any(round(x / 1e5) == f for x, _ in self.stations) else 0xFFFFFFFF); return
            self.ret(0); return
        if n == "k10_aprs" and self.r(0) & 0xFF == 22:
            assert self.fm; v = self.r(2) & 0xFFFF
            if v <= 63: self.fmVol = v
            l = self.level(); u.mem_write(self.r(1), bytes([l[0], min(15, l[1])])); self.ret(1); return
        if n == "k10_aprs" and self.r(0) & 0xFF == 8:
            p, k = self.r(1), self.r(2) & 0xFFFF
            if k & 8: assert self.pending; self.pending = 0; self.scans.append((self.T, bytes(u.mem_read(p, k >> 8)))); self.ret(0); return
            b = struct.unpack("<BBBBIhBBBBBB", u.mem_read(p, 16))
            was = self.st; self.st = dict(zip(("status", "active", "mode", "bw", "hz", "bfo", "agc", "vol", "rssi", "snr", "present", "muted"), b)); self.audio = not k & 4
            if k & 2: self.cmds.append((self.T, b[2], b[4], b[3], b[6]))
            if was.get("active") and not b[1]: self.cmds.append((self.T, "stop"))
            if k & 1: assert self.pending, "an answer to nothing"; self.pending = 0; self.answers.append((self.T, self.st))
            if self.phone and self.T >= self.phone[0][0] * 1000:
                c = self.phone.pop(0)[1]; assert not self.pending; self.pending = 1
                if "scan" in c: u.mem_write(p, struct.pack("<BBIHB", 3, self.st["mode"], *c["scan"]) + b"\xff" * 3); self.ret(1); return
                w = dict(self.want, **{x: self.st[x] for x in ("mode", "hz", "bfo") if self.st["active"]}); w.update(c); self.want = dict(w, active=1)
                u.mem_write(p, struct.pack("<BBIhBBBB", 1, w["mode"], w["hz"], w["bfo"], w["bw"], w["agc"], w["vol"], w["muted"]) if w["active"] else b"\2" + b"\xff" * 11); self.ret(1); return
            self.ret(0)
        elif n == "si_detect": self.ret(self.present)
        elif n == "si_refclk": self.ret(32760)
        elif n == "si_patch": assert self.chip == 2 and self.hard is None; self.T += 900; self.ret(self.patch)
        elif n == "si_io":
            c = bytes(u.mem_read(self.r(0), self.r(1) & 0xFF)); q = b"\x80"; rn = struct.unpack("<I", u.mem_read(u.reg_read(sc.UC_ARM_REG_SP), 4))[0]; self.T += .3
            if c[0] == 1: assert self.chip is None and self.fm is None and c[2] == 5; self.chip = {0x11: 1, 0x31: 2}[c[1]]; self.prop = {}; self.hard = None; self.T += 200; self.upT = self.T; self.deaf = True
            elif c[0] == 0x11: assert self.chip is not None; self.chip = self.hard = None
            else: assert self.chip is not None, ("a command to a chip that is off", c)
            if c[0] in (0x20, 0x40):
                assert (c[0] == 0x20) == (self.chip == 0) and len(c) == (4 if c[0] == 0x20 else 6 if self.chip == 2 else 5), c
                assert self.audio or self.muted
                f = (c[2] << 8 | c[3]) * (10000 if c[0] == 0x20 else 1000)
                if self.T - self.upT >= 500 and f != self.hard: self.deaf = False    # as the real chip: a tune in its first 0.5 s, then the same again, hears nothing
                if self.muted and not c[1]: self.tunes.append(f)
                if self.chip == 2: assert c[1] == (0x80 if self.is_usb(c) else 0x40) and c[5] == (f >= 1800000)
                self.hard = f; self.side = c[1]; self.done = self.T + 60
            elif c[0] == 0x12: self.prop[c[2] << 8 | c[3]] = c[4] << 8 | c[5]
            elif c[0] in (0x23, 0x43): assert (c[0] == 0x23) == (self.chip == 0); l = self.level(); q = bytes([0x80, 0, 0, 0, *l, 0, 0])
            elif c[0] == 0x14: q = bytes([0x81 if self.T >= self.done else 0x80])
            elif c[0] in (0x28, 0x48): assert (c[0] == 0x28) == (self.chip == 0) and c[2] <= (26 if self.chip == 0 else 36); self.agc = c[1:]
            else: assert c[0] in (0x01, 0x11, 0x80, 0x81), c
            if self.r(2): u.mem_write(self.r(2), bytes(q)[:rn])
            self.ret(1)
        else: super().on_stub(u, addr, size, data)
    def tuned_ok(self): return (self.fm * 100000 if self.fm else self.hard) == self.st["hz"]
    def is_usb(self, c): return c[1] == 0x80
    def true(self, mode, hz, bw, bfo=0):    # the chip itself is there, and the app says so
        s = self.st
        if mode == FM: return s["active"] and s["mode"] == FM and s["hz"] == hz == self.fm * 100000 and not self.muted and self.audio and self.chip is None and self.fmVol == s["vol"]
        ok = not self.deaf and s["active"] and s["mode"] == mode and s["hz"] == hz and s["bfo"] == bfo and not self.muted and self.audio and self.prop[0x4000] == s["vol"] and self.prop[0x0201] == 32760
        if mode < LSB: return ok and self.hard == hz and (mode == FM or self.prop[0x3102] == 0x100 | bw)
        d = self.prop[0x0100]; return ok and self.hard + (d - 65536 if d > 32767 else d) == hz + bfo and self.prop[0x0101] == 0x9010 | bw and self.side == (0x80 if mode == USB else 0x40)
    def go(self):
        self.run()
        assert self.returned or self.T >= self.t_end - 100, f"stopped at {self.T:.0f} ms"
        for l, t, rows in self.taken:
            if OUT: os.makedirs(OUT, exist_ok=True); sc.png(rows, os.path.join(OUT, f"sw-{l}.png"), scale=5)
        return self
    def rows(self, l): return next(r for n, t, r in self.taken if n == l)

e = SW(4, shots=[("am", 2)]).go()
check(len(e.cmds) == 1 and e.cmds[0][1:3] == (AM, 9650000) and e.true(AM, 9650000, 0) and e.st["vol"] == 63 and not e.st["muted"] and e.agc == b"\0\0", "opened on the radio: its own station, full volume, on the speaker")
gaps = sorted(b - a for a, b in zip(e.polls, e.polls[1:])); check(gaps[-1] < 120 and gaps[len(gaps) // 2] < 10, f"keys polled every {gaps[len(gaps) // 2]:.0f} ms, at worst {gaps[-1]:.0f} ms: the audio to the phone goes on")
e = SW(5, on=dict(mode=USB, hz=14_230_000, bfo=150, bw=2, vol=30, agc=11), shots=[("phone", 2.5)]).go(); check(not e.cmds and e.true(USB, 14_230_000, 2, 150) and e.st["vol"] == 30 and e.agc == b"\1\x0a" and e.answers[0][0] < 2300, f"opened by the phone: its station, answered after {e.answers[0][0] / 1000:.1f} s")
p = SW(5, on=dict(mode=AM, hz=6_070_000), phone=[(2, dict(hz=9_410_000))], shots=[("before", 1.8), ("after", 3)]).go(); q = SW(5, on=dict(mode=AM, hz=9_410_000), shots=[("same", 3)]).go()
check(not p.cmds and p.true(AM, 9_410_000, 0) and p.rows("before") != p.rows("after") and p.rows("after") == q.rows("same") and p.answers[1][0] < 2200, "the phone tunes: shown on the radio, answered at once")
e = SW(8, on=dict(mode=FM, hz=98_000_000), phone=[(2, dict(mode=AM, hz=6_070_000, bw=3)), (3, dict(mode=LSB, hz=7_050_400, bw=1)), (5, dict(mode=USB, bfo=-900, bw=255)), (6, dict(vol=7, muted=1, agc=0)), (7, dict(hz=7_050_300))]).go()
check(len(e.answers) == 6 and e.true(USB, 7_050_300, 1, -900) and e.st["vol"] == 7 and e.st["muted"] == 1 and not any(a["status"] for t, a in e.answers), "the phone goes through the modes: every request answered, the chip is where it says")
e = SW(4, on=dict(mode=AM, hz=6_070_000), phone=[(2, dict(hz=31_000_000))]).go(); check(e.answers[1][1]["status"] == 2 and e.true(AM, 6_070_000, 0), "out of range: refused, nothing changes")
e = SW(6, on=dict(mode=USB, hz=14_230_000), patch=0).go(); check(e.answers[0][1]["status"] == 4 and e.returned and e.chip is None, "the SSB patch does not load: said so, the chip off, the app ends")
e = SW(6, on=dict(mode=AM, hz=6_070_000), phone=[(2, dict(hz=9_410_000))], keys=[(4, "UP", .1)]).go(); check([c[1:3] for c in e.cmds] == [(AM, 9_405_000)] and e.true(AM, 9_405_000, 0), "a key steps on from the phone's station")
e = SW(6, on=dict(mode=USB, hz=14_230_000, bfo=150), keys=[(2, "UP", .1)]).go(); check(e.cmds[0][1:3] == (USB, 14_230_100) and e.true(USB, 14_230_100, 2), "SSB: from the phone's fine tuning")
e = SW(6, on=dict(mode=USB, hz=6_070_000), keys=[(2, "UP", 1.5)]).go(); check(8 <= len(e.cmds) <= 22, f"a held key repeats: {len(e.cmds)} steps in 1.5 s")
e = SW(6, on=dict(mode=AM, hz=6_070_000), keys=[(2, "MENU", .1), (4, "2", .1)], shots=[("patch", 2.6)]).go(); check([c[1] for c in e.cmds] == [LSB, LSB] and e.cmds[1][3] == (e.cmds[0][3] + 1) % 6 and e.true(LSB, 7_100_000, 3), "MENU: next mode; 2: next bandwidth")
e = SW(6, on=dict(mode=AM, hz=6_070_000), keys=[(2, "EXIT", .1)]).go(); check(e.returned and e.cmds[-1][1] == "stop" and e.chip is None, "EXIT: the receiver off, for the phone too")
e = SW(6, on=dict(mode=AM, hz=6_070_000), phone=[(2, dict(active=0))]).go(); check(e.returned and e.T < 3500 and e.chip is None and not e.answers[1][1]["active"], "the phone stops it: answered, the app ends")
e = SW(6, on=dict(mode=AM, hz=6_070_000, muted=1), shots=[("mute", 2)]).go(); check(e.st["muted"] == 1, "silent on the radio when the phone wants it so")
class Saver(SW):                            # the screen saver is on from the first second: get_key says so while no key is down
    def on_stub(self, u, addr, size, data):
        if self.stubs.get(addr) == "get_key" and self.T >= 1000: self.polls.append(self.T); self.tick(.4); self.ret(0xFD); return
        super().on_stub(u, addr, size, data)
e = Saver(8, on=dict(mode=AM, hz=6_070_000), phone=[(3, dict(active=0))]).go(); check(e.returned and e.T < 4500 and e.chip is None, "the phone stops it with the screen saver on: the app ends too")
e = SW(4, present=0).go(); check(e.returned and not e.cmds, "no Si4732: a message, then back")
# ---- F, then the digits: any of them; the keys BAND, A/B, V/M arrive as F and a digit too
def typed(s, t=2.5):
    k = []
    for c in s: k.append((t, c, .12)); t += .3
    return k
for mode, start, s, want in ((USB, 7_100_000, "F14200F", 14_200_000), (AM, 6_070_000, "F21500F", 21_500_000), (AM, 6_070_000, "F10000F", 10_000_000), (USB, 7_100_000, "F3573F", 3_573_000),
                             (AM, 6_070_000, "F9410F", 9_410_000), (AM, 6_070_000, "FF1500F", 1_500_000), (FM, 98_000_000, "F101700F", 101_700_000)):
    e = SW(8, on=dict(mode=mode, hz=start), keys=typed(s), shots=[("entry", 3.8)]).go(); check([c[1:3] for c in e.cmds] == [(mode, want)] and (e.fm * 100000 if e.fm else e.hard) == want, f"{s}: {want / 1000:.0f} kHz, nothing else changes")
for d in (.3, .003):
    e = SW(5, on=dict(mode=AM, hz=6_070_000), keys=[(2, "BAND", d)]).go(); check([c[1:3] for c in e.cmds] == [(AM, 7_200_000)], f"BAND ({d} s): the next band")
    e = SW(5, on=dict(mode=AM, hz=6_070_000), keys=[(2, "A/B", d)]).go(); check([c[1:4] for c in e.cmds] == [(AM, 6_070_000, 1)], f"A/B ({d} s): the bandwidth")
    e = SW(6, on=dict(mode=AM, hz=6_070_000), keys=[(2, "V/M", d)]).go(); check([c[1] for c in e.cmds] == [LSB], f"V/M ({d} s): the mode")
# ---- the search. UP is down in frequency here (nav_dir)
R = "DOWN"; L = "UP"
SWB = [(5_990_000, 48), (6_070_000, 40), (7_300_000, 55), (9_420_000, 38)]
def chip(e): return e.fm * 100000 if e.fm else e.hard
e = SW(9, on=dict(mode=AM, hz=5_950_000), stations=SWB, keys=[(1, R, .7)], shots=[("search", 1.9)]).go()
check(e.st["hz"] == 5_990_000 == chip(e) and e.tuned_ok() and not e.muted and e.audio, f"held: on to the next station, its middle, {len(e.tunes)} steps; heard again, on the phone too")
e = SW(14, on=dict(mode=AM, hz=6_070_000), stations=SWB, keys=[(1, R, .7)]).go(); check(e.st["hz"] == 7_300_000 and all(5_900_000 <= f <= 6_200_000 or 7_200_000 <= f <= 7_450_000 for f in e.tunes), "from a station, through the bands only")
e = SW(9, on=dict(mode=AM, hz=6_070_000), stations=SWB, keys=[(1, L, .7)]).go(); check(e.st["hz"] == 5_990_000, "the other way")
e = SW(14, on=dict(mode=FM, hz=98_000_000), stations=[(99_300_000, 45), (101_700_000, 50)], keys=[(1, R, .7)]).go(); check(e.st["hz"] == 99_300_000, "FM")
e = SW(9, on=dict(mode=AM, hz=9_600_000), stations=[(0, 0)], keys=[(1, R, .7), (3, "5", .1)]).go(); check(not e.muted and e.audio and 9_600_000 < e.st["hz"] <= 9_900_000 and chip(e) == e.st["hz"] and not any(c[1] != AM for c in e.cmds), "any key stops it where it is, and does nothing else")
e = SW(140, on=dict(mode=FM, hz=98_000_000), stations=[(0, 0)], keys=[(1, R, .7)]).go(); check(e.st["hz"] == 98_100_000 == chip(e) and e.tuned_ok() and not e.muted, "nothing there: back where it began, one step on by the press itself")
e = SW(9, on=dict(mode=AM, hz=9_600_000), stations=[(0, 0)], keys=[(1, R, .7)], phone=[(4, dict(hz=6_070_000))]).go(); check(e.st["hz"] == 6_070_000 == chip(e) and e.tuned_ok() and not e.muted and e.audio, "the phone tunes meanwhile: it has it")
e = SW(9, on=dict(mode=AM, hz=9_600_000), stations=[(0, 0)], keys=[(1, R, .7)], phone=[(4, dict(active=0))]).go(); check(e.returned, "the phone stops the receiver meanwhile: the app ends")
e = SW(5, on=dict(mode=AM, hz=5_950_000), stations=SWB, keys=[(1, R, .2)]).go(); check(not e.tunes and len(e.cmds) == 1, "a short press is one step, no search")
e = SW(5, on=dict(mode=USB, hz=14_230_000), stations=SWB, keys=[(2, R, 1.5)]).go(); check(not e.tunes and len(e.cmds) > 8, "SSB: held, it repeats as before")
# ---- FM: the BK1080
e = SW(6, on=dict(mode=FM, hz=88_300_000, vol=20), shots=[("fm", 3)]).go(); check(e.true(FM, 88_300_000, 0) and e.fmVol == 20 and e.st["rssi"] and not e.answers[0][1]["status"], "FM from the phone: the BK1080 plays, the Si4732 is off, volume and signal are its own")
e = SW(6, on=dict(mode=FM, hz=88_340_000), phone=[(2, dict(hz=70_000_000)), (3, dict(hz=80_000_000)), (4, dict(hz=108_000_000, muted=1))]).go(); check(e.fmLog[0] == 883 and e.fmLog[-3:] == [700, 800, 1080] and e.st["hz"] == 108_000_000 and e.st["muted"] == 1, "rounded to 100 kHz; all of 64 to 108 MHz")
e = SW(8, on=dict(mode=FM, hz=88_300_000), phone=[(2, dict(mode=AM, hz=6_070_000)), (4, dict(mode=FM, hz=99_000_000)), (6, dict(mode=AM, hz=7_300_000))]).go(); check(e.true(AM, 7_300_000, 0) and e.fm is None and len(e.answers) == 4, "back and forth between the two receivers")
e = SW(5, on=dict(mode=FM, hz=88_300_000), phone=[(2, dict(active=0))]).go(); check(e.returned and e.fm is None and e.chip is None, "the phone stops it: both off")
e = SW(6, on=dict(mode=FM, hz=88_300_000), keys=[(2, R, .1), (3, "STAR", .1), (4, R, .1)]).go(); check([c[2] for c in e.cmds] == [88_400_000, 89_000_000], "the steps: 0.1 and 1 MHz")
e = SW(4, cfg=struct.pack("<HHIIBBB", 9830, 6070, 7_100_000, 14_200_000, FM, 0x4A | 3, 0)+b"\xff").go(); check(e.fm == 983, "what an earlier version saved: its FM station, a step that exists")
# ---- the phone scans a band
e = SW(9, on=dict(mode=AM, hz=6_070_000), stations=SWB, phone=[(2, dict(scan=(5_900_000, 5, 30))), (6, dict(hz=9_420_000))]).go(); t, a = e.scans[0]
lv = [a[4 + 2 * i] for i in range(30)]; check(a[:4] == bytes([0, 3, 30, 0]) and len(a) == 64 and lv.index(max(lv)) == 18 and t < 5500, f"30 points in {t / 1000 - 2:.1f} s, the station where it is")
check(e.tunes[:30] == list(range(5_900_000, 6_050_000, 5000)) and e.true(AM, 9_420_000, 0) and len(e.answers) == 2, "then the station of before, and the phone tunes on")
e = SW(6, on=dict(mode=AM, hz=6_070_000), stations=SWB, phone=[(2, dict(scan=(29_990_000, 5, 30)))]).go(); check(e.scans[0][1][2] == 3 and e.true(AM, 6_070_000, 0), "it ends with the range")
e = SW(6, on=dict(mode=AM, hz=6_070_000), stations=SWB, keys=[(3, "5", .2)], phone=[(2, dict(scan=(5_900_000, 5, 30)))]).go(); check(3 < e.scans[0][1][2] < 30 and e.st["hz"] == 6_070_000, "a key stops it")
e = SW(5, on=dict(mode=FM, hz=98_000_000), stations=[(99_300_000, 45)], phone=[(2, dict(scan=(98_000_000, 100, 20)))]).go(); a = e.scans[0][1]; lv = list(a[4::2]); check(lv.index(max(lv)) == 13 and e.true(FM, 98_000_000, 0), "FM")
# ---- the offsets of the bands, as command 0x07EA leaves them in the assets
ap = os.path.join(HERE, "../siradio_assets.bin"); was = open(ap, "rb").read()
try:
    assert was[:4] == b"SICL"; open(ap, "wb").write(b"SICL" + struct.pack("<10h", 0, 0, 40, 0, -75, 0, 0, 0, 0, 3000) + was[24:])
    e = SW(5, on=dict(mode=USB, hz=14_230_000, bfo=100)).go(); check(e.prop[0x0100] == 25 and e.st["bfo"] == 100, "SSB offset of 12-15 MHz, not in what is told")
    e = SW(5, on=dict(mode=LSB, hz=7_100_000)).go(); check(e.prop[0x0100] == 40, "of 6-9 MHz")
    e = SW(5, on=dict(mode=USB, hz=30_000_000)).go(); check(e.prop[0x0100] == 0, "a wrong one counts as none, 30 MHz is in the last")
finally: open(ap, "wb").write(was)
sys.exit(bad > 0)
