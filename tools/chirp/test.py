#!/usr/bin/env python3
"""The CHIRP driver k10-pro-ble.chirp.py inside CHIRP itself, with a radio made of a dict of bytes that
answers as the firmware does (App/app/uart.c, App/driver/eeprom_compat.c).
    python3 test.py CHIRP_SOURCE_DIRECTORY [a 4 MB flash backup]"""
import warnings; warnings.simplefilter("ignore")
import importlib.util, os, struct, sys, types
HERE = os.path.dirname(os.path.abspath(__file__)); sys.dont_write_bytecode = True; sys.path.insert(0, sys.argv[1])
wx = types.ModuleType("wx"); wx.OK, wx.CANCEL, wx.CANCEL_DEFAULT, wx.ICON_WARNING = 4, 16, 0, 0; wx.MessageBox = lambda *a, **k: wx.OK; sys.modules["wx"] = wx
from chirp import chirp_common, errors, memmap
spec = importlib.util.spec_from_file_location("k10drv", HERE + "/k10-pro-ble.chirp.py"); D = importlib.util.module_from_spec(spec); spec.loader.exec_module(D)
bad = 0
def check(ok, what):
    global bad; bad += not ok; print("ok  " if ok else "FAIL", what)
# the firmware's EEPROM view: logical address -> flash (inside a bank), a hole reads 0xFF and ignores writes
VIEW = [(0, 0x4000, 0), (0x4000, 0x8000, 0x4000), (0x8000, 0x880E, 0x8000), (0x880E, 0x886E, 0x880E), (0x9000, 0x90E9, 0x9000), (0xA000, 0xA178, 0xA000), (0xA18E, 0xA19C, 0xA18E), (0xB000, 0xB200, 0x10000)]
def at(a): return next((f + a - lo for lo, hi, f in VIEW if lo <= a < hi), None)
class Radio:
    """a serial port with the radio behind it"""
    def __init__(self, flash, mark=(0, 1)): self.f, self.mark, self.out, self.timeout, self.wrote, self.reset = bytearray(flash), bytes(mark), b"", 0, set(), False
    def read(self, n): r, self.out = self.out[:n], self.out[n:]; return r
    def write(self, b):
        assert b[:2] == b"\xab\xcd" and b[-2:] == b"\xdc\xba"; n = b[2]; p = D.xorarr(b[4:-2]); body, crc = p[:n], p[n:n + 2]; assert struct.unpack("<H", crc)[0] == D.calculate_crc16_xmodem(body)
        cmd = body[0] | body[1] << 8
        if cmd == 0x0514: r = b"\x15\x05\x24\x00" + b"F4HWN v8.0.0".ljust(16, b"\0") + b"\0\0" + self.mark + bytes(16)
        elif cmd == 0x051B:
            a, k = struct.unpack("<HB", body[4:7]); r = b"\x1c\x05" + struct.pack("<HHBB", k + 4, a, k, 0) + bytes(0xFF if at(a + i) is None else self.f[at(a + i)] for i in range(k))
        elif cmd == 0x051D:
            a, k = struct.unpack("<HB", body[4:7]); d = body[12:12 + k]; assert len(d) == k
            for i in range(k // 8 * 8):
                if at(a + i) is not None: self.f[at(a + i)] = d[i]; self.wrote.add(at(a + i))
            r = b"\x1e\x05\x02\x00" + struct.pack("<H", a)
        elif cmd == 0x05DD: self.reset = True; return len(b)
        else: raise AssertionError(hex(cmd))
        self.out += b"\xab\xcd" + bytes([len(r), 0]) + D.xorarr(r) + b"\0\0\xdc\xba"; return len(b)
def fresh():
    if len(sys.argv) > 2: return open(sys.argv[2], "rb").read()[0xC0000:0xE0000]
    f = bytearray(b"\xff" * 0x20000); f[0:16] = struct.pack("<II", 14550000, 0) + bytes([0, 0, 0, 0, 0x04, 0, 4, 0]); f[0x4000:0x4010] = b"TEST".ljust(16, b"\0"); f[0x8000:0x8002] = b"\x02\x01"
    f[0xA150:0xA160] = bytes([0, 0, 0, 0, 0, 1, 1, 4, 28, 29, 0x81, 0, 0, 0x2A & 0xDF, 0, 0]); f[0xA0A8:0xA0B0] = bytes([1, 3, 26, 6, 27, 14, 0, 3]); return bytes(f)
FLASH = bytearray(fresh()); FLASH[0xA158:0xA15A] = b"\x1c\x1d"; FLASH[0xA0A9:0xA0AD] = bytes([3, 26, 6, 27])
def open_radio(port): r = D.UVK10ProRadioBLE(port); r.status_fn = lambda s: None; return r
def leaves(g):
    for e in g:
        if hasattr(e, "value") and not isinstance(e, D.RadioSettingGroup) or type(e).__name__ == "RadioSetting": yield e
        else: yield from leaves(e)
for mark, who in (((2, 2), "the author's UV-K10 Pro firmware"), ((0, 0), "a UV-K1, or K10 Pro BLE 1.x")):
    p = Radio(FLASH, mark)
    try: open_radio(p).sync_in(); ok = False
    except errors.RadioError: ok = True
    check(ok and not p.wrote, "refused before any read: " + who)
p = Radio(FLASH); r = open_radio(p); r.sync_in(); check(len(r.get_mmap()) >= D.MEM_SIZE, "downloaded")
s = r.get_settings(); names = {e.get_name(): e for e in leaves(s)}
val = lambda n: str(names[n].value)
check(val("key3_shortpress_action") == "APRS (send a beacon)" and val("key3_longpress_action") == "APRS LOG" and val("key1_longpress_action") == "GNSS" and val("key2_longpress_action") == "BLE", "the key actions of this port are shown")
check(not {"rgb_red", "gps_timezone", "keypad_map", "Battery_type", "set_pwr", "int_350en", "battery_text", "aprs_rx"} & set(names), "nothing this port does not have")
r.set_settings(s); r.sync_out(); check(p.reset, "uploaded, the radio restarts")
diff = [a for a in range(0x20000) if p.f[a] != FLASH[a]]; print("     bytes changed by an upload of the settings as they are:", [hex(a) for a in diff][:40])
keep = [0xA158, 0xA159, 0xA15A, 0xA15D] + list(range(0xA0A8, 0xA0AD)); check(not set(diff) & set(keep), "side keys, GNSS and BLE stay")
check(not any(a >= 0x10000 for a in p.wrote), "the calibration is not written")
def change(**kw):
    p = Radio(FLASH); r = open_radio(p); r.sync_in(); s = r.get_settings()
    for e in leaves(s):
        if e.get_name() in kw: e.value = kw[e.get_name()]
    r.set_settings(s); r.sync_out(); return p.f
f = change(my_call="q0test", gps_enabled=True, ble_enabled=False, aprs_ack=True, aprs_bcn=True, rf_log=True, key3_shortpress_action="SPECTRUM")
check(f[0xA190:0xA19A] == b"Q0TEST\0\0\0\0", "MyCall"); check(not f[0xA15D] & 0x20 and not f[0xA15A] & 0x80 and (f[0xA15A] ^ FLASH[0xA15A]) & 0x7F == 0, "GNSS on, BLE off, the lock mode kept")
check(f[0xA18E:0xA190] == b"\x0e\xa8" and f[0xA158] == 25, "AprsAk, AprsBn, RfLog, side key 3")
f = change(gps_enabled=False, ble_enabled=True); check(f[0xA15D] & 0x20 and f[0xA15A] & 0x80, "GNSS off, BLE on")
p = Radio(FLASH); r = open_radio(p); r.sync_in(); m = chirp_common.Memory(); m.number = 900; m.freq = 144640000; m.name = "APRS"; m.duplex = ""; m.mode = "FM"; m.power = D.K10_POWER_LEVELS[1]; m.tuning_step = 12.5
r.set_memory(m); r.sync_out(); c = 899 * 16
check(struct.unpack("<I", p.f[c:c + 4])[0] == 14464000 and p.f[c + 12] >> 2 & 7 == 1 and p.f[0x4000 + c:0x4004 + c] == b"APRS", "a channel, at LOW 1")
for t, want in (("福州中继1", "福州中继1"), ("中文中文中文", "中文中文中"), ("Köln DB0XX", "Köln DB0XX"), ("ABCDEFGHIJKL", "ABCDEFGHIJ"), ("ABCDEFGHIJ中", "ABCDEFGHIJ"), ("Ko\u0308ln", "Köln"), ("", "")):
    m.name = t; r.set_memory(m); raw = bytes(r._memobj.channelname[899].get_raw()); check(r.get_memory(900).name == want == r.filter_name(t) and len(raw) == 16 and raw[15] == 0 and not any("character" in str(x) for x in r.validate_memory(m)), f"channel name {t!r}: {want!r}")
m.name = "APRS"; r.set_memory(m)
n = r.get_memory(900); check(n.freq == 144640000 and n.name.strip() == "APRS" and str(n.power) == str(D.K10_POWER_LEVELS[1]), "read back")
got = sum(not r.get_memory(k).empty for k in range(1, 200)); print("     channels in the first 199:", got)
sys.exit(bad > 0)
