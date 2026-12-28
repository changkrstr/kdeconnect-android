#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 KDE Connect contributors
# SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
"""Collect, verify and name the ABI-split Tailscale fork release APKs."""

from __future__ import annotations

import hashlib
import shutil
import sys
import zipfile
from pathlib import Path

EXPECTED_ABIS = {
    "arm64-v8a": {"arm64-v8a"},
    "x86_64": {"x86_64"},
    "universal": {"arm64-v8a", "x86_64"},
}


def apk_abis(apk: Path) -> set[str]:
    with zipfile.ZipFile(apk) as archive:
        abis: set[str] = set()
        for name in archive.namelist():
            parts = name.split("/")
            if len(parts) >= 3 and parts[0] == "lib" and parts[-1].endswith(".so"):
                abis.add(parts[1])
        return abis


def main() -> int:
    if len(sys.argv) != 4:
        print(f"usage: {sys.argv[0]} <apk-dir> <out-dir> <version>", file=sys.stderr)
        return 2

    apk_dir, out_dir, version = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3].removeprefix("v")
    out_dir.mkdir(parents=True, exist_ok=True)

    for old_asset in out_dir.glob("kdeconnect-tailscale-*.apk"):
        old_asset.unlink()

    checksums: list[str] = []
    for label, expected in EXPECTED_ABIS.items():
        source = apk_dir / f"kdeconnect-android-{label}-release.apk"
        if not source.is_file():
            raise SystemExit(f"missing split APK for {label}: {source}")
        actual = apk_abis(source)
        if actual != expected:
            raise SystemExit(f"{source.name} has ABIs {sorted(actual)}, expected {sorted(expected)}")
        with zipfile.ZipFile(source) as archive:
            for abi in sorted(expected):
                if f"lib/{abi}/libgojni.so" not in archive.namelist():
                    raise SystemExit(f"{source.name} is missing libgojni.so for {abi}")
        destination = out_dir / f"kdeconnect-tailscale-{version}-{label}.apk"
        shutil.copy2(source, destination)
        digest = hashlib.sha256(destination.read_bytes()).hexdigest()
        checksums.append(f"{digest}  {destination.name}")
        print(f"{destination.name}: {destination.stat().st_size} bytes, ABIs={sorted(actual)}")

    (out_dir / "SHA256SUMS").write_text("\n".join(checksums) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
