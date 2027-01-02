#!/usr/bin/env python3
"""Language packs for the UV-K10 Pro firmware (LANGUAGE-PACKS.md): make one, look at it, put it on the radio.

  k10_lang.py new TAG                      # lang/TAG/: every English text, to translate, and info.txt
  k10_lang.py update TAG                   # add the texts new in the firmware, mark those that are gone
  k10_lang.py check TAG
  k10_lang.py build TAG --font12 F --font8 F [--chars gb2312|big5|jisx0208|ksx1001|FILE]... [-o OUT]
  k10_lang.py preview OUT.k10lang [-o preview.png]      # the radio's screens, without a radio
  k10_lang.py write PORT OUT.k10lang | info PORT | remove PORT

The fonts (TTF, OTF; made for 12 and for 8 pixels) are yours to fetch; they are not kept here. build
and preview need Pillow, the last three pyserial. Nothing is sent anywhere but to the radio.
"""
import argparse, os, re, struct, sys, time, zlib
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(HERE, "..")
sys.dont_write_bytecode = True
BASE, SIZE = 0x1A6000, 0x1E4000 - 0x1A6000
HEADER = struct.Struct("<4sBBHII12sHH")
CLASSES = ("menu", "cat", "val", "msg", "name", "app")

def key(text):
    k = 0x811C9DC5
    for b in text.encode(): k = (k ^ b) * 0x01000193 & 0xFFFFFFFF
    return k

# ---- the English texts, out of the sources
def source(name): return open(os.path.join(ROOT, "App", name), encoding="utf-8").read()
def flags():
    import json
    sets = {p["name"]: p for p in json.load(open(os.path.join(ROOT, "CMakePresets.json")))["configurePresets"]}
    out, p = {}, sets["K10"]
    while p:
        out = {**p.get("cacheVariables", {}), **out}; p = sets.get(p.get("inherits"))
    return {k for k, v in out.items() if v is True}
def preprocess(text, on):
    """the lines the K10 build compiles; comments gone"""
    text = re.sub(r'("(?:\\.|[^"\\\n])*")|//[^\n]*|/\*.*?\*/', lambda m: m.group(1) or " ", text, flags=re.S)
    out, stack = [], []                  # (this branch counts, one before it did)
    def true(e):
        e = re.sub(r"defined\s*\(?\s*(\w+)\s*\)?", lambda m: str(m.group(1) in on), e)
        e = e.replace("&&", " and ").replace("||", " or ").replace("!", " not ")
        try: return bool(eval(re.sub(r"\b(?!True|False|and|or|not)[A-Za-z_]\w*", "0", e), {"__builtins__": {}}))
        except Exception: return False
    for l in text.split("\n"):
        m = re.match(r"\s*#\s*(ifdef|ifndef|if|elif|else|endif)\b(.*)", l)
        if not m:
            if all(s[0] for s in stack): out.append(l)
            continue
        w, e = m.group(1), m.group(2).strip()
        if w == "endif": stack.pop()
        elif w == "else": stack[-1] = (not stack[-1][1], True)
        elif w == "elif": stack[-1] = (not stack[-1][1] and true(e), stack[-1][1] or true(e))
        else:
            v = e.split()[0] in on if w == "ifdef" else e.split()[0] not in on if w == "ifndef" else true(e)
            stack.append((v, v))
    return "\n".join(out)
