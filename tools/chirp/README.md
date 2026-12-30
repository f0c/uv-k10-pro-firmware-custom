# CHIRP driver for K10 Pro BLE 2.0

`k10-pro-ble.chirp.py` (on the [releases page](https://github.com/f0c/uv-k10-pro-firmware-custom/releases) as `k10pro-chirp.v<version>.py`) reads and writes channels and settings with [CHIRP](https://chirpmyradio.com), over USB.

1. CHIRP: *Help → Developer mode*, restart it, then *File → Load module* and choose the file.
2. *Radio → Download from radio*: Quansheng, **UV-K10 Pro (K10 Pro BLE)**, the radio's serial port. The radio is on its main screen.

It needs firmware 2.0 or later and refuses any other. **Do not use the driver for the UV-K1 / UV-K5 V3 or the author's
own UV-K10 Pro firmware on this radio**: they number the key actions differently, and an upload of the settings turns some
of them into others or into NONE.

Of the settings only this radio has, it knows side key 3, GNSS and Bluetooth on or off, `MyCall`, `AprsAk`, `AprsBn` and
`RfLog`. The time zone, the APRS station (`tools/k10_appcfg.py`), apps and pictures are not CHIRP's.

Derived from F4HWN's driver v8.0.0 (GPL v2 or later, as CHIRP). Test: `python3 test.py CHIRP_SOURCE_DIRECTORY`.

---

## CHIRP 写频脚本（K10 Pro BLE 2.0）

脚本是 `k10-pro-ble.chirp.py`，[发布页](https://github.com/f0c/uv-k10-pro-firmware-custom/releases)附件里叫 `k10pro-chirp.v<版本>.py`。

1. CHIRP 里打开“帮助 → 开发者模式”，重启后选“文件 → 加载模块”，选这个文件。
2. “电台 → 从电台下载”，厂家 Quansheng，型号 **UV-K10 Pro (K10 Pro BLE)**，电台停在主界面。

要 2.0 或更新的固件，其他固件会拒绝。**不要用 UV-K1 / K5 V3 的脚本或作者官方 K10 固件的脚本来写这台电台**：侧键功能的编号不同，上传设置后有些侧键会变成别的功能或 NONE。
