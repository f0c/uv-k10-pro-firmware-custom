#!/usr/bin/env python3
"""Builds the language packs of lang/packs.json for the web flasher and the phone app.

    tools/release_languages.py --out site [--fonts DIRECTORY]

writes site/lang/<tag>.<first 8 of the SHA-256>.k10lang, the font licences and site/lang/packs.json, which
tools/release_manifest.py takes into manifest-v2.json. The fonts come from the address in lang/packs.json
and are checked; --fonts: a directory that has the two zip files already. Needs Pillow.
"""
import argparse, hashlib, io, json, os, re, subprocess, sys, tempfile, urllib.request, zipfile
HERE = os.path.dirname(os.path.abspath(__file__)); LANG = os.path.join(HERE, "..", "lang")
MIN_FIRMWARE = "2.0.2"

def main():
    ap = argparse.ArgumentParser(); ap.add_argument("--out", required=True); ap.add_argument("--fonts"); a = ap.parse_args()
    table = json.load(open(os.path.join(LANG, "packs.json"), encoding="utf-8")); fonts = table["fonts"]
    out = os.path.join(a.out, "lang"); os.makedirs(out, exist_ok=True); entries = []
    with tempfile.TemporaryDirectory() as tmp:
        for px in ("12", "8"):
            f = fonts[px]
            data = open(os.path.join(a.fonts, f["zip"]), "rb").read() if a.fonts else urllib.request.urlopen(fonts["url"] + f["zip"], timeout=120).read()
            if hashlib.sha256(data).hexdigest() != f["sha256"]: sys.exit(f"{f['zip']}: not the file it should be")
            with zipfile.ZipFile(io.BytesIO(data)) as z:
                for n in z.namelist():
                    if ".." in n or n.startswith("/") or n.endswith("/"): continue
                    if n.endswith(".woff"): open(os.path.join(tmp, os.path.basename(n)), "wb").write(z.read(n))
                    elif n.endswith(".txt"):
                        p = os.path.join(out, "font-licences", n); os.makedirs(os.path.dirname(p), exist_ok=True); open(p, "wb").write(z.read(n))
        for tag, p in table["packs"].items():
            info = dict(l.split(":", 1) for l in open(os.path.join(LANG, tag, "info.txt"), encoding="utf-8").read().splitlines() if ":" in l)
            f = lambda px: os.path.join(tmp, f"fusion-pixel-{px}px-monospaced-{p['font']}.otf.woff")
            made = os.path.join(tmp, tag + ".k10lang")
            subprocess.check_call([sys.executable, os.path.join(HERE, "k10_lang.py"), "build", tag, "--font12", f(12), "--font8", f(8), "-o", made] + [x for c in p["chars"] for x in ("--chars", c)])
            data = open(made, "rb").read(); sha = hashlib.sha256(data).hexdigest(); name = f"{tag}.{sha[:8]}.k10lang"; open(os.path.join(out, name), "wb").write(data)
            entries.append(dict(tag=tag, name=p["name"], english=p["english"], version=int(info["version"]), reviewed="not reviewed" not in info.get("reviewed by", "not reviewed") and bool(info.get("reviewed by", "").strip()),
                                min=MIN_FIRMWARE, file="lang/" + name, size=len(data), sha256=sha))
    left = {d for d in os.listdir(LANG) if os.path.isdir(os.path.join(LANG, d))} - set(table["packs"])
    if left: print("not in lang/packs.json, left out:", ", ".join(sorted(left)))
    json.dump(entries, open(os.path.join(out, "packs.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1); print(len(entries), "language packs")
if __name__ == "__main__": main()
