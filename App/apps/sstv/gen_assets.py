#!/usr/bin/env python3
# SSTV read-only assets: the screen texts, icons, the mode names and one record
# per SSTV mode (test/modes.py record(), sstv.h mode_t).
#
#   ./gen_assets.py sstv_assets.bin sstv_assets.h
import os, sys
sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, os.path.join(HERE, "test"))
from app_assets import Assets
import modes

UI = [
    ("T_TITLE",  "SSTV"),
    ("T_WAIT",   "WAIT"),
    ("T_LOGO",   "Boot logo"),
    ("T_NOBOX",  "NO PICTURE SPACE: RX NOT KEPT"),
    ("T_DITHER", "DITHER"),
    ("T_1BIT",   "1-BIT"),
    ("T_HELP",   "MENU TX  </> PICTURE  4 VIEW"),
    ("T_HELP2",  "1 MODE  2 B/W  3 SPK  5 PASSES"),
]
# by ST_* (sstv.h); RX, OK and LOST follow the mode of the picture
STATUS = ["Listening", "", "received", "lost", "Picture sent", "TX denied", "TX aborted", "RX aborted"]

a = Assets("SSTV")
ui_size = 0
for name, s in UI:
    pad = -(len(s) + 1) % 4                 # keep every offset word-aligned
    a.text(name, s + "\0" * pad)
    ui_size += len(s) + 1 + pad
a.const("UI_SIZE", ui_size)                 # the UI block read by draw()
a.text("T_NOLIST", "NO PASSES TAKEN ALONG" + "\0" * 2)
a.table("T_ST", STATUS)
a.table("T_NAMES", [m[0] for m in modes.MODES], stride=12)
a.raw("MODES", b"".join(modes.record(i)[1] for i in range(len(modes.MODES))))
a.const("MODE_COUNT", len(modes.MODES))
a.const("MODE_SIZE", modes.SIZE)
a.const("MODE_RX", modes.RX_SIZE)
a.const("SEG_MAX", modes.SEG_MAX)
a.u8("BMP_F", [0x3e,0x7f,0x41,0x75,0x75,0x75,0x7d,0x7f,0x3e])
a.u8("BMP_SPK", [0x1c, 0x1c, 0x3e, 0x7f, 0x00, 0x22, 0x1c, 0x41, 0x22, 0x1c])
a.main()
