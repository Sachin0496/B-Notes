#!/usr/bin/env bash
# Build the installable debug APK from a temporary source snapshot. No adb or installed app.
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd -P)"
output="${BNOTES_RELEASE_DIR:-$root/verified}"
mode="${1:---promote}"
usage() {
    cat <<'USAGE'
Usage: scripts/check_release.sh [--check-only | --promote | --rollback]
  --promote      Run all checks and atomically promote a debug APK (default).
  --check-only   Run the same checks and discard the staged APK.
  --rollback     Revalidate and restore the prior verified APK without building.
BNOTES_RELEASE_DIR overrides mobile-app/verified. This never installs or updates a device.
Requires cached Gradle dependencies, JDK 17, Android SDK 35, Swift, Python 3 and FFmpeg.
USAGE
}
if (( $# > 1 )); then usage >&2; exit 2; fi
case "$mode" in
    -h|--help) usage; exit 0 ;;
    --check-only|--promote|--rollback) ;;
    *) usage >&2; exit 2 ;;
esac

stage="$(mktemp -d "${TMPDIR:-/tmp}/bnotes-release.XXXXXXXX")"
cleanup() {
    local result=$?
    rm -rf -- "$stage"
    if (( result != 0 )); then
        echo "Release rejected. The last-known-good APK was not replaced." >&2
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
if [[ -z "${JAVA_HOME:-}" && -d /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ]]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
fi
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -f "$root/local.properties" ]]; then
    configured="$(sed -n 's/^sdk\.dir=//p' "$root/local.properties" | head -1)"
    sdk="${configured:-$sdk}"
fi
tools="${sdk:-$HOME/Library/Android/sdk}/build-tools/35.0.0"
for binary in aapt apksigner; do
    [[ -x "$tools/$binary" ]] || { echo "Missing $tools/$binary" >&2; exit 2; }
done

candidate=""
if [[ "$mode" != --rollback ]]; then
    # A failed build cannot touch the working APK, Mac bundle, models or release archive.
    mkdir -p "$stage/app" "$stage/scripts" "$stage/modules"
    cp "$root"/{build.gradle.kts,settings.gradle.kts,gradle.properties} "$stage/"
    if [[ -f "$root/local.properties" ]]; then cp "$root/local.properties" "$stage/"; fi
    cp "$root/app/build.gradle.kts" "$stage/app/"
    cp -R "$root/app/src" "$root/app/libs" "$stage/app/"
    cp -R "$root/protocol" "$root/mac" "$stage/"
    cp "$root/scripts/"*.py "$stage/scripts/"
    (
        cd "$stage"
        command -v ffmpeg >/dev/null || { echo "FFmpeg is required for replay tests" >&2; exit 2; }
        python3 -B scripts/train_spoken_guard.py --check
        python3 -B -m unittest discover -s scripts -v
        swiftc -module-cache-path "$stage/modules" mac/{BridgeStatus,BLensProtocol,BLensSession,BLensTests,StatusTests}.swift \
            -o "$stage/protocol-tests"
        "$stage/protocol-tests" protocol/vectors.json
        gradle --offline --max-workers=2 :app:testDebugUnitTest :app:assembleDebug
        python3 -B - <<'PY'
from pathlib import Path
from xml.etree import ElementTree

suites = [ElementTree.parse(p).getroot() for p in Path("app/build/test-results/testDebugUnitTest").glob("TEST-*.xml")]
required = {"MeetingPipelineEvalTest", "QualityTest", "OfflineGuardTest", "BLensProtocolTest"}
for suite in suites:
    if any(int(suite.get(field, "0")) for field in ("errors", "failures", "skipped")):
        raise SystemExit("Incomplete test suite: " + suite.attrib["name"])
    if int(suite.attrib["tests"]) > 0:
        required.discard(suite.attrib["name"].rsplit(".", 1)[-1])
if required:
    raise SystemExit(f"Missing required JVM suites: {sorted(required)}")
print("Verified JVM test reports:", sum(int(s.attrib["tests"]) for s in suites), "tests")
PY
    )
    candidate="$stage/app/build/outputs/apk/debug/app-debug.apk"