STR = r'"((?:\\.|[^"\\])*)"'
def english():
    """(class, text) -> where it is shown, in the order of the sources"""
    on, out = flags(), {}
    def add(c, t, where):
        t = t.replace("\\n", "\n")
        if re.search(r"[A-Za-z]", t): out.setdefault((c, t), where)
    menu = preprocess(source("ui/menu.c"), on)
    for t in re.findall(r"MENU_ITEM\(" + STR, preprocess(source("ui/menu_list.def"), on)): add("menu", t, "menu name")
    for t in re.findall(r"=\s*" + STR, re.search(r"CategoryNames\[.*?\{(.*?)\};", menu, re.S).group(1)): add("cat", t, "category")
    for name, body in re.findall(r"gSubMenu_(\w+)\[\]\[\d+\] FW_ASSET\s*=\s*\{(.*?)\};", menu, re.S):
        for t in re.findall(STR, body): add("val", t, "value, " + name)
    for t in re.findall(r"X\(ACTION_OPT_\w+,\s*" + STR, menu): add("val", t, "value, side keys")
    for t in re.findall(r"strcpy\(String,\s*" + STR, menu): add("val", t, "value")
    for t in re.findall(r'\?\s*' + STR + r'\s*:\s*' + STR + r'\s*;\s*\n\s*UI_PrintString\(K10_LANG_Text', menu): [add("msg", x, "menu") for x in t]
    for f in ("ui/menu.c", "ui/helper.c", "ui/multiboot.c", "apps/app_menu.c"):
        for t in re.findall(r"(?:K10_LANG_Text\(K10_LANG_MSG, |UI_PrintMessage\()" + STR, source(f)): add("msg", t, "screen")
    boot = preprocess(source("ui/multiboot.c"), on)
    for t in re.findall(r"return " + STR, re.search(r"mb_error_text\(.*?\n}", boot, re.S).group(0)): add("msg", t, "firmware slots, error")
    for t in ("Writing / Verify", "Restore Main", "Restore Main?"):
        assert f'"{t}"' in boot; add("msg", t, "firmware slots")
    add("msg", "MENU", "status bar")
    for i, t in re.findall(r"X\(UI_TEXT_(\w+),\s*" + STR, preprocess(source("ui/helper.c"), on)):
        if i not in ("SCAN_LIST", "TRIPLE_WATCH", "QUAD_WATCH", "APP_TITLE", "APP_ERROR"): add("msg", t, "screen, " + i)
    for l in re.findall(r"gPopMsg = (.*?);", source("app/k10_aprs.c")):
        for t in re.findall(STR, l): add("msg", t, "APRS")
    left = set(re.search(r"ALL_EXCLUDED_APPS=\((.*?)\)", text := open(os.path.join(ROOT, "compile-app.sh"), encoding="utf-8").read()).group(1).split()) | {a for l in re.findall(r"HIDDEN_APPS=\((.*?)\)", text) for a in l.split()}
    for d in sorted(os.listdir(os.path.join(ROOT, "App", "apps"))):
        b = os.path.join(ROOT, "App", "apps", d, "build.sh")
        if d in left or not os.path.exists(b): continue
        b = [open(x, encoding="utf-8").read() for x in (b, os.path.join(os.path.dirname(b), "build.py")) if os.path.exists(x)]
        add("name", next(x or y for x, y in re.findall(r'^APP_NAME="(.*?)"|"--name","(.*?)"', "\n".join(b), re.M))[:11], "list of apps")
    return out

# ---- lang/TAG
def esc(t): return t.replace("\\", "\\\\").replace("\n", "\\n")
def unesc(t): return re.sub(r"\\(.)", lambda m: "\n" if m.group(1) == "n" else m.group(1), t)
def folder(tag):
    if not re.fullmatch(r"[A-Za-z0-9-]{2,11}", tag): sys.exit("TAG: a language tag as zh-Hans, ja, de, up to 11 characters")
    return os.path.join(ROOT, "lang", tag)
def read_tsv(path, columns):
    for no, l in enumerate(open(path, encoding="utf-8"), 1):
        l = l.rstrip("\r\n")
        if l.strip() and not l.startswith("#"): yield no, (l.split("\t") + [""] * columns)[:columns]
HEAD = "# class\tEnglish\ttranslation\tnote\n# \\n is a line break. An empty translation: the radio shows the English.\n"
def new(tag):
    d = folder(tag); os.makedirs(d, exist_ok=True); p = os.path.join(d, "text.tsv")
    if os.path.exists(p): sys.exit(p + " is there already: update")
    open(p, "w", encoding="utf-8").write(HEAD + "".join(f"{c}\t{esc(t)}\t\t{w}\n" for (c, t), w in english().items()))
    open(os.path.join(d, "info.txt"), "w", encoding="utf-8").write("language: \nversion: 1\ntranslators: \nreviewed by: \nfont: \nfont licence: \n")
    print(d + ": text.tsv and info.txt; optional: input.tsv (keys, then the characters they stand for)")
