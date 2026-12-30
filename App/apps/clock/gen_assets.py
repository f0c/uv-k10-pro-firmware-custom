#!/usr/bin/env python3
# Clock assets: the texts.
import os, sys
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from app_assets import Assets

a = Assets("CLOCK")
a.text("T_TITLE", "CLOCK")
a.text("T_KEY", "MENU: SET")
a.text("T_SET", "SET TIME")
a.text("T_NONE", "NOT SET")
a.text("T_HELP", "MENU SAVE   EXIT QUIT")
a.text("T_BAD", "NO SUCH DATE")
a.table("T_DAY", ["SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"])
a.main()
