# uv-k10-pro-firmware-custom

F4HWN custom firmware for the **Quansheng UV-K10 Pro**, ported from
[armel/uv-k1-k5v3-firmware-custom](https://github.com/armel/uv-k1-k5v3-firmware-custom)
(v8.0, by [@muzkr](https://github.com/muzkr) and [@armel](https://github.com/armel)).
The port follows the upstream design: the radio runs F4HWN, and the optional
features are overlay apps loaded from external flash.

用于**泉盛 UV-K10 Pro** 的 F4HWN 自定义固件，从 armel 的
uv-k1-k5v3-firmware-custom（v8.0）移植而来，保持上游的做法：电台本体是 F4HWN，
APRS 等可选功能是外置 flash 里的小程序。

> [!WARNING]
> **Version 2.0.1. Coming from 1.x: back up the whole external flash first, and install all the apps again:** they are
> stored in a new way, and those of 1.x are not started. Channels, settings and calibration stay
> where they are. Then check your callsign in the menu `MyCall`.
> Install it with the [web flasher](https://f0c.github.io/uv-k10-pro-flasher/): [steps, and going back to 1.x](#flash-it--刷机).
> What is new, and what has not been tried on a radio yet: [2.0.1](release-notes/v2.0.1.md), [2.0.0](release-notes/v2.0.0.md).
>
> **Coming from 2.0.0:** flash the firmware, then install **Sat** and **SSTV** again; the other apps are unchanged.
>
> Keep the stock firmware at hand. Use it at your own risk.
>
> **2.0.1 版。从 1.x 升级：请先备份整片外置 Flash，装完后所有小程序要重装一遍**：小程序换了存放方式，1.x 的不会启动。
> 信道、设置和校准都保留在原处。装完请在菜单 `MyCall` 里核对呼号。
> 用[刷机网页](https://f0c.github.io/uv-k10-pro-flasher/)安装，[步骤和退回 1.x 的方法](#flash-it--刷机)；新内容和还没上机试过的部分见更新说明 [2.0.1](release-notes/v2.0.1.md)、[2.0.0](release-notes/v2.0.0.md)。
>
> **从 2.0.0 升级：** 刷好固件后，重新安装 **Sat** 和 **SSTV**，其余小程序没有变。
>
> 请保留原厂固件。风险自负。

## User Manual / 使用说明 (2.0)

**[https://f0c.github.io/uv-k10-pro-firmware-custom/docs/](https://f0c.github.io/uv-k10-pro-firmware-custom/docs/)**
(English / 简体中文 / 繁體中文 / 日本語)

Flashing and recovery, keys, all menus, how to use the apps, step by step without a phone too (satellite passes with
Sat, pictures from satellites with SSTV, tracks, APRS), and a searchable list of the apps. The phone app has
[its own guide](https://f0c.github.io/uvk10bleplus/guide.html).

刷机与救砖、按键、全部菜单、小程序怎么用（包括不带手机的步骤：用 Sat 收听卫星、用 SSTV 收卫星图片、轨迹、APRS），
以及可搜索的小程序目录。手机 App 有[单独的使用说明](https://f0c.github.io/uvk10bleplus/guide.html)。

## Companion iOS App / 配套 iOS 蓝牙应用 — BLE Asst Plus for UV-K10 Pro

<table>
  <tr>
    <td width="96" align="center">
      <img src="docs/images/app/icon.png" width="76" alt="BLE Asst Plus for UV-K10 Pro" />
    </td>
    <td>
      <strong>BLE Asst Plus for UV-K10 Pro</strong> (Home Screen: <em>K10 BLE Plus</em>)<br />
      iPhone · iOS 16.0+ · Free / 免费<br /><br />
      <a href="https://apps.apple.com/app/ble-asst-plus-for-uv-k10-pro/id6846593900"><strong>Download on the App Store / 前往 App Store 下载 &rarr;</strong></a><br />
      <a href="https://f0c.github.io/uvk10bleplus/">App Website / 官网</a> ·
      <a href="https://f0c.github.io/uvk10bleplus/guide.html">User Guide / 使用说明</a> ·
      <a href="https://github.com/f0c/uvk10bleplus">Support Repo / 支持仓库</a>
    </td>
    <td width="150" align="center">
      <a href="https://apps.apple.com/app/ble-asst-plus-for-uv-k10-pro/id6846593900">
        <img src="docs/images/app/appstore-qr.png" width="128" alt="App Store QR Code" />
      </a><br />
      <sub>Scan for App Store / 扫码下载</sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="docs/images/app/app-banner.jpg" alt="BLE Asst Plus for UV-K10 Pro Showcase" width="100%" />
</p>

Bluetooth companion app built for this custom firmware: stream receive audio to iPhone (including background playback), auto-record every reception, decode SSTV pictures live, view APRS-IS & RF stations on one map (with optional RX iGate), track amateur satellites with AR sky view & live Doppler tuning, and manage 1,024 channels, live radio settings, and calibration backups.

专为本定制固件打造的 iOS 蓝牙配套应用：支持蓝牙实时收听电台音频（支持后台播放）、自动保存每次接收录音、实时解码 SSTV 图片、APRS-IS 与电台接收台站同屏地图显示（可选 RX iGate）、业余卫星 AR 寻星与实时多普勒自动调频，以及 1,024 频道写频、免重启即时改设置与出厂校准备份。

<table>
  <tr>
    <td><img src="docs/images/app/promo1-sstv.jpg" alt="Live SSTV decoding" width="150" /></td>
    <td><img src="docs/images/app/promo2-shortwave.jpg" alt="Shortwave remote control" width="150" /></td>
    <td><img src="docs/images/app/promo3-aprs.jpg" alt="APRS map & stations" width="150" /></td>
    <td><img src="docs/images/app/promo4-pass.jpg" alt="Satellite pass tracking" width="150" /></td>
    <td><img src="docs/images/app/promo5-radio.jpg" alt="Radio control & settings" width="150" /></td>
  </tr>
</table>

<sub>Independent app, not affiliated with the radio's manufacturer. Map &amp; satellite predictions also work without a radio.</sub>

## Branches

`main` is the UV-K10 Pro port, on top of upstream v8.0 (armel's `main`).

## Transmit frequencies / 发射频率限制

> [!CAUTION]
> **You must comply with the radio regulations of your country, and you alone
> are responsible for how you use this firmware and for every transmission you
> make.** Transmit only on frequencies, with the power and the modes your
> licence allows. The authors accept no liability for any use of it.
>
> By default (F Lock `DEFAULT`) this firmware transmits only in
> **144-148 MHz and 430-440 MHz**, the 2 m and 70 cm amateur bands. These
> are not allowed everywhere either: check your own licence and band plan.
>
> The hidden **F Lock** menu (hold PTT and side key 1 while switching the
> radio on) can narrow it (`CE HAM` 144-146 / 430-440, `DISABLE ALL`) or widen
> it (`FCC HAM`, `GB HAM`, `137-174 / 400-430`, `137-174 / 400-438`, `PMR 446`,
> `UNLOCK ALL`). The air band, 108-137 MHz, stays blocked with every setting. A
> wider setting can transmit where you may not (marine, public-safety and other
> services) and on frequencies the K10's
> transmitter is not calibrated for, where it can radiate spurious signals or
> damage the power amplifier. Choosing it is your decision and your
> responsibility.
>
> **使用者必须遵守所在国家或地区的无线电管理法规，并对自己使用本固件的行为和每一次发射承担全部责任。**
> 只在执照允许的频率、功率和方式下发射，作者不对任何使用后果负责。
>
> 默认（F Lock 为 `DEFAULT`）只允许在 **144–148 MHz 和 430–440 MHz**（2 米和 70 厘米业余波段）
> 发射。这两个波段也不是所有地方都能用，请核对你的执照和当地频率规划。隐藏的 **F Lock** 菜单
> （按住 PTT 和侧键 1 开机）可以收窄（`CE HAM`、`DISABLE ALL`）或放宽（`FCC HAM`、`UNLOCK ALL`
> 等）。航空波段 108–137 MHz 无论怎么设都禁止发射。放宽后仍可能在海事、公共安全等禁止发射的频率上发射，也可能在 K10 发射电路未校准的
> 频率上产生杂散或损坏功放，是否放宽由你决定，后果由你负责。

## Flash it / 刷机

**Web flasher / 刷机网页: [https://f0c.github.io/uv-k10-pro-flasher/](https://f0c.github.io/uv-k10-pro-flasher/)**

In Chrome, Edge or Opera on a computer, over USB. **Choose the version on top of the page**: the whole page then works
for that one, and writes nothing to a radio that runs the other.
用电脑上的 Chrome、Edge 或 Opera，经 USB 安装。**在页面顶部选版本**，整页就按那一代固件工作；电台装的是另一代时不会写入。

| Version / 版本 | |
|---|---|
| **2.0 (current / 当前)** | the latest 2.x and its apps / 最新 2.x 固件和小程序 |
| 1.3.8 (older / 历史版本) | the last 1.x and its apps, to stay there or go back / 1.x 最后一版和它的小程序，可留用或退回 |

**To 2.0 / 安装 2.0**

1. Coming from 1.x, make a full backup first: tab **Backup & Restore**, about 30 minutes, radio switched on normally.
   从 1.x 升级，先在**备份与恢复**页做一次整片备份（约 30 分钟，电台正常开机）。
2. Switch the radio off, hold **PTT** and switch it on. Tab **Flash FW**: **Install latest firmware**.
   关机，按住 **PTT** 开机，在**烧录固件**页点**安装最新固件**。
3. Switch it off and on. Tab **Apps**: tick what you want, **Download & install selected**. All apps of 1.x have to be replaced.
   关机再正常开机，在**小程序**页勾选并安装。1.x 的小程序要全部换成 2.0 版。

**Back to 1.x / 退回 1.x**: choose 1.3.8 on top, flash it, then install its apps on the same page (or restore the full
backup made before). / 顶部选 1.3.8 并刷入，再在同一页装它的小程序（或恢复升级前的整片备份）。

## Releases / 发布

Every version tag `v<version>` is built and published by GitHub: firmware, apps, the Android app and the CHIRP driver are on the
[releases page](https://github.com/f0c/uv-k10-pro-firmware-custom/releases), older versions too.
每个版本标签 `v<版本>` 都由 GitHub 编译并发布，固件、小程序、安卓客户端和 CHIRP 脚本都在
[发布页](https://github.com/f0c/uv-k10-pro-firmware-custom/releases)，历史版本也在那里。

## UV-K10 Pro specifics

- **Board**: application at 0x08002000 (120 KiB; the K10 bootloader is 8 KiB),
  K10 pin map, 16 MHz crystal, 4x5 keypad plus 3 side keys, RGB LCD backlight,
  K10 TX path, stock calibration read from 0x020000, soft power switch.
- **APRS RX, resident**: on the standby screen the receive audio (PB1, ADC
  channel 9, 13.2 kHz) goes through an AFSK 1200 demodulator; the last
  stations show on the main screen and every frame is kept in a 240-entry log
  (stock record format). Each frame received on the main screen pops up at once
  (source, distance, position, text) for 6 s; left / right turn its pages (the rest of a
  long text, then path, time and signal), any other key closes it; the next frame takes
  its place unless its pages are being read, and reception and the phone's audio go on under it. The
  **APRS Log** app (K10 only) shows the log on the APRS RX screen, from the
  side key.
- **APRS** is upstream's app in one piece: receive, beacon, messages with ACK, the station and
  a fill-in digipeater (A/B: next screen, BAND: the station, V/M: digipeater). It receives with the
  firmware's demodulator (frames up to 160 bytes) and shows the received part of the same log;
  what it sends goes in there too. While it receives, no audio goes to the phone.
- **RF log** (menu `RfLog`, off by default): time, frequency, channel, duration and signal or power
  of what was received and sent, the last thousand or so, shown by the **RF Log** app.
- **Automatic APRS ACK** (menu `AprsAk`) **and background beacon** (menu `AprsBn`), both off by
  default: a message addressed to your callsign and SSID that carries an identifier is answered
  `ackNNNNN`, also when an iGate relayed it from the Internet; the beacon goes out at the interval
  set on the APRS TX screen. **The radio then transmits by itself**: only from the main screen or the
  app, on an FM channel where transmitting is allowed, once the squelch has been closed for
  300 ms; an ACK only on a simplex channel and once per message in 30 s. They need `MyCall`, the
  app APRS and a squelch level above 0.
- **APRS from the phone** (menu `AprsPh`, off by default): messages, beacons and objects written in
  the phone app (0x02DD) go out through the app **APRS**, on the main channel's frequency, once the
  squelch has been closed for 300 ms; given up after 30 s. Only frames with the callsign of `MyCall`,
  from the main screen or with the app APRS open. The switch is in the radio's menu alone.
- **One callsign**: every app that sends one reads the menu `MyCall`; the app APRS
  edits that one. The computer and the phone read and write it, the APRS station
  and the CW Mem messages with command 0x07EA (`tools/k10_appcfg.py`).
- **Beacon by key**: side key 3 sends one without opening the app. The position comes from
  the GNSS fix, else from the phone, else it is the one of the station data; sent frames
  go into the same log. The other upstream apps (Beacon, KISS TNC) take
  their receive audio from PB1 as well; apps that read the PTT pin use PC13,
  EPIRB 406 and Scan 406 are not in this fork (their alarm drives a flashlight
  the K10 does not have), and the BEAM bridge (beam_get, vfo_stage) is built
  in for Sig Finder, Tone Call and Beam.
- **GNSS**: the built-in receiver, with a GPS on/off setting and the **GNSS** app (`#`
  then side key 3): the receiver is on while the app is open, `*` changes the setting.
  Left / right turn its pages: fix (2D / 3D), time, position, altitude, HDOP, speed and
  course; the signal of the satellites; where they stand in the sky.
  Apps get its fix through the app API (`gps_position`); without a fix they get
  the position the phone sent over BLE.
- **Clock** app: the time and date, large, and setting them by hand (menu `Clock`). The
  clock itself is in the firmware and is set by the phone, the programming software and
  the GNSS too.
- **Si4732**: the **SW Radio** app (AM / LSB / USB on the SW antenna, SSB
  patch read from the stock data at external 0x0A0000). Left / right tune a step;
  held, they search for the previous / next station: AM through the broadcast bands, FM every 100 kHz. Its FM
  is the BK1080 (main antenna), as in the stock firmware; BroadcastFM is the upstream app for it.
  The app works the chip: without it there is no shortwave, from the phone neither.
- **BLE**: the radio's own BLE module (transparent UART, service 0xFF12 /
  FFF2 / FFF3) carries the K10 protocol, including receive audio for the
  phone (8 kHz at 4 bits or 6.6 kHz at 5 bits a sample, chosen on the phone; App/app/k10_audio.h).
- **Multiboot** as upstream (hold MENU at power-on), on a K10 external-flash
  map that leaves the stock data untouched.

- **Freq Scan** app: the frequency counter and the CTCSS / DCS search (`#` 4, `#` 5, and
  `*` in the `RxCTCS` / `RxDCS` menus). MENU stores the result: in the VFO, or, when the
  radio is on a memory, in the one chosen with left / right or four digits. 0 offers the
  first free memory, `*` searches again.
- These screens, the spectrum and the FM radio are apps: without the app installed, the
  key says which one to install.

### Keys (main screen)

A short press on a digit types a frequency or channel number, as in F4HWN.
The stock K10 digit functions are on `#` (the F key) followed by the digit, or
on a long press of the digit:

| Key | `#` then the key | Long press |
|---|---|---|
| 0 | FM radio (FM app) | same as `#` 0 |
| 1 | squelch 0-9 | frequency step |
| 2 | APRS log (APRS Log app) | dual watch on / off |
| 3 | RX modulation | VOX |
| 4 | frequency counter (Freq Scan app) | talkaround |
| 5 | CTCSS / DCS scan (Freq Scan app) | save channel |
| 6 | apps menu (PTT leaves it and transmits) | apps menu |
| 7 | TX power | channel display mode |
| 8 | spectrum | same as `#` 8 |
| 9 | call channel | same as `#` 9 |
| # | F (press a digit next) | keypad lock |
| A/B, V/M, BAND | F4HWN F+2, F+3, F+1 | |

To open the apps menu: `#` then 6, or hold 6. PTT leaves it and transmits. A side key can open it
too (`APPS`).

An `A` in the status line: an APRS frame was received and nobody has looked at it yet. It goes when
a key closes the popup, or when APRS Log or APRS has shown the log.

Install our apps of the same release as the firmware. From 1.3.3 on, firmware and
apps carry a K10 interface number (`APP_ABI_K10`): an app that does not fit is not
started, the radio shows its name and `UPDATE APP`.

Apps built for the upstream F4HWN firmware (ABI 1, API level 4 or lower: v7.0 and
earlier) run from 1.3.6 on without being rebuilt. Not so CW Keyer, CW Trainer, KISS TNC,
Hell Maze and FlashMap, which work the UV-K1's pins or flash layout directly: use the
versions of this release. An app that reads the PTT pin (PB10) or the receive audio
(PA4) by itself, instead of through the API, will not work on the K10 either. Apps for
upstream v8.0 use another storage format and do not run.

Side key 3: APRS TX (short) / APRS log (long) by default, both assignable in
the menu (`F3Shrt`, `F3Long`; settings kept from an older version are not
changed). The K10 settings (GNSS, BLE, APRS position source, clock, time zone)
are in the `GNSS/BLE` menu category.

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
| 0x0E1000-0x0EFFFF | APRS log: 240 x 256 B ring, stock record format |
| 0x0F0000 | config bank 2 |
| 0x100000 | multiboot state A / B |
| 0x102000 | firmware slots 1-4 (128 KiB each) |
| 0x182000, 0x192000 | config banks 3, 4 |
| 0x1A2000-0x1FEFFF | not used (the app slots of 1.1.x and earlier) |
| 0x1FF000 | stock device info, untouched |
| 0x200000-0x2FFFFF | app pool, pages 0-255 of 4 KiB (the headers of 96 apps or picture containers are pages 0-95) |
| 0x300000-0x31FFFF | SSTV colour picture of 1.3.x, still sent when there is no other |
| 0x320000-0x320FFF | satellite pass for Sat (4 KiB) |
| 0x321000-0x321FFF | up to 8 satellite passes taken along, for Sat and SSTV |
| 0x330000 | Si4732 channels |
| 0x331000-0x33FFFF | not used |
| 0x340000-0x353FFF | firmware fonts and texts (builds that keep them outside) |
| 0x354000-0x3FFFFF | app pool, pages 256-427, numbered downward |

## Building

Docker, as upstream:

```bash
./compile-firmware.sh K10            # build/K10/f4hwn.k10.bin
APP_TARGET=k10 ./compile-app.sh All  # build/Apps-K10/*.app
```

Apps must be built with `APP_TARGET=k10`: the K10 app API adds the Si4732
and APRS calls, and the receive audio is on PB1.

## Flashing

The K10 bootloader is entered by holding PTT while switching the radio on. It
speaks the K5 bootloader protocol with command IDs offset by -0x258 and a
CRC-16 0x8408 checksum, so the UV-K1 / UV-K5 flashers (UV Studio, k5prog,
the web flashers) do not work with it. Use a K10-aware flasher such as the [web flasher](https://f0c.github.io/uv-k10-pro-flasher/).

The radio's power switch is a soft switch: the firmware itself resets into the
bootloader. If the radio no longer enters it, remove the battery and USB for
30 s, set the switch on, hold PTT, then insert the battery and plug in USB.

## Upstream documentation

Everything not listed above works as in F4HWN v8.0: see the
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

### Optional UV-K10 Pro Simplified Chinese menus

The K10-ZH preset translates the settings menu names and categories into
Simplified Chinese. The regular K10 preset remains unchanged. Values and
other screens are still in English. The Chinese glyph subset comes from
Noto Serif CJK SC (OFL-1.1; see App/ui/menu_zh_font.OFL.txt).

Build with:

    cmake --preset K10-ZH
    cmake --build --preset K10-ZH

Flash build/K10-ZH/f4hwn.k10.image.bin with the K10 bootloader, then boot normally
and install the matching asset pack over USB (replace COM16 with your port):

    python tools/k10_assets.py COM16 write build/K10-ZH/f4hwn.k10.assets.bin
    python tools/k10_assets.py COM16 info

The asset writer verifies the firmware build ID and reloads the fonts after
checking the CRC. Without the matching pack, external fonts and texts are blank.
A combined .bin package is also generated for compatible host tools.

To edit translations, change LABELS / CATS in tools/generate_zh_menu.py.
Regenerate the checked-in header with Pillow and
[Noto Serif CJK SC Regular](https://github.com/notofonts/noto-cjk/blob/main/Serif/OTF/SimplifiedChinese/NotoSerifCJKsc-Regular.otf)
(version 2.003):

    python tools/generate_zh_menu.py --font /path/to/NotoSerifCJKsc-Regular.otf
