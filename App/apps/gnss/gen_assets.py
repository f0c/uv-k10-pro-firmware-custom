#!/usr/bin/env python3
# GNSS assets: the texts.
import math, os, sys
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from app_assets import Assets

a = Assets("GNSS")
a.text("T_TITLE", "GNSS")
a.table("T_SETTING", ["PAGE ONLY", "ALWAYS ON"])
a.table("T_FIX", ["NO DATA", "NO FIX", "2D FIX", "3D FIX"])
a.text("T_UTC", "UTC ")
a.text("T_LAT", "LAT ")
a.text("T_LON", "LON ")
a.text("T_ALT", "ALT ")
a.text("T_SAT", "M SAT ")
a.text("T_NMEA", "NMEA ")
a.text("T_HDOP", "HDOP ")
a.text("T_KMH", " km/h  ")
a.text("T_USED", "USED ")
a.text("T_VIEW", "/")
a.text("T_MAX", "  MAX ")
a.text("T_NONE", "NO SATELLITE LIST YET")
a.table("T_KEYS", ["* KEEP GNSS ON  </> PAGE", "* SWITCH GNSS OFF </> PAGE"])
# sin 0..90 degrees in steps of 5, x 127
a.u8("D_SIN", [round(127 * math.sin(math.radians(5 * i))) for i in range(19)])
a.main()
