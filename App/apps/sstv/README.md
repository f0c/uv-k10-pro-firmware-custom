# SSTV: colour pictures, received and sent by the radio itself

Receives 14 modes, picked by the VIS, and keeps the pictures in colour in the
app pool; sends a stored picture, or the boot logo, in any of them: Robot 36
and 72, Martin M1 and M2, Scottie S1, S2 and DX, PD50, 90, 120, 160, 180, 240, 290.

## Picture containers

A picture lives in a container (`../k10_pic.h`): 128 KiB of the app pool, 320
columns by up to 256 lines, YCbCr 4:2:0, with mode, time and frequency. The
computer makes them once (or removes them); the space is the pool's again after that:

    tools/k10_pics.py PORT make --tx 3 --rx 3
    tools/k10_pics.py PORT put TX1 photo.jpg --title "Hello"
    tools/k10_pics.py PORT get all pictures/

`TX1`... are pictures to send, `RX1`... are filled by the radio: an empty one
first, then the oldest is overwritten. Without an RX container a picture is only
shown, not kept. Fewer than 16 lines are not kept.

## Keys

| Key | Action |
|---|---|
| MENU | Send the picture chosen (the boot logo if none), with the VFO's frequency and power |
| left / right | Previous / next stored picture |
| 1, F then 1 | Next / previous TX mode; saved |
| 2 | 1-bit / dithered on the screen; saved |
| 3 | Speaker; saved |
| 4 | Picture / information |
| 5 | The satellite passes taken along (as in Sat): MENU follows one, or leaves the one followed |
| EXIT | Stops a reception or transmission, then leaves the picture, then the app |

A pass that sends pictures and runs or begins within the hour is followed by itself: the
frequency goes with the Doppler between two lines, receive only. Sat is not needed for it, and
neither is a phone; while SSTV runs the phone gets no audio. Following a pass switches the
speaker on, and the frequency shown is the one tuned, Doppler included. A pass that cannot be
taken is said at the bottom: `PASS IS OVER`, `NO CLOCK SET`.

PTT is ignored. The long modes transmit for minutes (PD290 289 s): low power.

## How it works

- A picture whose start was not heard is taken up in the middle, in every mode but Robot 72:
  `leaf6.c` keeps the ends of the last 16 syncs; five of eight at the distance of a mode's lines, then
  six periods watched (in Robot 36 also which line is which), and it is kept, from the top of the
  picture. After EXIT nothing is taken up for 40 s.
  In Robot 36 the tone between the scans tells the lines apart all the way: after a fade that took
  one, red and blue are right again after six lines. The last 20 lines of a picture that was lost are
  noise and are left out.

- `sstv_app.c` is the receiver and stays in RAM; `leaf0.c` the screens, `leaf1.c`
  the transmitter, `leaf2.c` the start of the app and of a transmission, `leaf3.c` the
  keys, `leaf4.c` the list of passes, `leaf5.c` one of them taken, `leaf6.c` the start of a reception. One 4 KiB overlay.
- 9.6 kHz samples of PA4; the tone from the ratio of two smoothed products, no
  AGC. Every line is placed by its own sync, so a clock 8000 ppm off still works.
- The next 4 KiB are erased ahead, in the background (45 ms), while samples go on.
- `test/modes.py` holds the modes, `test/emu.py` runs the built app in Unicorn: all
  modes received (27 to 38 dB against the original), 12 dB of audio SNR, clock errors, and the
  tones sent (within 2 Hz, 1 ms). First picture from the ISS without a phone: 1 January 2027.
