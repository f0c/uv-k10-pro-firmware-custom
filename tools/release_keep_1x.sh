#!/bin/sh
# Puts the last 1.x release on the Pages site next to 2.x: manifest.json and the v1.x directory it
# names are what the web flasher (https://f0c.github.io/uv-k10-pro-flasher/, version 1.3.8 on top) installs from. A Pages
# deployment replaces the whole site, so every one has to bring them.
#     tools/release_keep_1x.sh SITE      needs gh with GH_TOKEN
set -eu
site=$1; v=1.3.8; repo=${GITHUB_REPOSITORY:-f0c/uv-k10-pro-firmware-custom}
tmp=$(mktemp -d)
gh release download "v$v" -R "$repo" -p "k10pro.v$v.bin" -p "k10pro-apps.v$v.zip" -p manifest.json -D "$tmp"
mkdir -p "$site/v$v/apps"
cp "$tmp/manifest.json" "$site/manifest.json"
cp "$tmp/k10pro.v$v.bin" "$tmp/k10pro-apps.v$v.zip" "$site/v$v/"
unzip -q -o "$tmp/k10pro-apps.v$v.zip" -d "$site/v$v/apps"
rm -r "$tmp"
python3 - "$site" <<'P'
import hashlib, json, os, sys
s = sys.argv[1]; m = json.load(open(os.path.join(s, "manifest.json")))
for x in [m["firmware"]] + m["apps"]:
    d = open(os.path.join(s, x["file"]), "rb").read()
    assert len(d) == x["size"] and hashlib.sha256(d).hexdigest() == x["sha256"], x["file"]
print("kept", m["tag"], "with", len(m["apps"]), "apps")
P
