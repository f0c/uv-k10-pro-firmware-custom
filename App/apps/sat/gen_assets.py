#!/usr/bin/env python3
# Sat assets: sine table and texts.   ./gen_assets.py sat_assets.bin sat_assets.h
import math, os, sys
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from app_assets import Assets
a = Assets("SAT")
a.text("T_NONE1", "NO PASS IN THE RADIO")
a.text("T_NONE2", "SEND IT WITH THE PHONE")
a.text("T_CLOCK", "SET THE CLOCK FIRST")
a.text("T_NOLIST", "NO PASSES TAKEN ALONG")
a.table("T_WHY", ["NOT IN PASS", "NOT TUNED", "NO UPLINK", "TX LOCKED", "BAT LOW", "VOLT HIGH"])     # PTT refused: talk()
a.main()
