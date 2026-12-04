#!/usr/bin/env python3
"""Regression tests for the release screenshot gate."""
import hashlib
import json
from pathlib import Path
import struct
import tempfile
import unittest
import zlib
import zipfile

from verify_release_screens import EXPECTED, verify

def png(width, height):
    def chunk(name, data):
        return struct.pack(">I", len(data)) + name + data + struct.pack(">I", zlib.crc32(name + data) & 0xffffffff)
    header = struct.pack(">IIBBBBB", width, height, 8, 0, 0, 0, 0)
    pixels = bytes((width + 1) * height)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")

class ScreenshotGateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.archive = self.root / "result.zip"

    def fixture(self, width=1080, height=1920):
        data = png(width, height)
        hashes = {}
        for name in EXPECTED:
            path = self.root / (name + ".png")
            path.write_bytes(data)
            hashes[path.name] = hashlib.sha256(data).hexdigest()
        self.meta = {"commit": "abc", "version": "0.1.13",
                     "display": f"Physical size: 320x640\nOverride size: {width}x{height}",
                     "screens": sorted(EXPECTED), "sha256": hashes,
                     "visual_parity_verified": False}
        self.save()

    def save(self):
        (self.root / "capture-metadata.json").write_text(json.dumps(self.meta))

    def verify(self):
        verify(self.root, "abc", "0.1.13", self.archive)

    def test_1920_profile(self):
        self.fixture()
        self.verify()
        with zipfile.ZipFile(self.archive) as z:
            self.assertEqual(len(EXPECTED) + 1, len(z.namelist()))

    def test_2400_profile(self):
        self.fixture(height=2400)
        self.verify()

    def test_declared_resolution_must_match(self):
        self.fixture()
        self.meta["display"] = "Physical size: 1080x2400"
        self.save()
        with self.assertRaisesRegex(ValueError, "unexpected capture resolution"):
            self.verify()

    def test_unsupported_profile(self):
        self.fixture(width=720, height=1280)
        with self.assertRaisesRegex(ValueError, "Unsupported emulator capture profile"):
            self.verify()

    def test_wrong_hash(self):
        self.fixture()
        self.meta["sha256"]["files.png"] = "0" * 64
        self.save()
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            self.verify()

    def test_wrong_commit(self):
        self.fixture()
        self.meta["commit"] = "other"
        self.save()
        with self.assertRaisesRegex(ValueError, "source revision"):
            self.verify()

    def test_missing_screen(self):
        self.fixture()
        self.meta["screens"].remove("files")
        self.save()
        with self.assertRaisesRegex(ValueError, "incomplete"):
            self.verify()

if __name__ == "__main__":
    unittest.main()