fi

# Do not touch either pointer before verification. The final atomic rename is the commit point.
python3 -B - "$mode" "$output" "$tools" "$candidate" <<'PY'
import fcntl
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

mode, location, sdk_tools, candidate = sys.argv[1:]
archive = Path(location).resolve()
artifacts = archive / "artifacts"
current = archive / "last-known-good.apk"
previous = archive / "previous.apk"

def digest(path):
    checksum = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            checksum.update(chunk)
    return checksum.hexdigest()

def archived(link):
    if not link.is_symlink():
        if link.exists():
            raise SystemExit(f"Refusing to overwrite an unmanaged file: {link}")
        return None
    target = os.readlink(link)
    if not re.fullmatch(r"artifacts/[a-f0-9]{64}\.apk", target):
        raise SystemExit(f"Unexpected archive link at {link}")
    path = archive / target
    if path.is_symlink() or not path.is_file() or digest(path) != path.stem:
        raise SystemExit(f"Missing or damaged verified APK at {path}")
    return path

def check_apk(apk):
    if not apk.is_file() or apk.stat().st_size == 0:
        raise SystemExit("Missing compiled APK")
    tools = Path(sdk_tools)
    subprocess.run([tools / "apksigner", "verify", apk], check=True)
    def dump(*args):
        return subprocess.check_output([tools / "aapt", "dump", *args], text=True)
    permissions = dump("permissions", apk)
    manifest = dump("xmltree", apk, "AndroidManifest.xml")
    if "package: com.lenskart.bnotes" not in permissions.splitlines():
        raise SystemExit("Wrong package")
    if "android.permission.INTERNET" in permissions + manifest:
        raise SystemExit("INTERNET permission found in compiled APK")
    requested = set(re.findall(r"^uses-permission[^:]*: name='([^']+)'", permissions, re.M))
    required = {"android.permission." + name for name in (
        "RECORD_AUDIO", "BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "ACCESS_NETWORK_STATE")}
    allowed = required | {"android.permission.BLUETOOTH", "android.permission.BLUETOOTH_ADMIN",
                          "android.permission.ACCESS_FINE_LOCATION",
                          "com.lenskart.bnotes.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
    if required - requested or requested - allowed:
        raise SystemExit(f"Unexpected permissions: missing {required - requested}, added {requested - allowed}")
    if not re.search(r"android:allowBackup\([^)]*\)=\(type 0x12\)0x0\s*$", manifest, re.M):
        raise SystemExit("Compiled manifest must disable backups")
    print("Verified APK signature, package, offline permissions and disabled backups")
    print("APK SHA-256", digest(apk))

if mode == "--check-only":
    check_apk(Path(candidate))
    raise SystemExit(0)
archive.mkdir(parents=True, exist_ok=True)
if artifacts.is_symlink():
    raise SystemExit("Unexpected artifacts symlink")
artifacts.mkdir(exist_ok=True)
with (archive / ".promotion.lock").open("a") as lock, tempfile.TemporaryDirectory(dir=archive) as scratch:
    fcntl.flock(lock, fcntl.LOCK_EX)
    old = archived(current)
    prior = archived(previous)
    if mode == "--rollback":
        if prior is None:
            raise SystemExit("No previous verified APK to restore")
        selected = prior
        check_apk(selected)
    else:
        source = Path(candidate)
        check_apk(source)
        selected = artifacts / (digest(source) + ".apk")
        if selected.is_symlink():
            raise SystemExit("Unexpected artifact symlink")
        if not selected.exists():
            copy = Path(scratch) / "candidate.apk"
            shutil.copyfile(source, copy)
            if digest(copy) != selected.stem:
                raise SystemExit("APK changed during promotion")
            os.replace(copy, selected)
        elif digest(selected) != selected.stem:
            raise SystemExit("Archived artifact checksum mismatch")
    def point(link, path):
        pending = Path(scratch) / link.name
        pending.symlink_to(path.relative_to(archive))
        os.replace(pending, link)
    if old != selected:
        if old is not None:
            point(previous, old)
        point(current, selected)
    print("Verified local APK:", current)
PY
