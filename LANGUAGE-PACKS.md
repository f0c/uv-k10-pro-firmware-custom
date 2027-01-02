# Language packs for the UV-K10 Pro firmware

The firmware is in English. A language pack is one file in the external flash with glyphs,
translations and input tables. The firmware has one interface for all of them and knows no
language: a new language needs no change to the firmware or to this document.

| Who | What |
|---|---|
| This repository | the format, the firmware (`ENABLE_K10_LANG`), the tool `tools/k10_lang.py` |
| **Language contributors** | **translations, the choice of fonts, input methods, the apps in their language** |

Jump to [what a contributor does](#1-for-contributors), [apps](#2-apps-and-input-methods),
[pull requests](#3-pull-requests) or [the format](#4-the-file).

## Rules

1. **English is always there.** No pack, a damaged pack or a missing translation shows the
   English text, never a blank.
2. **A pack does not depend on the firmware version.** Texts it does not know stay English.
3. **Text is UTF-8.** One pack is installed at a time.
4. **Not translated:** frequencies, units, FM / AM / USB / CTCSS / DCS and similar terms,
   callsigns, APRS paths and symbols, Q codes.
5. **Nothing depends on a translated text.** Settings are stored and compared as before.

## 1. For contributors

Open an issue first and name the language, so that two people do not do the same work.

    python3 tools/k10_lang.py new zh-Hans        # lang/zh-Hans/text.tsv and info.txt
    (translate)
    python3 tools/k10_lang.py check zh-Hans      # widths, lengths, unknown texts
    python3 tools/k10_lang.py build zh-Hans --font12 A.ttf --font8 B.ttf --chars gb2312
    python3 tools/k10_lang.py preview zh-Hans.k10lang      # the screens as a picture, no radio needed
    python3 tools/k10_lang.py write PORT zh-Hans.k10lang   # info PORT, remove PORT

| File | Content |
|---|---|
| `lang/<tag>/text.tsv` | class, English, **translation**, where it is shown. `\n` is a line break. Left empty: English |
| `lang/<tag>/info.txt` | version, translators, who reviewed it, fonts and their licences. It goes into the pack |
| `lang/<tag>/input.tsv` | optional: keys, tab, the characters they stand for, the most used first |

- After a firmware update, `update <tag>` adds the new texts and marks those that are gone.
- The `.k10lang` file and the fonts are not committed.
- **Fonts:** one drawn for 12 pixels and one for 8 pixels, with a licence that allows
  redistribution. An outline font scaled down is hard to read at 8 pixels. Suggestion:
  [Fusion Pixel Font](https://github.com/TakWolf/fusion-pixel-font) (OFL-1.1), which has both
  sizes and Simplified, Traditional, Japanese and Korean forms.
- **Translations:** a person who speaks the language has read every entry. Otherwise say
  "not reviewed" in `info.txt`.
- **Stays English:** everything in the smallest type (3 x 5 pixels: the title and the keys of the
  list of apps, the status bar apart from the category, TRIPLE / QUAD WATCH), what is put together
  from parts ("Restore slot 2"), and the screens before the settings are read. `text.tsv` has
  every text that can be translated; please do not ask for more in a pull request, the firmware
  has almost no room left.
- `--chars` adds characters beyond those of the texts, for channel names and APRS messages:
  `gb2312`, `big5`, `jisx0208`, `ksx1001`, or a text file with the characters. GB 2312 in both
  sizes takes 201 KB of the 248 KB.

Room on the screen, in pixels. A CJK character is 12 wide (8 in small type), ASCII 8 (6).

| Text | Width | UTF-8 bytes |
|---|---|---|
| menu name | 48, large | 23 |
| category | 64; in the status bar 33, small (ASCII: 8 characters; English with a CJK pack) | 23 |
| menu value | 78 a line; up to 3 lines large, 4 to 7 small | 63 |
| message | depends on its place, `check` knows it | 32 |
| name of an app, in the list of apps | 79, small | 32 |

| Languages | What it takes |
|---|---|
| German, French, Spanish, Italian, Portuguese, Dutch, Polish, Czech, Turkish, Greek, Russian, Ukrainian | translations, and a font for the accented or other letters |
| Chinese, Japanese, Korean | as above, with a full character set, and an input method |
| Vietnamese, Thai | stacked marks: look at `preview` first |
| Arabic, Hebrew, Hindi | not possible: right-to-left text or joined letters |

## 2. Apps and input methods

Apps are separate programs (`App/apps`); translating one means changing its source. The
firmware offers, in `App/apps/app_api.h`:

| Service | Use |
|---|---|
| `k10_lang(APP_LANG_APP, "Start", buf, size)` | the translation, or the English text itself. Put the English text in `text.tsv` with the class `app` |
| `k10_lang(APP_LANG_IME, "64", buf, APP_LANG_PICK)` | the characters for these keys, up to 6; `"64*"`, `"64**"`: the next pages |
| `k10_lang_width(text, pitch)` | columns a text takes: pitch 8 large, 7 bold, 6 small |
| `print_string`, `print_normal`, `print_bold` | draw UTF-8. `print_tiny` has ASCII only |
| `k10_aprs(APP_K10_TEXT, ...)` | the channel name the app was opened for, and its new text |

**What to expect.** An app fits in 4 KiB with its data (larger ones are paged), and many titles and
hints use `print_tiny`, which has ASCII only. Translating such a text means drawing it with
`print_normal` (8 pixels high instead of 5) and making room for it. Keep the English screen as it
is, keep the keys, and raise `APP_VER`. `./compile-app.sh <app>` shows the size; the tests in
`App/apps/<app>/test` must still pass. Apps without a translation stay English and keep working.

Check `api_size >= APP_API_SIZE_K10_LANG` and that `k10_lang` is not NULL; otherwise use the
English text.

**An input method is an app** packed with `--shortcut input`. In the channel name editor
(ChName), F goes from `abc` to `ABC` and then opens it; what it gives back is in the editor and
the user saves it there. How the keys work is up to the app: it can use the table `input.tsv`
of the pack or data of its own. `App/apps/langinput` is a working example for any table, with
a test that runs on a computer.

**APRS messages** in UTF-8 are possible but have limits, which an app should show while typing:

- 67 **bytes** for the text, not characters: about 22 Chinese characters, 33 Cyrillic letters.
- Never cut inside a character. `|`, `~` and `{` are not allowed in a message.
- Many other radios show UTF-8 as garbage. Say so once before the first message that is not ASCII,
  and keep beacons and status texts in ASCII by default.
- The firmware shows received UTF-8 in its popup; a byte that is not valid is a dot.

## 3. Pull requests

| One pull request | has |
|---|---|
| a language | `lang/<tag>/text.tsv`, `info.txt`, and `input.tsv` if there is one |
| an input method, or an app in another language | the files of that app, nothing else |

- No changes to the firmware (`App/` outside `App/apps/<app>`), the tool or this document. If
  something does not work for your language, open an issue.
- No fonts, no `.k10lang`, no `.app` files. The pull request says which fonts, with their version
  and a link, so that the same pack can be built again, and has the picture from `preview`.
- Translations and code are given under the licence of this repository, Apache-2.0. The fonts keep
  their own licence; its name goes into `info.txt` and its text is published with the pack.
- `check` has no errors. Translations no one has reviewed are welcome, marked as such.
- We add the language to `lang/packs.json`; from then on every change of `lang/<tag>` on `main` is
  built and published by itself, without new firmware. The web flasher and the phone app install it.
- Please say whether you will look after the language. Without anyone, new texts stay English.

## 4. The file

It is copied to `0x1A6000` of the external flash byte for byte; up to 248 KiB, to `0x1E3FFF`.
`0x1A2000-0x1A5FFF` and `0x1E4000-0x1FEFFF` are reserved. Write the header last. All numbers are
little endian, offsets count from the start of the file unless noted.

### Header, 32 bytes

| Offset | Type | Field |
|---|---|---|
| 0 | 4 bytes | `K10L` |
| 4 | u8 | format major, `1`. Another value: the firmware ignores the pack |
| 5 | u8 | format minor, `0`. Any value is accepted |
| 6 | u16 | pack version, raised with every release of the pack |
| 8 | u32 | length of the whole file |
| 12 | u32 | CRC-32 (as zlib) of everything from offset 16. Checked when the header is written, not at every start |
| 16 | 12 bytes | language tag, ASCII, NUL padded: `zh-Hans`, `ja`, `de` |
| 28 | u16 | number of sections |
| 30 | u16 | flags. Bit 0: the names of the menu list are all large, the current one inverted, and the status bar stays English. `k10_lang.py` sets it for a pack with characters from U+2E80 |

The section table follows, 12 bytes each: name (4 bytes), u32 offset, u32 length. Unknown
sections are skipped.

| Name | Content |
|---|---|
| `TEXT` | translations and input tables |
| `GL12`, `GL08` | glyphs of 12 x 12 and 8 x 8 pixels. A pack with other than ASCII text has both |
| `INFO` | `info.txt` |

### `TEXT`

u16 number of entries, u16 `0`, then entries of 8 bytes sorted by key: u32 key, u32 offset of
the text from the start of the section. The texts are NUL terminated.

The key is the 32-bit FNV-1a hash of `class/text`:

| Class | Text | Example |
|---|---|---|
| `menu` | menu name | `menu/Step` = `0x4CE8F7FD` |
| `cat` | category | `cat/Display` |
| `val` | menu value, with its line breaks | `val/DISABLE\nALL` (a real line feed) |
| `msg` | message of the firmware | `msg/TX DISABLE` |
| `name` | name of an app, as far as the list shows it: 11 characters | `name/Freq Scan` |
| `app` | text of an app | `app/Start` |
| `ime` | keys, and a `*` for each further page | `ime/64`, `ime/64*` |

### `GL12`, `GL08`

1. 256 bytes: for each `code >> 8` the number of its page record, from 1; `0`: none. Up to U+FFFF.
2. Page records of 36 bytes: u32 offset of the first glyph of the page from the start of the
   section, then 32 bytes with bit `n & 7` of byte `n >> 3` set when `n = code & 0xFF` has a glyph.
3. The glyphs of a page one after the other, in the order of their codes.

A 12 x 12 glyph has 18 bytes: 12 columns from left to right, 12 bits each, bit 0 at the top; two
columns in three bytes: `b0 | (b1 & 15) << 8` and `b1 >> 4 | b2 << 4`. An 8 x 8 glyph has 8
bytes, a column each.

### Drawing

- Codes from U+2E80 advance 12 or 8 pixels. Those below advance to one free column after their
  last one, so that accented letters stand among the ASCII letters of the firmware.
- 12 x 12 glyphs stand one pixel below the top of their two display pages.
- No glyph, or a byte that is not valid UTF-8: an empty box. Texts are cut between characters.

### Channel names

10 characters of ASCII, as before. A name with another character in its first 10 bytes may use
15 bytes of its 16-byte record, about five Chinese characters. Programs that read only 10 bytes
show a part of it.
