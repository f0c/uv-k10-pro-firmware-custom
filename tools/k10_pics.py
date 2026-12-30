#!/usr/bin/env python3
"""Picture containers in the UV-K10 Pro's app pool (App/apps/k10_pic.h), over USB.

  k10_pics.py PORT make --tx 3 --rx 3      # 128 KiB each; TX1.. to send, RX1.. filled by the radio
  k10_pics.py PORT list
  k10_pics.py PORT put TX1 photo.jpg [--title "Hello"]
  k10_pics.py PORT get RX1 out.png         # or: get all DIR
  k10_pics.py PORT clear RX1               # empty it
  k10_pics.py PORT remove RX3              # give its space back to the pool

The radio must be on its main screen (or in the Apps menu), not inside an app.
Needs pyserial; put and get need Pillow.
"""
import argparse, os, struct, sys, time
HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True
os.environ.setdefault("APP_EXTRA_CFLAGS", "-DAPP_K10")
sys.path.insert(0, os.path.join(HERE, "..", "App", "apps"))
import install_app as ia
import pack_app as pa

d = lambda n: pa.cdefine("k10_pic.h", n)
BYTES, MAGIC, DATA, W, PAIR, PAIRS = map(d, ("K10_PIC_BYTES", "K10_PIC_MAGIC", "K10_PIC_DATA", "K10_PIC_W", "K10_PIC_PAIR", "K10_PIC_PAIRS"))
FLAG = pa.cdefine("app_overlay.h", "APP_FLAG_PICTURE") | pa.FLAG_COMMITTED
HDR = struct.Struct("<IHHIII12s32s")           # k10_pic_hdr_t
SECTORS = BYTES // pa.SECTOR_SIZE

def header(name, rx):                           # app_header_t
    h = struct.pack("<4sHBBIIHH16s16sIIHH", pa.MAGIC, pa.HDR_VERSION, pa.ABI_MAJOR, pa.API_LEVEL, BYTES, 0,
                    int(rx), FLAG, name.encode(), b"picture", 0, 0, 0, 0)
    assert len(h) == ia.HDR_SIZE
    return h

def is_pic(h): return struct.unpack_from("<H", h, 18)[0] & pa.cdefine("app_overlay.h", "APP_FLAG_PICTURE") != 0
def name_of(h): return h[20:36].split(b"\0")[0].decode("ascii", "replace")

def boxes(radio, apps):
    out = {}
    for slot, (h, pages) in sorted(apps.items()):
        if is_pic(h):
            raw = radio.read(slot, pa_code(), HDR.size); f = HDR.unpack(raw)
            t = lambda b: b.split(b"\0")[0].decode("utf-8", "replace")
            out[name_of(h)] = dict(slot=slot, rx=struct.unpack_from("<H", h, 16)[0] == 1, pages=pages,
                                   pic=None if f[0] != MAGIC else dict(lines=f[1], got=f[2], seq=f[3], utc=f[4], freq=f[5], mode=t(f[6]), title=t(f[7])))
    return out
def pa_code(): return ia.CODE_OFFSET

