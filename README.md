# uv-k10-pro-firmware-custom

F4HWN custom firmware for the **Quansheng UV-K10 Pro**, ported from
[armel/uv-k1-k5v3-firmware-custom](https://github.com/armel/uv-k1-k5v3-firmware-custom)
(v7.0, by [@muzkr](https://github.com/muzkr) and [@armel](https://github.com/armel)).
The port follows the upstream design: the radio runs F4HWN, and the optional
features are overlay apps loaded from external flash.

用于**泉盛 UV-K10 Pro** 的 F4HWN 自定义固件，从 armel 的
uv-k1-k5v3-firmware-custom（v7.0）移植而来，保持上游的做法：电台本体是 F4HWN，
APRS 等可选功能是外置 flash 里的小程序。

> [!WARNING]
> **Experimental.** This build has not been tested on a radio yet. Back up the
> external flash (calibration at 0x020000) before flashing, and keep the stock
> firmware at hand. Use it at your own risk.
>
> **实验版本，尚未上机实测。** 刷机前请先备份外置 flash（校准在 0x020000），并保留原厂固件。风险自负。

## Branches

`main` is the UV-K10 Pro port, on top of upstream v7.0 (armel's `main`).

## Transmit frequencies / 发射频率限制

> [!CAUTION]
> With the default F Lock setting (`DEFAULT`, "ALL 7 BANDS") this firmware
> **does not restrict transmission**: it transmits on any frequency the radio
> tunes, about 18 MHz to 1.3 GHz. That includes bands where you may not
> transmit (air band 108-137 MHz, marine, public-safety and other services)
> and frequencies the K10's transmitter was never designed or calibrated for,
> where it can radiate spurious signals or damage the power amplifier.
> The firmware does not know your licence or your local rules: **you alone are
> responsible for transmitting only where you are licensed.**
>
> Limit transmission with the hidden **F Lock** menu (hold PTT and side key 1
> while switching the radio on): `FCC HAM`, `CE HAM`, `GB HAM`,
> `137-174 / 400-430`, `137-174 / 400-438`, `PMR 446`, `DISABLE ALL`.
>
> 默认 F Lock 设置（`DEFAULT`，"ALL 7 BANDS"）下，本固件**不限制发射频率**：约 18 MHz 到
> 1.3 GHz 之间能调到的频率都能发射，包括航空、海事、公共安全等禁止发射的频段，以及 K10
> 发射电路没有设计和校准的频率（可能产生杂散发射或损坏功放）。固件无法判断你的执照和当地
> 法规，**只在你获准使用的频率上发射，责任完全由使用者承担。**请在隐藏的 **F Lock** 菜单
> （按住 PTT 和侧键 1 开机）里限制发射范围，例如 `CE HAM`、`137-174 / 400-438` 或 `DISABLE ALL`。

## Source only / 仅源码

No binary releases are published: build the firmware from source (see below).
本仓库只提供源码，不发布编译好的固件。

## UV-K10 Pro specifics

- **Board**: application at 0x08002000 (120 KiB; the K10 bootloader is 8 KiB),
  K10 pin map, 16 MHz crystal, 4x5 keypad plus 3 side keys, RGB LCD backlight,
  K10 TX path, stock calibration read from 0x020000, soft power switch.
- **APRS** through the upstream apps (APRS RX, APRS TX, Beacon, Digi, KISS TNC):
  on the K10 their receive audio comes from PB1 (ADC channel 9).
- **GNSS**: the built-in receiver, with a status page and a GPS on/off setting.
  Apps get its fix through the app API (`gps_position`); without a fix they get
  the position the phone sent over BLE.
- **Si4732**: the **SW Radio** app (FM / AM / LSB / USB on the SW antenna, SSB
  patch read from the stock data at external 0x0A0000). Broadcast FM on the
  BK1080 (main antenna) is the upstream FM app.
- **BLE**: the stock BLE module (transparent UART, service 0xFF12 / FFF2 / FFF3)
  carries the stock K10 protocol, as with the factory firmware.
- **Multiboot** as upstream 7.0 (hold MENU at power-on), on a K10 external-flash
  map that leaves the stock data untouched.

### Keys (main screen)

The digits keep the stock K10 meaning: short / long press.

| Key | Short | Long |
|---|---|---|
| 0 | FM radio (FM app) | |
| 1 | squelch 0-9 | frequency step |
| 2 | apps menu | dual watch on / off |
| 3 | RX modulation | VOX |
| 4 | frequency counter | talkaround |
| 5 | CTCSS / DCS scan | save channel |
| 6 | apps menu | |
| 7 | TX power | channel display mode |
| 8 | spectrum | |
| 9 | call channel | |
| # | frequency / channel entry | keypad lock |
| A/B, V/M, BAND | F+2, F+3, F+1 | |

Side key 3: beacon (short) / GPS (long) by default, both assignable in the menu
(`F3Shrt`, `F3Long`). The K10 settings (GPS, BLE, clock, time zone) are in the
`GPS/BLE` menu category.

### UVK10 BLE app compatibility

The [UVK10 BLE](https://github.com/f0c/uvk10ble) iPhone app was written for the
stock firmware; with this firmware the support is limited.

| Status | Function |
|---|---|
| works | time and position sync (0x02BC; the position also feeds the apps) |
| works | RSSI, battery, external-flash read |
| planned | VFO / dual-watch frequencies (the app reads the stock state at 0x013000 / 0x015000, which this firmware does not keep) |
| planned | BLE TNC (frames to and from the phone through the APRS / KISS TNC apps) |
| does not apply | channel and settings writing (the F4HWN layout differs from the stock one) |
| does not apply | resident transmission of the phone's AX.25 frames (0x02DD) |

### External flash map

| Address | Content |
|---|---|
| 0x000000-0x02FFFF | stock data (settings, calibration at 0x020000, APRS logs), untouched |
| 0x030000 | firmware slot 0 (backup, 128 KiB) |
| 0x050000-0x0AFFFF | stock data (Si4732 SSB patch at 0x0A0000), untouched |
| 0x0B0000 | config bank 1 |
| 0x0C0000 | config bank 0 (F4HWN logical 0x000000) |
| 0x0D0000 | calibration mirror, boot logo, RF log (logical 0x010000) |
| 0x0E0000 | K10 data (time zone, Si4732 reference clock) |
| 0x0F0000 | config bank 2 |
| 0x100000 | multiboot state A / B |
| 0x102000 | firmware slots 1-4 (128 KiB each) |
| 0x182000, 0x192000 | config banks 3, 4 |
| 0x1A2000 | 46 overlay app slots (8 KiB each) |
| 0x1FF000 | stock device info, untouched |

## Building

Docker, as upstream:

```bash
./compile-firmware.sh K10            # build/K10/f4hwn.k10.bin
APP_TARGET=k10 ./compile-app.sh All  # build/Apps-K10/*.app
```

Apps must be built with `APP_TARGET=k10`: the K10 app API adds the Si4732
calls, and the receive audio is on PB1.

## Flashing

The K10 bootloader is entered by holding PTT while switching the radio on. It
speaks the K5 bootloader protocol with command IDs offset by -0x258 and a
CRC-16 0x8408 checksum, so the UV-K1 / UV-K5 flashers (UV Studio, k5prog,
the web flashers) do not work with it. Use a K10-aware flasher.

The radio's power switch is a soft switch: the firmware itself resets into the
bootloader. If the radio no longer enters it, remove the battery and USB for
30 s, set the switch on, hold PTT, then insert the battery and plug in USB.

## Upstream documentation

Everything not listed above works as in F4HWN v7.0: see the
[upstream README](https://github.com/armel/uv-k1-k5v3-firmware-custom#readme)
for the menus, Fusion features, overlay apps, multiboot and the build options.

## Credits

Many thanks to various people:

* [Muzkr](https://github.com/muzkr)
* [Mrkusypl](https://github.com/mrkusypl)
* [Andrej](https://github.com/Tunas1337)
* [Egzumer](https://github.com/egzumer)
* [OneOfEleven](https://github.com/OneOfEleven)
* [DualTachyon](https://github.com/DualTachyon)
* [Mikhail](https://github.com/fagci)
* [Manuel](https://github.com/manujedi)
* @wagner
* @Lohtse Shar
* [@Matoz](https://github.com/spm81)
* @Davide
* @Ismo OH2FTG
* [OneOfEleven](https://github.com/OneOfEleven)
* @d1ced95
* and others I forget

## License

Copyright 2023 Dual Tachyon
https://github.com/DualTachyon

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.

The M5Stack companion apps in `tools/m5stack/` (Tab5 and Cardputer K1Viewer)
are not covered by this license: they are distributed under the GNU General
Public License version 3 or later. See the `LICENSE` file in each of their
folders.
