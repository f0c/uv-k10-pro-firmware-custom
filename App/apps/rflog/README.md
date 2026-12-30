# RF Log

What the radio received and sent: one row per reception or transmission, newest
first. Each row has its number (1 = the newest), the channel name or the
frequency (bold for a transmission), `RX` or `TX` and a detail.

The **RF LOG** side-key action opens it (shortcut `rflog`).

The firmware logs while `RfLog` (Radio menu) is `ON`; it is `OFF` by default.
The app shows the log and can clear it whatever that setting; `OFF` in its
status bar says nothing new is being logged. While an app runs,
nothing it receives is logged. What it sends is (on the UV-K10 Pro from firmware 2.0.0x29 on),
APRS beacons from the phone too: transmissions within 5 s on one frequency as one, written when
the app ends or sends again later.

| Key | Action |
| --- | --- |
| left / right | scroll one row (held: repeat) |
| `F` then left / right | first / last row |
| `*` | detail: time, date, duration, S meter (RX) or power (TX), dBm |
| `MENU` | filter: ALL, RX, TX (the status bar shows it) |
| long `MENU`, twice | clear the log (`CLEAR LOG` / `SURE?`), any other key cancels |
| `EXIT` | quit |

On the UV-K10 Pro the firmware (`App/app/k10_rflog.c`) only writes the records, 1024 x 32 B
at 0x018000 (0x0D8000 of the flash), the oldest overwritten first; it asks every 0.1 s
whether the radio receives or sends. The app reads the ring itself, and asks the firmware
only to erase it (`APP_K10_RFLOG`). It needs firmware 2.0.0x19 or later. Records of the
firmware before (upstream's `rxtx_log.c`) stay readable: they have no time, and a
horizontal line is a power-on. A channel name is shown when the settings in use are those
the record was made with.

`test/emu.py` runs the built app on such rings, `tools/k10-rflog-test/test.py` the
firmware's part.
