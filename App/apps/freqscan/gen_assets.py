#!/usr/bin/env python3
# Freq Scan assets: texts and the firmware's CTCSS / DCS tables.
import os, re, sys
sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, ".."))
from app_assets import Assets

dcs_c = open(os.path.join(HERE, "..", "..", "dcs.c")).read()
def c_array(name):
    body = re.search(name + r"\[[^]]*\]\s*=\s*\{([^}]*)\}", dcs_c).group(1)
    return [int(v, 0) for v in re.findall(r"0[xX][0-9a-fA-F]+|\d+", body)]
ctcss, dcs_low = c_array("CTCSS_Options"), c_array("DCS_OptionsLow")
if len(ctcss) != 50 or len(dcs_low) != 104:
    sys.exit("App/dcs.c tables changed")

a = Assets("FREQSCAN")
a.table("T_TITLE", ["FREQ SCAN", "TONE SCAN"])
a.table("T_STATE", ["Search Freq", "Search Tone", "Scan Complete", "Scan Failed", "Not Saved"])
a.text("T_NOFREQ", "---.-----")
a.text("T_NOTONE", "Tone:---")
a.text("T_NONE", "Tone:None")
a.text("T_CTCSS", "CTCSS:")
a.text("T_DCS", "DCS:D")
a.text("T_SURE", "Save?")
a.text("T_SAVE", "Save:")
a.text("T_KEYS", "MENU SAVE   0 FREE CH   * AGAIN")
a.text("T_KEYS_SAVE", "MENU OK    EXIT BACK")
a.text("T_KEYS_MENU", "MENU USE THIS TONE   * AGAIN")
a.u16("CTCSS", ctcss)
a.u8("DCS_LOW", dcs_low)          # code = DCS_LOW[i] | 0x100 from index 64
a.const("CTCSS_COUNT", len(ctcss))
a.const("DCS_COUNT", len(dcs_low))
a.main()
