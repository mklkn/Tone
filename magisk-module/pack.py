#!/usr/bin/env python3
"""Packages release APKs into dist/tone-server-privapp-<version>.zip and dist/tone-client.apk."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import zipfile
from pathlib import Path

VERSION_RE = re.compile(r"^v[0-9A-Za-z._-]+$")


def to_lf_bytes(path: Path) -> bytes:
    return path.read_bytes().replace(b"\r\n", b"\n").replace(b"\r", b"\n")


def read_module_prop(module_prop: Path) -> tuple[str, int]:
    version = None
    version_code = None
    for line in module_prop.read_text(encoding="utf-8").splitlines():
        if line.startswith("version="):
            version = line.split("=", 1)[1].strip() or None
        elif line.startswith("versionCode="):
            raw_code = line.split("=", 1)[1].strip()
            if raw_code:
                try:
                    version_code = int(raw_code)
                except ValueError as exc:
                    raise SystemExit(f"Invalid versionCode={raw_code!r} in {module_prop}") from exc
    if not version:
        raise SystemExit(f"Missing version= in {module_prop}")
    if not VERSION_RE.fullmatch(version):
        raise SystemExit(f"Invalid version={version!r} in {module_prop}: must match ^v[0-9A-Za-z._-]+$")
    if version_code is None:
        raise SystemExit(f"Missing versionCode= in {module_prop}")
    return version, version_code


def verify_apk_metadata(apk_path: Path, expected_version_name: str, expected_version_code: int, label: str) -> None:
    meta_path = apk_path.parent / "output-metadata.json"
    if not meta_path.is_file():
        return
    try:
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        elements = meta.get("elements") or []
        elem = next((e for e in elements if e.get("outputFile") == apk_path.name), None)
        if elem is None and elements:
            elem = elements[0]
        if not isinstance(elem, dict):
            raise ValueError("missing elements entry")
        actual_name = str(elem.get("versionName", ""))
        actual_code = int(elem.get("versionCode"))
    except Exception as exc:
        raise SystemExit(f"ERROR: Failed to parse {meta_path}: {exc}") from exc

    if actual_name != expected_version_name or actual_code != expected_version_code:
        raise SystemExit(
            f"ERROR: Stale {label} APK detected ({meta_path}): "
            f"found versionName={actual_name!r}, versionCode={actual_code}, "
            f"expected versionName={expected_version_name!r}, versionCode={expected_version_code} "
            f"(from magisk-module/module.prop). Rebuild {label} before running pack.py."
        )


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def warn_if_debug_signed(root: Path, apks: list[tuple[str, Path]], strict: bool = False) -> bool:
    has_keystore_cfg = (root / "keystore.properties").is_file() or bool(os.getenv("TONE_KEYSTORE_PATH", "").strip())
    if not has_keystore_cfg:
        print(
            "WARNING: keystore.properties (and TONE_KEYSTORE_PATH) not found; "
            "release APKs may be signed with the Android debug key.",
            file=sys.stderr,
        )
    debug_signed: list[str] = []
    for label, apk_path in apks:
        try:
            with zipfile.ZipFile(apk_path, "r") as zf:
                cert_entries = [
                    n for n in zf.namelist()
                    if n.upper().startswith("META-INF/") and n.upper().endswith((".RSA", ".DSA", ".EC"))
                ]
                if not cert_entries:
                    debug_signed.append(f"{label} ({apk_path.name}: no v1 META-INF cert)")
                    print(
                        f"WARNING: {label} ({apk_path.name}) has no v1 signing certificate in META-INF/ "
                        "(unsigned or v2-only APK; cannot verify release certificate).",
                        file=sys.stderr,
                    )
                    continue
                for entry in cert_entries:
                    if b"Android Debug" in zf.read(entry):
                        debug_signed.append(f"{label} ({apk_path.name})")
                        print(
                            f"WARNING: {label} ({apk_path.name}) is signed with the Android DEBUG certificate "
                            f"({entry})! Configure keystore.properties before distributing.",
                            file=sys.stderr,
                        )
                        break
        except Exception as exc:
            print(f"WARNING: Could not inspect signing certificate for {label}: {exc}", file=sys.stderr)
    if strict and debug_signed:
        raise SystemExit(
            "ERROR: Refusing to package debug-signed or unverifiable APK(s) in strict mode (--strict-sign / CI=true): "
            + ", ".join(debug_signed)
        )
    return bool(debug_signed)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Packages release APKs into dist/tone-server-privapp-<version>.zip and dist/tone-client.apk."
    )
    parser.add_argument(
        "--strict-sign",
        action="store_true",
        help="Exit non-zero if any APK is debug-signed (also enabled when CI=true).",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    strict_sign = args.strict_sign or os.getenv("CI", "").strip().lower() in ("true", "1")
    root = Path(__file__).resolve().parent.parent
    magisk = root / "magisk-module"
    server_apk = root / "android-app" / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
    client_apk = root / "client-app" / "app" / "build" / "outputs" / "apk" / "release" / "app-release.apk"
    if not server_apk.is_file():
        print(f"ERROR: Missing server release APK: {server_apk}", file=sys.stderr)
        print("Build android-app first: gradle testDebugUnitTest assembleRelease --no-daemon", file=sys.stderr)
        return 1

    version, version_code = read_module_prop(magisk / "module.prop")
    expected_version_name = version.lstrip("v")
    verify_apk_metadata(server_apk, expected_version_name, version_code, "android-app")
    apks_to_check = [("android-app", server_apk)]
    if client_apk.is_file():
        verify_apk_metadata(client_apk, expected_version_name, version_code, "client-app")
        apks_to_check.append(("client-app", client_apk))
    warn_if_debug_signed(root, apks_to_check, strict=strict_sign)
    dist = root / "dist"
    dist.mkdir(exist_ok=True)

    with zipfile.ZipFile(server_apk, "r") as apk_zf:
        so_entry = next((n for n in apk_zf.namelist() if n.endswith("arm64-v8a/libjingle_peerconnection_so.so")), None)
        if not so_entry:
            print("ERROR: lib/arm64-v8a/libjingle_peerconnection_so.so not found in server APK", file=sys.stderr)
            return 1
        so_bytes = apk_zf.read(so_entry)

    out_zip = dist / f"tone-server-privapp-{version}.zip"
    tmp_zip = out_zip.with_suffix(".zip.tmp")
    entries = [
        ("module.prop", to_lf_bytes(magisk / "module.prop"), 0o644),
        ("service.sh", to_lf_bytes(magisk / "service.sh"), 0o755),
        ("META-INF/com/google/android/update-binary", to_lf_bytes(magisk / "META-INF/com/google/android/update-binary"), 0o755),
        ("META-INF/com/google/android/updater-script", to_lf_bytes(magisk / "META-INF/com/google/android/updater-script"), 0o644),
        ("system/etc/permissions/privapp-permissions-gsmbridge.xml", to_lf_bytes(magisk / "system/etc/permissions/privapp-permissions-gsmbridge.xml"), 0o644),
        ("system/priv-app/GsmBridge/GsmBridge.apk", server_apk.read_bytes(), 0o644),
        ("system/priv-app/GsmBridge/lib/arm64/libjingle_peerconnection_so.so", so_bytes, 0o644),
    ]

    try:
        with zipfile.ZipFile(tmp_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for arcname, data, mode in entries:
                zi = zipfile.ZipInfo(arcname)
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.create_system = 3  # Unix
                zi.external_attr = (0o100000 | (mode & 0o7777)) << 16
                zf.writestr(zi, data)

        with zipfile.ZipFile(tmp_zip, "r") as zf:
            bad = zf.testzip()
            if bad is not None:
                raise SystemExit(f"Corrupt ZIP entry: {bad}")
            if len(zf.infolist()) != 7:
                raise SystemExit(f"Expected 7 ZIP entries, got {len(zf.infolist())}")

        os.replace(tmp_zip, out_zip)
    except BaseException:
        if tmp_zip.exists():
            try:
                tmp_zip.unlink()
            except OSError:
                pass
        raise

    outputs = [out_zip]
    out_client = dist / "tone-client.apk"
    if client_apk.is_file():
        shutil.copy2(client_apk, out_client)
        outputs.append(out_client)
    else:
        print(f"WARNING: Client release APK is missing: {client_apk}", file=sys.stderr)
        if out_client.is_file():
            print(
                f"WARNING: Existing {out_client.relative_to(root).as_posix()} is STALE and was NOT updated! "
                "Rebuild client-app or delete the stale file before distributing.",
                file=sys.stderr,
            )
        else:
            print(
                "WARNING: dist/tone-client.apk was NOT created. "
                "Build client-app first: gradle -p client-app testDebugUnitTest assembleRelease --no-daemon",
                file=sys.stderr,
            )

    for path in outputs:
        size = path.stat().st_size
        print(f"{path.relative_to(root).as_posix()}: {size:,} bytes ({size / (1024 * 1024):.2f} MiB)  SHA256={sha256_file(path)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
