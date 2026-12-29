#!/usr/bin/env python3
"""Run build_launcher.main() with two cloud-host adaptations.

1. build_incremental is taken from the original system image's build.prop
   (the 512 MiB system.raw.img is not uploaded; our patched system.img changes
   only one byte inside framework-res.apk and keeps build.prop identical).
2. GCC 11 on ubuntu-22.04 emits format-truncation warnings that gcc49 did not;
   demote those new warning classes from -Werror to warnings. Also point -I at
   the uploaded preinit headers used by installer/install/fatcheck.c.
"""
import os, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / 'readom-src' / 'boot'))
import build_launcher  # noqa: E402

build_launcher.build_incremental = lambda image, expect_sha256: 'eng.u.20261127.053955'

_orig_run = build_launcher.subprocess.run
_EXTRA = ['-Wno-error=format-truncation', '-Wno-error=stringop-truncation',
          '-Wno-error=array-bounds', '-Wno-error=maybe-uninitialized',
          '-I', str(ROOT / 'preinit')]


def _run(cmd, *args, **kwargs):
    if isinstance(cmd, list) and cmd and cmd[0] == build_launcher.HOST['musl_gcc'] and '-c' in cmd:
        cmd = list(cmd)
        for flag in _EXTRA:
            if flag not in cmd:
                cmd.insert(1, flag)
    return _orig_run(cmd, *args, **kwargs)


build_launcher.subprocess.run = _run
build_launcher.main()
