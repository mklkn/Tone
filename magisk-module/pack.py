#!/usr/bin/env python3
"""Packages release APKs into dist/tone-server-privapp-<version>.zip and dist/tone-client.apk."""

from __future__ import annotations

import hashlib
import shutil
import sys
import zipfile
from pathlib import Path


def to_lf_bytes(path: Path) -> bytes:
    return path.read_bytes().replace(b"\r\n", b"\n").replace(b"\r", b"\n")


def read_module_version(module_prop: Path) -> str:
    for line in module_prop.read_text(encoding="utf-8").splitlines():
        if line.startswith("version="):
            ver = line.split("=", 1)[1].strip()
            if ver:
                return ver
    raise SystemExit(f"Missing version= in {module_prop}")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    root = Path(__file__).resolve().parent.parent
    magisk = root / "magisk-module"
    server_apk = root / "android-app" / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
    client_apk = root / "client-app" / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
    if not server_apk.is_file():
        print(f"ERROR: Missing server release APK: {server_apk}", file=sys.stderr)
        print("Build android-app first: gradle testDebugUnitTest assembleRelease --no-daemon", file=sys.stderr)
        return 1

    version = read_module_version(magisk / "module.prop")
    dist = root / "dist"
    dist.mkdir(exist_ok=True)

    with zipfile.ZipFile(server_apk, "r") as apk_zf:
        so_entry = next((n for n in apk_zf.namelist() if n.endswith("arm64-v8a/libjingle_peerconnection_so.so")), None)
        if not so_entry:
            print("ERROR: lib/arm64-v8a/libjingle_peerconnection_so.so not found in server APK", file=sys.stderr)
            return 1
        so_bytes = apk_zf.read(so_entry)

    out_zip = dist / f"tone-server-privapp-{version}.zip"
    entries = [
        ("module.prop", to_lf_bytes(magisk / "module.prop"), 0o644),
        ("META-INF/com/google/android/update-binary", to_lf_bytes(magisk / "META-INF/com/google/android/update-binary"), 0o755),
        ("META-INF/com/google/android/updater-script", to_lf_bytes(magisk / "META-INF/com/google/android/updater-script"), 0o644),
        ("system/etc/permissions/privapp-permissions-gsmbridge.xml", to_lf_bytes(magisk / "system/etc/permissions/privapp-permissions-gsmbridge.xml"), 0o644),
        ("system/priv-app/GsmBridge/GsmBridge.apk", server_apk.read_bytes(), 0o644),
        ("system/priv-app/GsmBridge/lib/arm64/libjingle_peerconnection_so.so", so_bytes, 0o644),
    ]

    with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for arcname, data, mode in entries:
            zi = zipfile.ZipInfo(arcname)
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.create_system = 3  # Unix
            zi.external_attr = (mode & 0o7777) << 16
            zf.writestr(zi, data)

    with zipfile.ZipFile(out_zip, "r") as zf:
        bad = zf.testzip()
        if bad is not None:
            raise SystemExit(f"Corrupt ZIP entry: {bad}")
        if len(zf.infolist()) != 6:
            raise SystemExit(f"Expected 6 ZIP entries, got {len(zf.infolist())}")

    outputs = [out_zip]
    if client_apk.is_file():
        out_client = dist / "tone-client.apk"
        shutil.copy2(client_apk, out_client)
        outputs.append(out_client)

    for path in outputs:
        size = path.stat().st_size
        print(f"{path.relative_to(root).as_posix()}: {size:,} bytes ({size / (1024 * 1024):.2f} MiB)  SHA256={sha256_file(path)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