def update(tag):
    p = os.path.join(folder(tag), "text.tsv"); en = english(); have = {}
    for _, (c, t, tr, note) in read_tsv(p, 4): have[c, unesc(t)] = (tr, note)
    lines = [f"{c}\t{esc(t)}\t{have[c, t][0] if (c, t) in have else ''}\t{w}\n" for (c, t), w in en.items()]
    lines += [f"{c}\t{esc(t)}\t{tr}\t{note}\n" for (c, t), (tr, note) in have.items() if c == "app"]
    gone = [(c, t, tr) for (c, t), (tr, _) in have.items() if c != "app" and (c, t) not in en]
    lines += [f"# not in the firmware any more: {c}\t{esc(t)}\t{tr}\n" for c, t, tr in gone]
    open(p, "w", encoding="utf-8").write(HEAD + "".join(lines)); print(len(set(en) - set(have)), "new,", len(gone), "gone")
def wide(t): return any(ord(c) > 126 for c in t)
def cjk(t): return any(ord(c) >= 0x2E80 for c in t)
def advance(c, pitch, glyphs=None):
    if ord(c) < 128: return pitch
    if glyphs is not None:
        if c not in glyphs: return pitch
        if ord(c) < 0x2E80: return min(8 if pitch < 8 else 99, max([k + 2 for k, v in enumerate(glyphs[c]) if v], default=0))
    return pitch if ord(c) < 0x2E80 else 8 if pitch < 8 else 12
def width(t, pitch, glyphs=None): return sum(advance(c, pitch, glyphs) for c in t)
BIG = {"SURE?": 78, "WAIT!": 78, "SCAN": 78, "None": 78, "LOW BATTERY": 110, "BUSY": 93, "BAT LOW": 93, "TX DISABLE": 93, "TIMEOUT": 93, "VOLT HIGH": 93}
SMALL = {"items": 62, "MENU": 33, "Press EXIT": 110, "UNLOCK KEYBOARD": 116}
def fits(c, en, t, g12=None, g08=None):
    """what is wrong with a translation, or None. Without the glyphs accented letters count as ASCII."""
    big, small = (lambda s: width(s, 8, g12)), (lambda s, p=6: width(s, p, g08))
    size = {"menu": 23, "cat": 23, "val": 63, "msg": 23 if en == "MENU" else 32, "name": 32, "app": 63}[c]
    if len(t.encode()) > size: return f"{len(t.encode())} bytes, {size} at most"
    def over(what, w, room): return f"{what}: {w} pixels wide, {room} at most" if w > room + 1 else None
    if c == "menu": return over("menu name", big(t), 48)
    if c == "cat":
        return over("category", big(t), 64) or None if cjk(t) else over("category", big(t), 64) or (over("status bar", small(t), 33) if wide(t) else over("status bar", 4 * len(t), 33))
    if c == "val":
        l = t.split("\n")
        return f"{len(l)} lines, 7 at most" if len(l) > 7 else over("line", max((big if len(l) < 4 else small)(x) for x in l), 78)
    if c == "name": return over("app name", small(t), 79)
    if c == "msg":
        if en in BIG: return over("message", big(t), BIG[en])
        if en == "MENU" and cjk(t): return None
        if en == "MENU" and not wide(t): return over("status bar", 4 * len(t), 33)
        return over("message", small(t, 7 if en == "UNLOCK KEYBOARD" else 6), SMALL.get(en, 127))
