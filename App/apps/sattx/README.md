# Sat Sim / Sat Set: satellite downlink simulator

The radio plays a LEO satellite: **Sat Sim** runs a pass during which the TX
frequency follows the Doppler curve of a circular orbit, while it sends APRS frames (the
APRS TX profile, `!` position) with a pause after each transmission. It sends no SSTV
since 1.2.3: that is in the SSTV app. The app was called Sat up to 1.3.5; that name is
now the pass screen (`../sat`). It is not part of the releases since 1.3.6: build it with
`APP_TARGET=k10 ./compile-app.sh sattx satset`.
**Sat Set** edits the settings (in Sat Sim's assets, through the configuration
proxy, like APRS Edit / APRS TX).

## Sat Set

| Row | Values |
|---|---|
| Freq | downlink centre: 8 digits (`14580000` = 145.80000 MHz), F = TX VFO |
| Pause | 5 10 20 30 60 90 120 s after each transmission |
| Max El | 5..90° |
| Orbit | 400 420 500 550 600 700 800 850 km |
| Speed | x1 x2 x5 x10 (pass time and Doppler rate) |
| Power | USER LOW1..LOW5 MID HIGH (API level 4 `tx_power`) |
| Level | tone level 10..127 (default 66) |

UP/DOWN row, MENU next value, `*` previous, EXIT saves (back to Sat Sim if it
was opened from there with key 0). Defaults: 145.800,
El 60, 420 km, x1, 30 s, LOW1, 66.

## Sat Sim

MENU/PTT start or stop a pass, EXIT stops the pass / the picture / quits, 0
opens Sat Set. The screen shows El now / max, T+ elapsed, Doppler, time to LOS
and the current TX frequency (centre + Doppler). The pass starts at AOS (El 0)
and the first transmission starts at once. The VFO must be in the same band
as the set frequency (both below or both above 280 MHz: the TX path filters
follow the VFO), else `VFO BAND?`.

Retuning: REG_38/39 then a toggle of REG_30 bit 15 (VCO calibration), as the
K1 APRS firmware's satellite retune (r57, verified in RX). It happens at key-up.

Geometry (`satgeo.py`, `test/doppler_model.py`, integer model = C code, checked
against floating point: worst 31 Hz Doppler error, El within 1°, 2.5° near the
zenith): cos γ = cos λ0 cos φ, ρ² = (r−R)² + 2rR(1−cos γ),
ρ'/c = rRω cos λ0 sin φ/(ρc), TX = f0(1−ρ'/c). cos λ0 and φmax per (orbit,
max El) are asset tables. Earth rotation ignored. ISS at 145.800 MHz: ±3.5 kHz,
pass 10.4 min at El 90.

Needs `cfgproxy` and `sysinfo` (flash reads), and APRS TX installed for APRS
content. 