# ---- YCbCr 4:2:0, a pair of lines at a time (k10_pic.h)
def encode(path, lines=240):
    from PIL import Image, ImageOps
    im = ImageOps.exif_transpose(Image.open(path)).convert("RGB")
    im = ImageOps.fit(im, (W, lines), Image.LANCZOS) if W * 3 == lines * 4 else ImageOps.fit(im, (W, 240), Image.LANCZOS).resize((W, lines))
    y, cb, cr = (p.tobytes() for p in im.convert("YCbCr").split())
    avg = lambda c, r: bytes((c[i] + c[i + 1] + c[i + W] + c[i + W + 1] + 2) // 4 for i in range(2 * r * W, 2 * r * W + W, 2))
    return b"".join(y[2 * r * W:(2 * r + 2) * W] + avg(cb, r) + avg(cr, r) for r in range(lines // 2)), lines
def decode(data, lines, got):
    from PIL import Image
    y, cb, cr = bytearray(), bytearray(), bytearray()
    for r in range(lines // 2):
        p = data[r * PAIR:(r + 1) * PAIR]
        y += p[:2 * W]
        for o, a in ((cb, 2 * W), (cr, 2 * W + W // 2)):
            o += p[a:a + W // 2]
    im = Image.merge("YCbCr", (Image.frombytes("L", (W, lines), bytes(y)),
                               Image.frombytes("L", (W // 2, lines // 2), bytes(cb)).resize((W, lines), Image.BILINEAR),
                               Image.frombytes("L", (W // 2, lines // 2), bytes(cr)).resize((W, lines), Image.BILINEAR))).convert("RGB")
    if got < lines: im.paste((0, 0, 0), (0, got, W, lines))
    return im.resize((W, 240), Image.LANCZOS) if lines != 240 else im      # always 4:3

def progress(total):
    t0, n = time.monotonic(), [0]
    def step(k):
        n[0] += k; el = time.monotonic() - t0
        print(f"\r  {n[0] * 100 // total:3d}%  {n[0] / max(el, .01) / 1024:.1f} KiB/s", end="", flush=True)
    return step

def erase(radio, slot):
    st = radio.erase(slot, ia.ERASE_PAGES)
    if st: sys.exit(f"erase: {ia.status_text(st)}")

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("port"); sub = ap.add_subparsers(dest="cmd", required=True)
    m = sub.add_parser("make"); m.add_argument("--tx", type=int, default=3); m.add_argument("--rx", type=int, default=3)
    sub.add_parser("list")
    p = sub.add_parser("put"); p.add_argument("name"); p.add_argument("image"); p.add_argument("--title", default="")
    p = sub.add_parser("get"); p.add_argument("name"); p.add_argument("out")
    for c in ("clear", "remove"): sub.add_parser(c).add_argument("name")
    a = ap.parse_args()
    radio = ia.Radio(a.port); print(f"radio: {radio.hello()}")
    apps = ia.scan(radio); box = boxes(radio, apps)

    if a.cmd == "make":
        taken = set(apps)
        for _h, pages in apps.values(): taken.update(pages or [])
        for kind, want in (("TX", a.tx), ("RX", a.rx)):
            for n in range(1, want + 1):
                nm = f"{kind}{n}"
                if nm in box: continue
                slot = next((s for s in range(ia.SLOTS - 1, -1, -1) if s not in taken), None)
                free = [q for q in list(range(ia.SLOTS, ia.POOL_PAGES)) + list(range(ia.SLOTS - 1, -1, -1)) if q not in taken and q != slot][:SECTORS]
                if slot is None or len(free) < SECTORS: sys.exit(f"{nm}: no room, {(1 + SECTORS) * 4} KiB needed (remove an app or a picture)")
                taken.update([slot] + free)
                st = radio.erase(slot, ia.ERASE_REPLACE)
                if st: sys.exit(f"erase: {ia.status_text(st)}")
                ia.write_span(radio, slot, ia.MAP_OFFSET, ia.make_map(free), lambda n: None)
                erase(radio, slot)
                st = radio.write(slot, 0, header(nm, kind == "RX"))
                if st: sys.exit(f"header: {ia.status_text(st)}")
                print(f"{nm}: slot {slot}")
        return
    if a.cmd == "list":
        for nm, b in sorted(box.items()):
            q = b["pic"]
            print(f"{nm}: " + ("empty" if not q else f"{q['mode'] or 'uploaded'} {q['title']}".rstrip() + f", {q['got']}/{q['lines']} lines"
                  + (f", {q['freq'] / 1e5:.4f} MHz" if q["freq"] else "") + (time.strftime(", %Y-%m-%d %H:%M UTC", time.gmtime(q["utc"])) if q["utc"] else "")))
        used = len(set(apps)) + sum(len(p or []) for _h, p in apps.values())
        print(f"{(ia.POOL_PAGES - used) * 4} KiB free in the pool")
        return
    if a.cmd == "get" and a.name == "all":
        names = [n for n in sorted(box) if box[n]["pic"]]; os.makedirs(a.out, exist_ok=True)
    else:
        if a.name not in box: sys.exit(f"no container {a.name}: {', '.join(sorted(box)) or 'make them first'}")
        names = [a.name]
    for nm in names:
        b = box[nm]; slot = b["slot"]
        if a.cmd == "get":
            q = b["pic"]
            if not q: sys.exit(f"{nm} is empty")
            n, step = q["lines"] // 2 * PAIR, None
            step = progress(n); data = b""
            while len(data) < n:
                k = min(ia.READ_MAX, n - len(data)); data += radio.read(slot, pa_code() + DATA + len(data), k); step(k)
            f = os.path.join(a.out, nm + ".png") if a.name == "all" else a.out
            decode(data, q["lines"], q["got"]).save(f); print(f"\n{nm} -> {f}")
        elif a.cmd == "put":
            data, lines = encode(a.image)
            erase(radio, slot)
            ia.write_span(radio, slot, pa_code() + DATA, data, progress(len(data))); print()
            title = a.title.encode("ascii", "ignore")[:31]
            st = radio.write(slot, pa_code(), HDR.pack(MAGIC, lines, lines, 0, int(time.time()), 0, b"", title))
            print("done" if st == 0 else ia.status_text(st))
        elif a.cmd == "clear": erase(radio, slot); print(f"{nm} emptied")
        elif a.cmd == "remove":
            st = radio.erase(slot, ia.ERASE_REPLACE); print(ia.status_text(st) if st else f"{nm} removed")

if __name__ == "__main__":
    main()
