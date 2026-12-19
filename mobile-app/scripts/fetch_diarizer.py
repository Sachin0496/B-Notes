#!/usr/bin/env python3
"""Prepare the Nemotron live and file graphs and tables on the development machine."""

import argparse
import hashlib
import subprocess
import tempfile
from pathlib import Path

REVISION = "0508a6a5a68ab9e87abeee8185760e3a10cb67d5"
BASE = f"https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT/resolve/{REVISION}"
# From SHA256SUMS at the pinned revision. Include the origin and license in every model pack.
FILES = {
    "LICENSE": "be21b29b1c69af5b4a4e60a6bd7bc933eec374e52be29d1ebb9e6a17a6588491",
    "NOTICE": "dbca42eee23c56bb381858d5416baaf0174888f78720732bd46716575daf22b3",
    "assets/frontend_mel128_257.bin": "bce5ec5f194a5913f6508cee5a85512e7bad2352db8fc28f5c6ff75af8b09137",
    "assets/hann400.bin": "c427e2029118cf789649e5a4d439b6115d0dd0cbf95dcd22f65e3c848add8c5b",
    "assets/silence_embeds.bin": "d4417b3c0eabdf7c47032fac2b5b5a7ee83d819a6ddda8fd8eaf74e2b5cc4ac7",
    "nemotron3_diar_frontend.tflite": "c01df58c31b425183c5a008552b517e53007fee39748baa2a4c49c1a55072810",
    "nemotron3_diar_encoder_offline_fp16.tflite": "b312fd74b1931af83185d84f017dd330d0478887db7ccf6ff0e4b65ff0dda28b",
    "nemotron3_diar_encoder_low_latency_fp16.tflite": "c5685c76a59e115d47d8e3788192582e966a1b19f53add55d34d7841943be3b9",
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def prepare(models_dir: Path, verify_only: bool) -> None:
    target = models_dir / "diarization-nemotron"
    if not verify_only:
        target.mkdir(parents=True, exist_ok=True)
    for remote, expected in FILES.items():
        local = target / Path(remote).name
        if not local.is_file() or sha256(local) != expected:
            if verify_only:
                raise SystemExit(f"Missing file or SHA-256 mismatch for {local}")
            print(f"Fetching {remote}", flush=True)
            with tempfile.TemporaryDirectory(dir=target) as staging:
                part = Path(staging) / local.name
                subprocess.run(
                    ["curl", "--fail", "--location", "--silent", "--show-error", "--retry", "3",
                     "--connect-timeout", "30", "--output", str(part), f"{BASE}/{remote}"],
                    check=True,
                )
                if sha256(part) != expected:
                    raise SystemExit(f"Invalid SHA-256 for {remote}. Existing file preserved.")
                part.replace(local)
        print(f"Verified {local.name} ({local.stat().st_size:,} bytes)", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--models-dir", type=Path, default=Path(__file__).resolve().parents[1] / "models-cache")
    parser.add_argument("--verify-only", action="store_true", help="Only check local files, without network access")
    args = parser.parse_args()
    prepare(args.models_dir, args.verify_only)
