#!/usr/bin/env python3
"""Restore the published demo in a fresh checkout. Never accesses a phone."""
import argparse
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
VERIFIED = ROOT / "verified"
MODELS = ROOT / "models-cache"
RELEASE = "https://github.com/Sachin0496/B-Notes/releases/download/offline-v1"
COMPANION = "B-Notes-Glasses-macOS.zip"
COMPANION_SHA = "59476861650047c81bd75a65c9baec94aa842f04ad0aed3145754ae0249e3010"
EXTRA_MODEL_SHA = "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079"


def manifest(name):
    entries = {}
    for line in (VERIFIED / name).read_text(encoding="utf-8").splitlines():
        digest, relative = line.split("  ", 1)
        if Path(relative).is_absolute() or ".." in Path(relative).parts:
            raise ValueError("Invalid path in checksum file")
        entries[relative] = digest
    return entries


def verify(path, expected):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    if digest.hexdigest() != expected:
        raise ValueError(f"Checksum mismatch at {path}. Existing files have been preserved.")


def fetch(name, path, digest):
    print(f"Downloading {name}", flush=True)
    subprocess.run(["curl", "--fail", "--location", "--proto", "=https",
                    "--retry", "3", "--silent", "--show-error", "--output",
                    str(path), f"{RELEASE}/{name}"], check=True)
    verify(path, digest)


def ensure(path, digest, check, asset=None):
    if path.is_file():
        verify(path, digest)
        return
    if check or not asset or path.is_symlink() or path.exists():
        raise ValueError(f"Missing or unexpected file at {path}")
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as scratch:
        pending = Path(scratch) / "download"
        fetch(asset, pending, digest)
        pending.rename(path)


def restore(check):
    bundle = manifest("checksums.sha256")
    apk_sha = bundle.pop("last-known-good.apk")
    apk = VERIFIED / "artifacts" / (apk_sha + ".apk")
    link = VERIFIED / "last-known-good.apk"
    if link.is_symlink() or link.exists():
        if not link.is_symlink() or link.resolve() != apk.resolve():
            raise ValueError("Another APK is selected. Restore the demo in a fresh checkout.")
    elif check:
        raise ValueError("Missing verified APK link")
    ensure(apk, apk_sha, check, link.name)
    if not link.is_symlink():
        link.symlink_to(apk.relative_to(VERIFIED))

    companion = VERIFIED / "B-Notes Glasses.app"
    if not check and not companion.exists() and not companion.is_symlink():
        with tempfile.TemporaryDirectory(dir=VERIFIED) as scratch:
            archive = Path(scratch) / COMPANION
            fetch(COMPANION, archive, COMPANION_SHA)
            subprocess.run(["unzip", "-q", str(archive), "-d", scratch], check=True)
            (Path(scratch) / companion.name).rename(companion)
    for name, digest in bundle.items():
        ensure(VERIFIED / name, digest, check, name if name == "source-snapshot.zip" else None)
    if sys.platform == "darwin":
        subprocess.run(["codesign", "--verify", "--deep", "--strict", str(companion)], check=True)

    weights = manifest("model-checksums.sha256")
    weights["diarization-seg/model.onnx"] = EXTRA_MODEL_SHA
    for name, digest in weights.items():
        path = MODELS / name
        downloadable = path.suffix in {".onnx", ".tflite", ".litertlm"}
        ensure(path, digest, check, path.name if downloadable else None)
    print("Offline assets verified. No phone has been modified.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Check local files without downloading anything")
    try:
        restore(parser.parse_args().check)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"Setup failed: {error}")
