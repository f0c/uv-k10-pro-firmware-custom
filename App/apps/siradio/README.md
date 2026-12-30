# SW Radio

The UV-K10 Pro's Si4732 on its shortwave antenna: AM, LSB and USB; and FM with its BK1080, as in
the stock firmware: no antenna goes to the Si4732's FM input. A paged app
(root, and four leaves: screen, search, set-up, the chips). It works the chip itself;
the firmware only hands it what the phone wants (`APP_K10_SI`), and opens it for that. Without
this app there is no shortwave, from the phone neither.

| Key | Action |
|---|---|
| left / right | Tune one step. Held for half a second: search that way (AM, FM), any key stops it; repeat in SSB |
| `MENU`, `V/M` | Mode: FM, AM, LSB, USB |
| `*` | Step |
| `2`, `A/B` | Bandwidth (AM, SSB) |
| `0`, `BAND` | Next broadcast band |
| `F` then digits | Frequency in kHz (any first digit from 2.3 on), `F` or `MENU` to set it |
| `EXIT` | Quit |

The search tunes, waits until the chip reports the tune complete, and reads RSSI and SNR.
A station is a rise of 6 dB over the lowest sum of the two since the start, above
25 dBuV / 5 dB; it stops on the top of that rise, not on its
slope. AM goes through the 14 broadcast bands from 531 kHz to 26.1 MHz, on the 9 kHz grid
below 1800 kHz (10 kHz while the step is 10 kHz) and every 5 kHz above; FM every 100 kHz, where the BK1080 itself says that it is on a station.
The sound is off meanwhile. About 11 frequencies a second: all the AM bands take 100 s.

FM is tuned in steps of 100 kHz, from 64 to 108 MHz. The BK1080 has no RDS.

`test/emu.py` runs the built app against models of the two chips (stations with slopes, noise).
