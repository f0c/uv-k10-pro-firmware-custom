# APRS Log (UV-K10 Pro)

The radio's APRS log shown on the APRS RX screen. The K10 firmware decodes
APRS on the main screen while squelch is open and keeps the frames received
and sent (APRS TX, APRS RX) in its log: 240 records at 0x0E1000 in external
flash. This app reads them through the K10 API (`APP_K10_APRS_LOG_COUNT`,
`APP_K10_APRS_LOG_GET`) and draws them with APRS RX's code, without its
decoder.

## Ways in

| From | Behaviour |
|---|---|
| Side-key action **APRS log** | The log, newest record first, until EXIT |
| Apps menu | The same |

The popup of a frame received on the main screen is drawn by the firmware itself
(from 1.3.3; before, the firmware launched this app for it).

## Screen

As APRS RX: the source in bold on line 0, under it `>DEST,DIGI*,...` and the
info field (Mic-E and uncompressed positions decoded, anything else as text),
the frequency, the APRS symbol. On line 0 at the right: `3/120` (record shown /
records, 1 = newest) and `RX` or `TX`. Bottom row: local date and time of the
record (blank when the radio had no clock then). The status bar shows `EMPTY`
with an empty log, and the up / down marks when rows or another record are
hidden above / below.

## Keys

| Key | Action |
|---|---|
| UP/DOWN (held) | Scroll the record |
| UP/DOWN (pressed again at the first / last row) | The newer / older record |
| * | Normal / compact view (saved) |
| MENU | Open the position shown in GeoNav |
| EXIT | Quit |
| PTT | Quit; the radio then transmits as usual |

Needs the K10 firmware (API size >= 428); on another radio the app returns at once.
