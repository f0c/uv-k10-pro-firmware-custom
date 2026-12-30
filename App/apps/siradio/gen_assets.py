#!/usr/bin/env python3
"""SW Radio: the offsets of the bands, which the phone writes."""
import os, sys
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from app_assets import Assets
a = Assets("SIRADIO")
CAL_BANDS = 10          # 3 MHz each
a.prefix("T_CAL", b"SICL" + bytes(2 * CAL_BANDS))      # first: the phone writes it (0x07EA)
a.main()