def load(tag, g12=None, g08=None, mute=False):
    """-> {(class, English): translation}, {key string: candidates}, number of errors"""
    d, en, texts, pages, bad = folder(tag), english(), {}, {}, 0
    def error(where, what):
        nonlocal bad; bad += 1
        if not mute: print(f"{where}: {what}", file=sys.stderr)
    for no, (c, t, tr, _) in read_tsv(os.path.join(d, "text.tsv"), 4):
        t, tr, at = unesc(t), unesc(tr), f"text.tsv:{no}"
        if c not in CLASSES: error(at, f"class {c!r}?"); continue
        if (c, t) in texts: error(at, f"{c}/{esc(t)} twice")
        if c != "app" and (c, t) not in en: error(at, f"the firmware has no {c}/{esc(t)}")
        if not tr: continue
        if (what := fits(c, t, tr, g12, g08)): error(at, f"{esc(tr)}: {what}")
        texts[c, t] = tr
    p = os.path.join(d, "input.tsv")
    for no, (k, chars) in read_tsv(p, 2) if os.path.exists(p) else ():
        at, chars = f"input.tsv:{no}", chars.replace(" ", "")
        if not re.fullmatch(r"[0-9]{1,8}", k): error(at, f"keys {k!r}: 1 to 8 digits")
        if k in pages: error(at, f"keys {k} twice")
        star = 0
        while chars:                     # pages of 6 characters, in 24 bytes
            n = 6
            while len(chars[:n].encode()) > 24: n -= 1
            pages[k + "*" * star] = chars[:n]; chars = chars[n:]; star += 1
    seen = {}
    for s in [f"{c}/{t}" for c, t in texts] + ["ime/" + k for k in pages]:
        if seen.setdefault(key(s), s) != s: error("hash", f"{s!r} and {seen[key(s)]!r} have the same key")
    left = [f"{c}/{esc(t)}" for c, t in en if (c, t) not in texts]
    if not mute:
        print(f"{tag}: {len(texts)} texts, {len(pages)} pages of input, {len(left)} left in English, {bad} errors")
        if left: print("  English: " + ", ".join(left))
    return texts, pages, bad

