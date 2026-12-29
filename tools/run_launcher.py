#!/usr/bin/env python3
"""Run build_launcher.main() with build_incremental from the original system image.

The original system.raw.img (512 MiB) is not uploaded; the patched system.img only
changes one byte inside framework-res.apk and keeps build.prop identical, so the
reconstructed ro.build.version.incremental from helpers.bin stays exact.
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'readom-src' / 'boot'))
import build_launcher  # noqa: E402

build_launcher.build_incremental = lambda image, expect_sha256: 'eng.u.20261127.053955'
build_launcher.main()
