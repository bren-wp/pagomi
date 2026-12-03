#!/usr/bin/env python3
"""Verify provenance and completeness of the captured screenshots, not visual parity."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile

MAIN_SCREENS = {"home", "scanner", "review-scan", "files", "tools", "settings",
                "onboarding", "pdf-editor", "pdf-editor-page-2"}
TOOLS = {"workflow", "merge", "alternate", "compress", "split", "splitText",
         "splitBookmarks", "splitHalf", "splitSize", "organize", "rotate", "flip",
         "nup", "crop", "zip", "fillSign", "watermark", "pageNumbers", "redact",
         "ocr", "unlock", "metadata", "password"}
EXPECTED = MAIN_SCREENS | {"tool-" + tool for tool in TOOLS}

def verify(root, commit, version, destination):
    meta_path = root / "capture-metadata.json"
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    if meta.get("commit") != commit or meta.get("version") != version:
        raise ValueError("Screenshot source revision or application version does not match the release.")
    if not EXPECTED.issubset(set(meta.get("screens", []))):
        raise ValueError("The screenshot set is incomplete.")
    if meta.get("visual_parity_verified") is not False:
        raise ValueError("No reference comparison was performed by this capture workflow.")
    files = []
    for name in sorted(EXPECTED):
        p = root / (name + ".png")
        data = p.read_bytes()
        if len(data) < 33 or data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
            raise ValueError(f"{name}: invalid PNG")
        w, h = struct.unpack(">II", data[16:24])
        if (w, h) != (1080, 2400):
            raise ValueError(f"{name}: unexpected capture resolution {w}x{h}")
        if hashlib.sha256(data).hexdigest() != meta["sha256"].get(p.name):
            raise ValueError(f"{name}: checksum mismatch")
        files.append(p)
    with zipfile.ZipFile(destination, "w", compression=zipfile.ZIP_DEFLATED) as out:
        for p in files + [meta_path]:
            out.write(p, p.name)
    print(f"Verified {len(files)} genuine capture files for {version} at {commit}.")

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("root", type=Path)
    parser.add_argument("commit")
    parser.add_argument("version")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    verify(args.root, args.commit, args.version, args.output)

if __name__ == "__main__":
    main()