# ---- glyphs: {character: (columns)}, bit 0 at the top
def rasterize(path, size, chars):
    from PIL import Image, ImageDraw, ImageFont
    font = ImageFont.truetype(path, size); up, down = font.getmetrics()
    top = up if up + down <= size else size - max(1, round(size / 6))      # the baseline
    def draw(c):
        im = Image.new("1", (size * 2, size * 2)); ImageDraw.Draw(im).text((size // 2, size // 2 + top), c, font=font, fill=1, anchor="ls")
        return im
    none, out, lost, cut = draw("\U0010FFFD").tobytes(), {}, [], []
    for c in sorted(chars):
        im = draw(c); box = im.getbbox()
        if im.tobytes() == none or not box: lost.append(c); continue
        x0 = box[0] if ord(c) < 0x2E80 else size // 2                      # letters start at the left
        px = im.load(); ink = sum(1 for y in range(size * 2) for x in range(size * 2) if px[x, y])
        out[c] = tuple(sum(1 << y for y in range(size) if px[x0 + x, size // 2 + y]) if x0 + x < size * 2 else 0 for x in range(size))
        if sum(bin(v).count("1") for v in out[c]) != ink: cut.append(c)
    return out, lost, cut
def pack_glyphs(glyphs, size):
    pages = {}
    for c, col in glyphs.items(): pages.setdefault(ord(c) >> 8, {})[ord(c) & 255] = col
    index, records, data = bytearray(256), b"", b""
    at = 256 + 36 * len(pages)
    for i, p in enumerate(sorted(pages)):
        index[p] = i + 1; bits = bytearray(32)
        records += struct.pack("<I", at + len(data))
        for low in sorted(pages[p]):
            bits[low >> 3] |= 1 << (low & 7); col = pages[p][low]
            if size == 8: data += bytes(col)
            else:
                for k in range(0, 12, 2): data += bytes((col[k] & 255, col[k] >> 8 | (col[k + 1] & 15) << 4, col[k + 1] >> 4))
        records += bytes(bits)
    return bytes(index) + records + data
def pack_text(entries):
    e = sorted((key(k), v) for k, v in entries.items()); at, head, data = 4 + 8 * len(e), b"", b""
    for k, v in e:
        head += struct.pack("<II", k, at + len(data)); data += v.encode() + b"\0"
    return struct.pack("<HH", len(e), 0) + head + data
def pack(tag, version, sections):
    at, table, body = HEADER.size + 12 * len(sections), b"", b""
    for name, data in sections:
        data += bytes(-len(data) % 4)
        table += struct.pack("<4sII", name.encode(), at + len(body), len(data)); body += data
    rest = table + body
    glyphs = dict(sections).get("GL12", b"")          # CJK: the names of the menu list in large type
    rest = struct.pack("<12sHH", tag.encode(), len(sections), int(any(glyphs[0x2E:0x100]))) + rest
    return struct.pack("<4sBBHII", b"K10L", 1, 0, version, 16 + len(rest), zlib.crc32(rest)) + rest
def charset(name):
    ranges = {"gb2312": ("gb2312", 0xA1, 0xF7), "jisx0208": ("euc_jp", 0xA1, 0xF4), "ksx1001": ("euc_kr", 0xA1, 0xFD), "big5": ("big5", 0xA1, 0xC6)}
    if name not in ranges: return {c for c in open(name, encoding="utf-8").read() if c > "~" and c != "\ufeff"}
    codec, a, b = ranges[name]; out = set()
    for h in range(a, b + 1):
        for l in range(0x40 if codec == "big5" else 0xA1, 0xFF):
            try: out.add(bytes((h, l)).decode(codec))
            except UnicodeDecodeError: pass
    return {c for c in out if len(c) == 1 and "~" < c <= "\uffff"}
def build(a):
    texts, pages, _ = load(a.tag, mute=True)
    info = open(os.path.join(folder(a.tag), "info.txt"), encoding="utf-8").read()
    version = re.search(r"^version:\s*(\d+)", info, re.M)
    need = {c for t in [*texts.values(), *pages.values()] for c in t if c > "~"}; chars = set(need)
    for n in a.chars: chars |= charset(n)
    sets, missing = {"GL12": None, "GL08": None}, False
    if chars:
        if not (a.font12 and a.font8): sys.exit("characters other than ASCII: --font12 and --font8")
        for name, path, size in (("GL12", a.font12, 12), ("GL08", a.font8, 8)):
            sets[name], lost, cut = rasterize(path, size, chars)
            if set(lost) & need: missing = True; print(f"{name}: no glyph for {''.join(sorted(set(lost) & need))}", file=sys.stderr)
            if set(lost) - need: print(f"{name}: the font has not {len(set(lost) - need)} of the other characters")
            if cut: print(f"{name}: {len(cut)} glyphs do not fit {size} x {size}, as {''.join(cut[:20])}")
    bad = load(a.tag, sets["GL12"], sets["GL08"])[2]         # the widths as they are
    sections = [("TEXT", pack_text({**{f"{c}/{t}": v for (c, t), v in texts.items()}, **{"ime/" + k: v for k, v in pages.items()}}))]
    sections += [(n, pack_glyphs(g, 12 if n == "GL12" else 8)) for n, g in sets.items() if g]
    sections.append(("INFO", info.encode()))
    out = pack(a.tag, int(version[1]) if version else 0, sections)
    print(", ".join(f"{n} {len(d)}" for n, d in sections) + f": {len(out)} of {SIZE} bytes")
    if bad or missing: sys.exit("not written: see the errors above")
    if len(out) > SIZE: sys.exit("too large: fewer characters")
    name = a.out or a.tag + ".k10lang"; open(name, "wb").write(out); print(name)

# ---- reading one, as the firmware does
class Pack:
    def __init__(self, data):
        self.ok = False
        if len(data) < 32: return
        magic, major, _, self.version, length, crc, tag, n, flags = HEADER.unpack_from(data)
        if magic != b"K10L" or major != 1 or not 32 < length <= min(SIZE, len(data)) or zlib.crc32(data[16:length]) != crc: return
        self.large = flags & 1; self.ok, self.tag, self.length, self.d = True, tag.rstrip(b"\0").decode(), length, data[:length]
        self.at = {name.decode(): (at, size) for name, at, size in (struct.unpack_from("<4sII", data, 32 + 12 * i) for i in range(n))}
    def text(self, c, t):
        at, _ = self.at["TEXT"]; k = key(f"{c}/{t}")
        for i in range(struct.unpack_from("<H", self.d, at)[0]):
            h, o = struct.unpack_from("<II", self.d, at + 4 + 8 * i)
            if h == k: return self.d[at + o:self.d.index(b"\0", at + o)].decode()
        return t
    def glyph(self, c, size):
        name = "GL12" if size == 12 else "GL08"
        if name not in self.at or ord(c) > 0xFFFF: return None
        at = self.at[name][0]; p, low = self.d[at + (ord(c) >> 8)], ord(c) & 255
        if not p: return None
        r = at + 256 + 36 * (p - 1); has = int.from_bytes(self.d[r + 4:r + 36], "little")
        if not has >> low & 1: return None
        g = at + struct.unpack_from("<I", self.d, r)[0] + bin(has & (1 << low) - 1).count("1") * (18 if size == 12 else 8)
        if size == 8: return tuple(self.d[g:g + 8])
        return tuple(v for k in range(0, 18, 3) for v in (self.d[g + k] | (self.d[g + k + 1] & 15) << 8, self.d[g + k + 1] >> 4 | self.d[g + k + 2] << 4))

class Screen:
    """The seven pages below the status bar and the status bar (page -1), with the fonts of the firmware"""
    fonts = None
    def __init__(self, p): self.p, self.fb = p, [bytearray(128) for _ in range(8)]
    @classmethod
    def ascii(cls, c, pitch):
        if not cls.fonts:
            f = source("font.c")
            def table(n): return [[int(x, 16) for x in re.findall(r"0x(\w\w)", l)] for l in re.findall(r"\{([^{}]*)\}", re.search(n + r"\[[^=]*=\s*\{(.*?)\};", f, re.S).group(1))]
            lit = [int(x, 16) for x in re.findall(r"0x(\w\w)", re.search(r"gFontBigLiterals\[126\] =\s*\{(.*?)\};", f, re.S).group(1))]
            cls.fonts = table("gFontBigDictionary"), table("gFontBigPacked"), lit, table("gFontSmallK10")
        dic, packed, lit, small = cls.fonts
        if pitch < 8: return list(small[ord(c) - 33]), []
        e = packed[ord(c) - 33]; n = e[7]; out = []
        for i in range(14):
            v = e[i >> 1] >> (4 if i & 1 else 0) & 15
            if v == 15: v = lit[n]; n += 1
            else: v = dic[i >= 7][v]
            out.append(v)
        return out[:7], out[7:]
    def text(self, t, x, end, line, pitch=8):
        at, big = x, pitch >= 8
        glyph = {c: g for c in t if ord(c) > 127 and (g := self.p.glyph(c, 12 if big else 8))}
        if end > x:
            spare = end - x - width(t, pitch, glyph)
            if spare > 0: at += (spare + 1) // 2
        x0 = at
        for c in t:
            w = advance(c, pitch, glyph)
            if at - x0 + w > 128 - x0 + 2: break
            if "!" <= c <= "~":
                top, low = self.ascii(c, pitch)
                for k, v in enumerate(top):
                    if at + k < 128: self.fb[line + 1][at + k] = v
                for k, v in enumerate(low):
                    if at + k < 128: self.fb[line + 2][at + k] = v
            elif ord(c) > 127:
                g = glyph.get(c) or [(0x1FC if big else 0x7F) if k in (0, pitch - 2) else 0x104 if big else 0x41 for k in range(pitch - 1)]
                for k, v in enumerate(g):
                    if at + k > 127: break
                    self.fb[line + 1][at + k] |= (v << 1 if big else v) & 255
                    if big: self.fb[line + 2][at + k] |= v >> 7
            at += w
    def image(self):
        from PIL import Image
        im = Image.new("1", (128, 64), 1); px = im.load()
        for p in range(8):
            for x in range(128):
                for y in range(8): px[x, p * 8 + y] = not self.fb[p][x] >> y & 1
        return im
def preview(a):
    from PIL import Image
    p = Pack(open(a.file, "rb").read())
    if not p.ok: sys.exit("not a language pack, or a damaged one")
    en, screens = list(english()), []
    def frame(sep, status):
        s = Screen(p)
        if wide(status) and not p.large: s.text(status, 1, 0, -1, 6); k = 1 + width(status, 6, {c: g for c in status if (g := p.glyph(c, 8))}); s.fb[0][:k] = bytes(v ^ 255 for v in s.fb[0][:k])
        for l in range(1, 8): s.fb[l][sep] = 0xFF if l < 7 else 0x7F
        for x in range(0, sep, 2): s.fb[6][x] |= 0x40
        return s
    tr = lambda c: [(t, p.text(c, t)) for k, t in en if k == c]
    def left(s, names, i, w):
        for pos, n in enumerate((names[i - 1], names[i], names[(i + 1) % len(names)])):
            if not p.large: s.text(n, 0, 0, *((2,) if pos == 1 else (pos * 2 or 1, 6))); continue
            s.text(n, 1, 0, pos * 2)
            if pos == 1:
                for l, m in ((3, 0xFE), (4, 0xFF)): s.fb[l][:w] = bytes(v ^ m for v in s.fb[l][:w])
    cats = [t for _, t in tr("cat")]
    for i in range(len(cats)):
        s = frame(64, p.text("msg", "MENU")); left(s, cats, i, 64); s.text("09", 66, 127, 1); s.text(p.text("msg", "items"), 66, 127, *((4,) if p.large else (5, 6))); screens.append(s)
    menus, vals = [t for _, t in tr("menu")], [t for _, t in tr("val")]
    for i in range(0, max(len(menus), len(vals))):
        s = frame(48, cats[i % len(cats)]); left(s, menus, i % len(menus), 48)
        l = vals[i % len(vals)].split("\n"); small = len(l) > 3; y = (3 if small else 2) - len(l) // 2
        for t in l: s.text(t, 50, 127, y, 6 if small else 8); y += 1 if small else 2
        screens.append(s)
    for t, m in tr("msg"):
        s = Screen(p)
        if t in BIG: s.text(m, 9, 118, 2)
        else: s.text(m, 0, 127, 3, 6)
        screens.append(s)
    cols = 6; im = Image.new("1", (cols * 136 + 8, (len(screens) + cols - 1) // cols * 72 + 8))
    for i, s in enumerate(screens): im.paste(s.image(), (8 + i % cols * 136, 8 + i // cols * 72))
    out = a.out or "preview.png"; im.resize((im.width * 2, im.height * 2)).save(out); print(out, len(screens), "screens")

# ---- the radio
def radio(port):
    from k10_sat import Radio
    r = Radio(port); r.hello(); return r
def read(r, at, n):
    out = b""
    while len(out) < n:
        k = min(128, n - len(out)); d = r.command(0x02C3, struct.pack("<IHHI", at + len(out), k, 0, r.ts), 0x02C4, 2.0)
        out += d[-k:]
    return out
def put(r, at, data): r.command(0x02C5, struct.pack("<IHHI", at, len(data), 0, r.ts) + data, 0x02C6, 5.0)
def write(a):
    data = open(a.file, "rb").read(); p = Pack(data)
    if not p.ok or p.length != len(data): sys.exit("not a language pack, or a damaged one")
    r = radio(a.port); t = time.time(); put(r, BASE, b"\xff" * 32)          # English from here on
    for i in range(32, len(data), 128):
        put(r, BASE + i, data[i:i + 128])
        if i // 128 % 64 == 0: print(f"\r{i * 100 // len(data)} %", end="", flush=True)
    if read(r, BASE + 32, len(data) - 32) != data[32:]: sys.exit("\nwhat the radio has is not what was sent: write it again")
    put(r, BASE, data[:32]); print(f"\r{p.tag} {p.version}: {len(data)} bytes, read back, {time.time() - t:.0f} s")
def info(a):
    r = radio(a.port); h = read(r, BASE, 32); n = struct.unpack_from("<I", h, 8)[0]
    if h[:4] != b"K10L" or not 32 < n <= SIZE: print("no language pack"); return
    p = Pack(h + read(r, BASE + 32, n - 32))
    if not p.ok: print("a damaged language pack: the radio shows English"); return
    print(f"{p.tag} {p.version}, {n} bytes")
    if "INFO" in p.at: i, k = p.at["INFO"]; print(p.d[i:i + k].rstrip(b"\0").decode())
def remove(a): put(radio(a.port), BASE, b"\xff" * 32); print("removed: the radio shows English")

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter); sub = ap.add_subparsers(dest="do", required=True)
    for n in ("new", "update", "check", "build"): sub.add_parser(n).add_argument("tag")
    b = sub.choices["build"]; b.add_argument("--font12"); b.add_argument("--font8"); b.add_argument("--chars", action="append", default=[]); b.add_argument("-o", dest="out")
    v = sub.add_parser("preview"); v.add_argument("file"); v.add_argument("-o", dest="out")
    for n in ("write", "info", "remove"): sub.add_parser(n).add_argument("port")
    sub.choices["write"].add_argument("file")
    a = ap.parse_args()
    if a.do in ("new", "update"): globals()[a.do](a.tag)
    elif a.do == "check": sys.exit(1 if load(a.tag)[2] else 0)
    else: globals()[a.do](a)
if __name__ == "__main__": main()
