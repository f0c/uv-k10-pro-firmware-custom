#!/usr/bin/env python3
"""NAV: texts, and the sine of 0 to 90 degrees in steps of 5, x 127."""
import math, os, sys
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from app_assets import Assets
a = Assets("NAV")
a.text("T_NAV", "NAV")
a.text("T_REC", "REC")
a.table("T_FIX", ["NO FIX", "GNSS"])
a.table("T_DIR", ["N", "NE", "E", "SE", "S", "SW", "W", "NW"])
a.text("T_NOWP", "No waypoints")
a.text("T_MARK", "MENU: mark this place")
a.text("T_NOPOS", "No position yet")
a.text("T_FULL", "FULL")
a.text("T_NEW", "New firmware needed")
a.u8("D_SIN", [round(127 * math.sin(math.radians(5 * i))) for i in range(19)])
a.main()
