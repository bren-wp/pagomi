#!/usr/bin/env python3
"""Verify provenance and completeness of the captured screenshots, not visual parity."""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import re
import zipfile

MAIN_SCREENS = {"home", "scanner", "review-scan", "files", "tools", "settings",
                "onboarding", "pdf-editor", "pdf-editor-page-2"}
TOOLS = {"workflow", "merge", "alternate", "compress", "split", "splitText",
         "splitBookmarks", "splitHalf", "splitSize", "organize", "rotate", "flip",
         "nup", "crop", "zip", "fillSign", "watermark", "pageNumbers", "redact",
         "ocr", "unlock", "metadata", "password"}
EXPECTED = MAIN_SCREENS | {"tool-" + tool for tool in TOOLS}

APPROVED_PROFILES = {(1080, 1920), (1080, 2400)}

def declared_resolution(display):
    if not isinstance(display, str):
        raise ValueError("Missing emulator display metadata.")
    # adb wm size reports both the physical size and the effective override.
    def size_for(label):
        matches = re.findall(r"^" + label + r":\s*(\d+)x(\d+)\s*$", display, flags=re.MULTILINE)
        if len(matches) > 1:
            raise ValueError("Ambiguous emulator display metadata.")
        return tuple(map(int, matches[0])) if matches else None
    size = size_for("Override size") or size_for("Physical size")
    if size not in APPROVED_PROFILES:
        raise ValueError(f"Unsupported emulator capture profile: {size}")
    return size

def verify(root, commit, version, destination):
    meta_path = root / "capture-metadata.json"
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    if meta.get("commit") != commit or meta.get("version") != version:
        raise ValueError("Screenshot source revision or application version does not match the release.")
    if not EXPECTED.issubset(set(meta.get("screens", []))):
        raise ValueError("The screenshot set is incomplete.")
    if meta.get("visual_parity_verified") is not False:
        raise ValueError("No reference comparison was performed by this capture workflow.")
    resolution = declared_resolution(meta.get("display"))
    files = []
    for name in sorted(EXPECTED):
        p = root / (name + ".png")
        data = p.read_bytes()
        if len(data) < 33 or data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
            raise ValueError(f"{name}: invalid PNG")
        w, h = struct.unpack(">II", data[16:24])
        if (w, h) != resolution:
            raise ValueError(f"{name}: unexpected capture resolution {w}x{h}; declared {resolution[0]}x{resolution[1]}")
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
