#!/usr/bin/env python3
"""The built SW Radio in the screenshot emulator (../../app_screenshot.py): the firmware's receiver state is a
model of K10_PROTO_SiRemote (App/app/k10_proto.c), worked by the app's keys and by a phone, together.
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
class SW(sc.Emu):
    def __init__(self, seconds, keys=(), phone=(), on=None, shots=(), present=1, old=False, cfg=b"\xff" * 16, stations=()):
        self.present, self.old, self.phone = present, old, list(phone)
        self.st = dict(active=0, mode=1, bw=0, hz=9650000, bfo=0, agc=0, vol=20, muted=0); self.cmds, self.polls = [], []
        if on: self.st.update(on, active=1)
        self.stations, self.hard, self.muted, self.tunes, self.audio, self.noise = stations, None, 0, [], True, random.Random(3)
        super().__init__(os.path.join(HERE, ".."), os.path.join(ROOT, "build/K10/f4hwn.k10.elf"),
                         dict(shots=[(n, t * 1000.) for n, t in shots] or [("end", seconds * 1000.)], rssi=lambda *a: -95, cfg=cfg,
                              keys=[(t * 1000., sc.KEYS[k], d * 1000.) for t, k, d in keys]))
        self.t_end = seconds * 1000. + 50
    def tick(self, ms):
        self.T += ms
        while self.shots and self.T >= self.shots[0][1]:
            l, t = self.shots.pop(0); self.taken.append((l, t, [r[:] for r in self.lcd.rows()]))
        while self.phone and self.T >= self.phone[0][0] * 1000: self.st.update(self.phone.pop(0)[1]); self.hard = None
        if self.T >= self.t_end: self.u.emu_stop()
    def level(self):                         # a station every 5 kHz (FM 100 kHz) off its middle is 12 dB down
        if not self.stations: return 32, 14
        hz = self.hard or self.st["hz"]; w = 100e3 if self.st["mode"] == FM else 5e3; l = 8 + self.noise.randrange(4)
        for f, a in self.stations: l = max(l, a - 12 * abs(hz - f) / w)
        return int(l), max(0, int(l) - 12 + self.noise.randrange(3))
    def on_stub(self, u, addr, size, data):
        n = self.stubs.get(addr)
        if n == "get_key": self.polls.append(self.T)
        if n == "k10_aprs" and self.r(0) & 0xFF == 8:
            if self.old: self.ret(0); return
            p, k = self.r(1), self.r(2) & 0xFFFF; b = bytes(u.mem_read(p, k)); s = self.st
            if k: self.audio = b[0] != 3
            if k and b[0] in (3, 255): pass
            elif k and b[0] == 2: s["active"] = 0; self.cmds.append((self.T, "stop"))
            elif k:
                m, hz, bfo = b[1], *struct.unpack("<Ih", b[2:8]); assert k == 12 and m < 4 and (64e6 <= hz <= 108e6 if m == FM else 150000 <= hz <= 30e6), b
                if s["mode"] // 2 != m // 2 or not s["active"]: self.T += 900 if m > 1 else 200
                if s["hz"] != hz or s["mode"] != m: self.hard = None            # else it does not tune anew
                s.update(active=1, mode=m, hz=hz, bfo=bfo)
                if b[8] != 255: s["bw"] = b[8]
                for i, f in ((9, "agc"), (10, "vol"), (11, "muted")):
                    if b[i] != 255: s[f] = b[i]
                self.cmds.append((self.T, m, hz, s["bw"], b[9]))
            u.mem_write(p, struct.pack("<BBBBIhBBBBBB", 0, s["active"], s["mode"], s["bw"], s["hz"], s["bfo"], s["agc"], s["vol"], *self.level(), self.present, s["muted"])); self.ret(1)
        elif n == "si_io":                   # the search only: tune, mute, is it tuned
            c = bytes(u.mem_read(self.r(0), self.r(1) & 0xFF))
            if c[0] in (0x20, 0x40):
                assert self.muted and not self.audio, "a tune that is heard"; self.hard = (c[2] << 8 | c[3]) * (10000 if c[0] == 0x20 else 1000); self.done = self.T + 60; self.tunes.append(self.hard)
            elif c[0] == 0x12: assert c[2:5] == b"\x40\x01\0"; self.muted = c[5]
            else: assert c == b"\x14"; u.mem_write(self.r(2), bytes([0x81 if self.T >= self.done else 0x80]))
            self.ret(1)
        elif n == "si_patch": raise AssertionError("the app worked the chip itself")
        else: super().on_stub(u, addr, size, data)
    def go(self):
        self.run()
        for l, t, rows in self.taken:
            if OUT: os.makedirs(OUT, exist_ok=True); sc.png(rows, os.path.join(OUT, f"sw-{l}.png"), scale=5)
        return self
    def rows(self, l): return next(r for n, t, r in self.taken if n == l)

e = SW(4, shots=[("am", 2)]).go()
check(len(e.cmds) == 1 and e.cmds[0][1:3] == (AM, 9650000) and e.st["vol"] == 63 and not e.st["muted"], "opened on the radio: its own station, full volume, on the speaker")
gaps = sorted(b - a for a, b in zip(e.polls, e.polls[1:])); check(gaps[-1] < 120 and gaps[len(gaps) // 2] < 10, f"keys polled every {gaps[len(gaps) // 2]:.0f} ms, at worst {gaps[-1]:.0f} ms: the audio to the phone goes on")
e = SW(5, on=dict(mode=USB, hz=14_230_000, bfo=150, bw=2), shots=[("phone", 1.5)]).go(); check(not e.cmds and e.st["hz"] == 14_230_000, "opened by the phone: its station is left alone")
p = SW(5, on=dict(mode=AM, hz=6_070_000), phone=[(2, dict(hz=9_410_000))], shots=[("before", 1.8), ("after", 3)]).go(); q = SW(5, on=dict(mode=AM, hz=9_410_000), shots=[("same", 3)]).go()
check(not p.cmds and p.rows("before") != p.rows("after") and p.rows("after") == q.rows("same"), "the phone tunes: shown on the radio within a second")
e = SW(6, on=dict(mode=AM, hz=6_070_000), phone=[(2, dict(hz=9_410_000))], keys=[(4, "UP", .1)]).go(); check([c[1:3] for c in e.cmds] == [(AM, 9_405_000)] and e.cmds[0][4] == 255, "a key steps on from the phone's station, its volume and speaker left alone")
e = SW(6, on=dict(mode=USB, hz=14_230_000, bfo=150), keys=[(2, "UP", .1)]).go(); check(e.cmds[0][1:3] == (USB, 14_230_100), "SSB: from the phone's fine tuning")
e = SW(6, on=dict(mode=USB, hz=6_070_000), keys=[(2, "UP", 1.5)]).go(); check(8 <= len(e.cmds) <= 22, f"a held key repeats: {len(e.cmds)} steps in 1.5 s")
e = SW(6, on=dict(mode=AM, hz=6_070_000), keys=[(2, "MENU", .1), (4, "2", .1)]).go(); check([c[1] for c in e.cmds] == [LSB, LSB] and e.cmds[1][3] == (e.cmds[0][3] + 1) % 6, "MENU: next mode; 2: next bandwidth")
e = SW(6, on=dict(mode=AM, hz=6_070_000), keys=[(2, "EXIT", .1)]).go(); check(e.returned and e.cmds[-1][1] == "stop", "EXIT: the receiver off, for the phone too")
e = SW(6, on=dict(mode=AM, hz=6_070_000), phone=[(2, dict(active=0))]).go(); check(e.returned and e.T < 3500, "the phone stops it: the app ends")
e = SW(6, on=dict(mode=AM, hz=6_070_000, muted=1), shots=[("mute", 2)]).go(); check(e.st["muted"] == 1, "silent on the radio when the phone wants it so")
e = SW(4, old=True, shots=[("old", 1)]).go(); check(e.returned, "firmware before 1.3.6: a message, then back")
e = SW(4, present=0).go(); check(e.returned and not e.cmds, "no Si4732: the same")
# ---- the search. UP is down in frequency here (nav_dir)
R = "DOWN"; L = "UP"
SWB = [(5_990_000, 48), (6_070_000, 40), (7_300_000, 55), (9_420_000, 38)]
def chip(e): return e.hard or e.st["hz"]
e = SW(9, on=dict(mode=AM, hz=5_950_000), stations=SWB, keys=[(1, R, .7)], shots=[("search", 1.9)]).go()
check(e.st["hz"] == 5_990_000 == chip(e) and not e.muted and e.audio, f"held: on to the next station, its middle, {len(e.tunes)} steps; heard again, on the phone too")
e = SW(14, on=dict(mode=AM, hz=6_070_000), stations=SWB, keys=[(1, R, .7)]).go(); check(e.st["hz"] == 7_300_000 and all(5_900_000 <= f <= 6_200_000 or 7_200_000 <= f <= 7_450_000 for f in e.tunes), "from a station, through the bands only")
e = SW(9, on=dict(mode=AM, hz=6_070_000), stations=SWB, keys=[(1, L, .7)]).go(); check(e.st["hz"] == 5_990_000, "the other way")
e = SW(14, on=dict(mode=FM, hz=98_000_000), stations=[(99_300_000, 45), (101_700_000, 50)], keys=[(1, R, .7)]).go(); check(e.st["hz"] == 99_300_000, "FM")
e = SW(9, on=dict(mode=AM, hz=9_600_000), stations=[(0, 0)], keys=[(1, R, .7), (3, "5", .1)]).go(); check(not e.muted and e.audio and 9_600_000 < e.st["hz"] <= 9_900_000 and chip(e) == e.st["hz"] and not any(c[1] != AM for c in e.cmds), "any key stops it where it is, and does nothing else")
e = SW(140, on=dict(mode=FM, hz=98_000_000), stations=[(0, 0)], keys=[(1, R, .7)]).go(); check(e.st["hz"] == 98_100_000 == chip(e) and not e.muted, "nothing there: back where it began, one step on by the press itself")
e = SW(9, on=dict(mode=AM, hz=9_600_000), stations=[(0, 0)], keys=[(1, R, .7)], phone=[(4, dict(hz=6_070_000))]).go(); check(e.st["hz"] == 6_070_000 == chip(e) and not e.muted and e.audio, "the phone tunes meanwhile: it has it")
e = SW(9, on=dict(mode=AM, hz=9_600_000), stations=[(0, 0)], keys=[(1, R, .7)], phone=[(4, dict(active=0))]).go(); check(e.returned, "the phone stops the receiver meanwhile: the app ends")
e = SW(5, on=dict(mode=AM, hz=5_950_000), stations=SWB, keys=[(1, R, .2)]).go(); check(not e.tunes and len(e.cmds) == 1, "a short press is one step, no search")
e = SW(5, on=dict(mode=USB, hz=14_230_000), stations=SWB, keys=[(1, R, 1.5)]).go(); check(not e.tunes and len(e.cmds) > 8, "SSB: held, it repeats as before")
sys.exit(bad > 0)
