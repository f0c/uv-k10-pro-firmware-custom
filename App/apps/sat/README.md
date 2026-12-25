# Sat: working a satellite pass

The screen of the K1 APRS firmware: a sky plot (north up, east right; horizon, 30
and 60 degrees) with the track and the satellite, and around it name, mode, time to
AOS / LOS, signal, azimuth, elevation, distance, local time and both frequencies as
tuned, Doppler included.

It works with the satellite page of the phone apps as they are (Plus 1.2, Android): when
"Receive and record the pass" is switched on, the phone sends the pass (`../sat_pass.h`),
which the firmware keeps, and during the pass it tunes the radio: Doppler, transponder and
CTCSS. The audio goes to the phone at the same time, which records it and decodes SSTV; it
pauses while PTT is held. Without the phone Sat works out the Doppler from the distances in
the pass and the radio's clock (within 0.5 kHz at 437 MHz), without CTCSS.

Sat opens by itself a minute before AOS, or at once when the pass is armed later: once per
pass, with the radio on its main screen and not transmitting. EXIT leaves it.

From 30 s before AOS to 30 s after LOS the downlink is heard, squelch open. PTT talks on
the uplink, at the VFO's power and under its TX lock. It is refused outside a pass and
where there is no uplink. The app sends voice only, no pictures or data.

| Key | Action |
|---|---|
| PTT | Talk |
| 1 | Squelch on / off (off at the start) |
| 3 | Speaker on / off (the phone goes on receiving) |
| EXIT | Quit; the VFO is as before |

A computer can send a pass too, with the radio on its main screen:

    tools/k10_sat.py PORT set sats.json --lat .. --lon ..   # the next pass
    tools/k10_sat.py PORT demo                              # an invented pass, to try it

`test/emu.py` runs the built app on the firmware's drawing code; `tools/k10-sat-test/test.py`
checks the orbit and the tool, `tools/k10-sat-test/link.py` the way from the commands of
Plus 1.2 to the screen. On a radio only an invented pass was tried so far.
